use crate::{filesystem, mount, transport::BulkTransport};
use std::error::Error;
use std::fs;
use std::io;
use std::os::unix::fs::{DirBuilderExt, MetadataExt};
use std::os::unix::net::UnixDatagram;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering::Relaxed};
use std::thread;
use std::time::{Duration, Instant};

static STOP: AtomicBool = AtomicBool::new(false);

extern "C" fn stop(_: libc::c_int) {
    STOP.store(true, Relaxed);
}

pub fn run(attachment: &str) -> Result<(), Box<dyn Error>> {
    let (port, address) = attachment
        .split_once(':')
        .ok_or("Expected BUS-PORTS:ADDRESS")?;
    let address: u8 = address.parse()?;
    let (bus, ports) = port.split_once('-').ok_or("Expected BUS-PORTS")?;
    if address == 0
        || bus.parse::<u8>().is_err()
        || ports.split('.').any(|part| part.parse::<u8>().is_err())
    {
        return Err("Invalid USB attachment".into());
    }
    let runtime = std::env::var_os("XDG_RUNTIME_DIR").ok_or("XDG_RUNTIME_DIR is required")?;
    let root = Path::new(&runtime).join("plugfs");
    if !root.is_absolute() {
        return Err("XDG_RUNTIME_DIR must be absolute".into());
    }
    match fs::DirBuilder::new().mode(0o700).create(&root) {
        Ok(()) => {}
        Err(error) if error.kind() == io::ErrorKind::AlreadyExists => {}
        Err(error) => return Err(error.into()),
    }
    let metadata = fs::symlink_metadata(&root)?;
    if !metadata.is_dir()
        || metadata.uid() != unsafe { libc::geteuid() }
        || metadata.mode() & 0o077 != 0
    {
        return Err("PlugFS runtime directory must be private and owned by this user".into());
    }
    for signal in [libc::SIGINT, libc::SIGTERM] {
        if unsafe { libc::signal(signal, stop as *const () as libc::sighandler_t) } == libc::SIG_ERR
        {
            return Err(io::Error::last_os_error().into());
        }
    }

    let path = root.join(port);
    let (device, handle) = crate::negotiate_selected(Some(port), "2", Some(address))?;
    tracing::info!(speed = ?device.speed(), "Negotiated USB link");
    let (_, input, output, packet) = crate::claim_bulk(&handle)?;
    // A rapid reattach may arrive while the previous session is unmounting.
    let deadline = Instant::now() + Duration::from_secs(12);
    loop {
        match fs::DirBuilder::new().mode(0o700).create(&path) {
            Ok(()) => break,
            Err(error)
                if error.kind() == io::ErrorKind::AlreadyExists
                    && !STOP.load(Relaxed)
                    && Instant::now() < deadline =>
            {
                thread::sleep(Duration::from_millis(100));
            }
            Err(error) => return Err(error.into()),
        }
    }
    tracing::info!(device = port, path = %path.display(), "Waiting for Android storage approval");
    let socket_path = root.join(format!("{port}.control"));
    let result = (|| {
        let control = UnixDatagram::bind(&socket_path)?;
        let result = filesystem::with_automount_client(
            BulkTransport::new(&handle, input, output, packet)
                .with_handshake_timeout(Duration::from_secs(25)),
            crate::protocol::MAX_V2_FRAME as u32,
            |client| {
                if let Err(error) = crate::pairing::authenticate(&client) {
                    tracing::warn!(%error, "Computer pairing unavailable for this connection");
                }
                serve_mounts(client, &path, &control)
            },
        );
        let cleanup = fs::remove_file(socket_path);
        result.and(cleanup)
    })();
    let cleanup = fs::remove_dir(path);
    result?;
    cleanup?;
    Ok(())
}

fn serve_mounts(client: filesystem::Client, path: &Path, control: &UnixDatagram) -> io::Result<()> {
    while !STOP.load(Relaxed) {
        // Discard requests that arrived while an earlier mount was already being prepared.
        control.set_nonblocking(true)?;
        let mut request = [0; 16];
        // Bound the drain so a client cannot starve the filesystem.
        for _ in 0..32 {
            if control.recv(&mut request).is_err() {
                break;
            }
        }
        mount::mount_until(client.clone(), path, false, Some(&STOP))?;
        control.set_nonblocking(false)?;
        control.set_read_timeout(Some(Duration::from_secs(1)))?;
        while !STOP.load(Relaxed) {
            // Keep the authorized accessory session available for remount while attached.
            client
                .call(0x11, 1u64.to_be_bytes().to_vec())
                .map_err(io::Error::from_raw_os_error)?;
            match control.recv(&mut request) {
                Ok(length) if &request[..length] == b"mount" => break,
                Ok(_) => {}
                Err(error)
                    if matches!(
                        error.kind(),
                        io::ErrorKind::WouldBlock
                            | io::ErrorKind::TimedOut
                            | io::ErrorKind::Interrupted
                    ) => {}
                Err(error) => return Err(error),
            }
        }
    }
    Ok(())
}
