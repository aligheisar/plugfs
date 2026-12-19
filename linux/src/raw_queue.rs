//! Single-endpoint libusb queue for the raw benchmark. The caller pumps events on
//! this thread and makes no simultaneous libusb calls on the context.
use rusb::{DeviceHandle, GlobalContext, UsbContext, constants::*, ffi::*};
use std::{
    io,
    ptr::NonNull,
    sync::atomic::{AtomicBool, Ordering},
    time::{Duration, Instant},
};

struct Slot {
    transfer: NonNull<libusb_transfer>,
    buffer: NonNull<[u8]>,
    completed: NonNull<AtomicBool>,
    pending: bool,
}

extern "system" fn complete(transfer: *mut libusb_transfer) {
    // The slot owns this cell until the event loop delivers completion.
    unsafe { (*((*transfer).user_data.cast::<AtomicBool>())).store(true, Ordering::Release) };
}

impl Slot {
    fn new(handle: &DeviceHandle<GlobalContext>, endpoint: u8, size: usize) -> io::Result<Self> {
        let transfer = NonNull::new(unsafe { libusb_alloc_transfer(0) })
            .ok_or_else(|| io::Error::other("Could not allocate a libusb transfer"))?;
        let buffer = NonNull::from(Box::leak(vec![0; size].into_boxed_slice()));
        let completed = NonNull::from(Box::leak(Box::new(AtomicBool::new(false))));
        // The heap allocations keep the same addresses when the slot moves.
        unsafe {
            libusb_fill_bulk_transfer(
                transfer.as_ptr(),
                handle.as_raw(),
                endpoint,
                buffer.as_ptr().cast(),
                size as i32,
                complete,
                completed.as_ptr().cast(),
                5000,
            );
        }
        Ok(Self {
            transfer,
            buffer,
            completed,
            pending: false,
        })
    }

    fn submit(&mut self) -> io::Result<()> {
        unsafe { self.completed.as_ref() }.store(false, Ordering::Relaxed);
        let result = unsafe { libusb_submit_transfer(self.transfer.as_ptr()) };
        if result != LIBUSB_SUCCESS {
            return Err(io::Error::other(format!("libusb submit failed ({result})")));
        }
        self.pending = true;
        Ok(())
    }

    fn prepare(&mut self, fill: impl FnOnce(&mut [u8])) {
        debug_assert!(!self.pending);
        // No libusb request can access the buffer between two submissions.
        fill(unsafe { self.buffer.as_mut() });
    }

    fn is_complete(&self) -> bool {
        unsafe { self.completed.as_ref() }.load(Ordering::Acquire)
    }

    fn result(&mut self) -> io::Result<&[u8]> {
        self.pending = false;
        // The event loop returned after the callback, so libusb no longer
        // owns the transfer and its status and buffer can be read.
        let transfer = unsafe { self.transfer.as_ref() };
        if transfer.status != LIBUSB_TRANSFER_COMPLETED {
            return Err(io::Error::other(format!(
                "libusb transfer status {}",
                transfer.status
            )));
        }
        unsafe { self.buffer.as_ref() }
            .get(..transfer.actual_length as usize)
            .ok_or_else(|| io::Error::other("Invalid libusb completion length"))
    }
}

impl Drop for Slot {
    fn drop(&mut self) {
        if self.pending && !self.is_complete() {
            unsafe { libusb_cancel_transfer(self.transfer.as_ptr()) };
            // Cancellation is asynchronous. Do not release any allocation
            // until its callback runs, including after a device disconnect.
            let deadline = Instant::now() + Duration::from_secs(6);
            while !self.is_complete() {
                if Instant::now() >= deadline {
                    // This queue is exclusive to the raw benchmark CLI. If
                    // libusb cannot retire a transfer, process exit lets
                    // Linux reclaim usbfs requests without freeing live buffers.
                    eprintln!("libusb did not retire a cancelled raw benchmark transfer");
                    std::process::exit(1);
                }
                if GlobalContext::default()
                    .handle_events(Some(Duration::from_millis(100)))
                    .is_err()
                {
                    std::thread::sleep(Duration::from_millis(10));
                }
            }
        }
        unsafe {
            libusb_free_transfer(self.transfer.as_ptr());
            drop(Box::from_raw(self.buffer.as_ptr()));
            drop(Box::from_raw(self.completed.as_ptr()));
        }
    }
}

pub fn download(
    handle: &DeviceHandle<GlobalContext>,
    endpoint: u8,
    size: usize,
    depth: usize,
    mut consume: impl FnMut(&[u8]) -> io::Result<bool>,
) -> io::Result<()> {
    let mut slots = pool(handle, endpoint, size, depth)?;
    for slot in &mut slots {
        slot.submit()?;
    }
    for slot in (0..depth).cycle() {
        let slot = &mut slots[slot];
        if consume(wait(handle, slot)?)? {
            break;
        }
        slot.submit()?;
    }
    // Cancel every still-pending request before draining callbacks in Drop.
    for slot in &slots {
        if slot.pending && !slot.is_complete() {
            unsafe { libusb_cancel_transfer(slot.transfer.as_ptr()) };
        }
    }
    Ok(())
}

pub fn upload(
    handle: &DeviceHandle<GlobalContext>,
    endpoint: u8,
    size: usize,
    depth: usize,
    count: usize,
    mut fill: impl FnMut(usize, &mut [u8]),
) -> io::Result<()> {
    let mut slots = pool(handle, endpoint, size, depth.min(count))?;
    let depth = slots.len();
    for (index, slot) in slots.iter_mut().enumerate() {
        slot.prepare(|buffer| fill(index, buffer));
        slot.submit()?;
    }
    for index in 0..count {
        let slot = &mut slots[index % depth];
        if wait(handle, slot)?.len() != size {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                "Short queued USB write",
            ));
        }
        let next = index + depth;
        if next < count {
            slot.prepare(|buffer| fill(next, buffer));
            slot.submit()?;
        }
    }
    Ok(())
}

fn pool(
    handle: &DeviceHandle<GlobalContext>,
    endpoint: u8,
    size: usize,
    depth: usize,
) -> io::Result<Vec<Slot>> {
    (0..depth)
        .map(|_| Slot::new(handle, endpoint, size))
        .collect()
}

fn wait<'a>(handle: &DeviceHandle<GlobalContext>, slot: &'a mut Slot) -> io::Result<&'a [u8]> {
    while !slot.is_complete() {
        match handle
            .context()
            .handle_events(Some(Duration::from_millis(100)))
        {
            Ok(()) | Err(rusb::Error::Interrupted) => {}
            Err(error) => return Err(io::Error::other(error)),
        }
    }
    slot.result()
}
