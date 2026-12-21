use crate::filesystem::{Client, Metadata};
use fuser::{
    BsdFileFlags, Config, Errno, FileAttr, FileHandle, FileType, Filesystem, FopenFlags,
    Generation, INodeNo, InitFlags, KernelConfig, LockOwner, MountOption, OpenFlags, RenameFlags,
    ReplyAttr, ReplyCreate, ReplyData, ReplyDirectory, ReplyDirectoryPlus, ReplyEmpty, ReplyEntry,
    ReplyOpen, ReplyStatfs, ReplyWrite, Request, TimeOrNow, WriteFlags,
};
use std::collections::HashMap;
use std::ffi::OsStr;
use std::io;
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const READ_ONLY_TTL: Duration = Duration::from_secs(1);
const MAX_READ_AHEAD: u32 = 128 * 1024;
const GENERATION: Generation = Generation(1);

pub fn mount(client: Client, path: &Path, pipeline_reads: bool) -> io::Result<()> {
    mount_until(client, path, pipeline_reads, None)
}

pub fn mount_until(
    client: Client,
    path: &Path,
    pipeline_reads: bool,
    stop: Option<&std::sync::atomic::AtomicBool>,
) -> io::Result<()> {
    let cancelled = || stop.is_some_and(|flag| flag.load(std::sync::atomic::Ordering::Relaxed));
    let automatic = stop.is_some();
    let mut fs = authorized_fs(client, pipeline_reads, cancelled, automatic)?;
    let mut config = Config::default();
    config.n_threads = Some(fs.client.window());
    config.mount_options = vec![
        MountOption::FSName("plugfs".into()),
        MountOption::Subtype("plugfs".into()),
        if fs.client.writable() {
            MountOption::RW
        } else {
            MountOption::RO
        },
        MountOption::NoDev,
        MountOption::NoSuid,
        MountOption::NoExec,
        MountOption::DefaultPermissions,
    ];
    // Older Android builds return EOPNOTSUPP for this optional query.
    if !fs.client.writable() {
        fs.cache_pages = match fs.empty(0x3e, Vec::new()) {
            Ok(()) => true,
            Err(libc::EOPNOTSUPP) => false,
            Err(error) => return Err(io::Error::from_raw_os_error(error)),
        };
    }
    if !fs.cache_pages && stop.is_none() {
        return fuser::mount2(fs, path, &config);
    }
    let health_opcode = if fs.cache_pages { 0x3e } else { 0x11 };
    let client = fs.client.clone();
    let parents = Arc::clone(&fs.parents);
    let session = fuser::spawn_mount2(fs, path, &config)?;
    while !session.guard.is_finished() {
        std::thread::sleep(READ_ONLY_TTL);
        if !session.guard.is_finished() {
            let health = if cancelled() {
                Err(libc::EINTR)
            } else {
                let body = if health_opcode == 0x11 {
                    1u64.to_be_bytes().to_vec()
                } else {
                    Vec::new()
                };
                client.call(health_opcode, body)
            };
            if let Err(error) = health {
                // Lazy unmount alone leaves cached pages readable through open descriptors.
                let known = parents.lock().unwrap().keys().copied().collect::<Vec<_>>();
                let notifier = session.notifier();
                for ino in std::iter::once(1).chain(known) {
                    if let Err(failure) = notifier.inval_inode(INodeNo(ino), 0, 0) {
                        tracing::debug!(ino, %failure, "Kernel cache invalidation result");
                    }
                }
                drop(notifier);
                session.umount_and_join()?;
                return if cancelled() {
                    Ok(())
                } else {
                    Err(io::Error::from_raw_os_error(error))
                };
            }
        }
    }
    session.join()
}

fn authorized_fs(
    client: Client,
    pipeline_reads: bool,
    cancelled: impl Fn() -> bool,
    automatic: bool,
) -> io::Result<AndroidFs> {
    let read_window = if pipeline_reads {
        client.window().saturating_sub(1).max(1)
    } else {
        1
    };
    let mut fs = AndroidFs {
        client,
        read_window,
        cache_pages: false,
        parents: Arc::new(Mutex::new(HashMap::new())),
        uid: unsafe { libc::geteuid() },
        gid: unsafe { libc::getegid() },
    };
    let deadline = Instant::now() + Duration::from_secs(120);
    let mut prompted = false;
    loop {
        if cancelled() {
            return Err(io::ErrorKind::Interrupted.into());
        }
        let root = fs.metadata(1).and_then(|root| {
            if fs.client.writable() {
                match fs.empty(0x3b, Vec::new()) {
                    Err(libc::EACCES | libc::EOPNOTSUPP) if automatic => fs.client.make_read_only(),
                    result => result?,
                }
            }
            Ok(root)
        });
        match root {
            Ok(root) if root.directory => break,
            Ok(_) => return Err(io::Error::from_raw_os_error(libc::ENOTDIR)),
            Err(libc::EACCES) if Instant::now() < deadline => {
                if !prompted {
                    if fs.client.writable() {
                        eprintln!(
                            "Open PlugFS on Android and approve phone storage or the PlugFS workspace for write access."
                        );
                    } else {
                        eprintln!(
                            "Open PlugFS on Android and approve read access for this connection."
                        );
                    }
                    prompted = true;
                }
                std::thread::sleep(Duration::from_secs(1));
            }
            Err(error) => return Err(io::Error::from_raw_os_error(error)),
        }
    }
    Ok(fs)
}

pub fn bench_storage(client: Client, mib: u32, repeats: u32) -> io::Result<()> {
    const BLOCK: usize = 128 * 1024;
    let fs = authorized_fs(client, false, || false, false)?;
    let mut buffer: Vec<u8> = (0..BLOCK).map(|i| (i * 13 + (i >> 8) * 31) as u8).collect();
    let blocks = u64::from(mib) * 8;
    for rep in 1..=repeats {
        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(io::Error::other)?
            .as_nanos();
        let name = format!("plugfs-perf-{}-{stamp}.bin", std::process::id());
        let name = OsStr::new(&name);
        let parent = INodeNo(1);
        let (_, handle) = fs
            .create_entry(parent, name, Some(libc::O_RDWR))
            .map_err(io::Error::from_raw_os_error)?;
        let handle = handle.ok_or_else(|| io::Error::other("Create did not return a handle"))?;
        let result = (|| {
            let start = Instant::now();
            for index in 0..blocks {
                buffer[..8].copy_from_slice(&index.to_le_bytes());
                let count = fs
                    .write_bytes(handle, index * BLOCK as u64, &buffer)
                    .map_err(io::Error::from_raw_os_error)?;
                if count as usize != BLOCK {
                    return Err(io::Error::new(
                        io::ErrorKind::WriteZero,
                        "Short storage benchmark write",
                    ));
                }
            }
            let write_s = start.elapsed().as_secs_f64();
            let start = Instant::now();
            fs.mutate_empty(0x34, handle.0.to_be_bytes().to_vec())
                .map_err(io::Error::from_raw_os_error)?;
            let fsync_s = start.elapsed().as_secs_f64();
            let start = Instant::now();
            for index in 0..blocks {
                buffer[..8].copy_from_slice(&index.to_le_bytes());
                let data = fs
                    .read_bytes(handle, index * BLOCK as u64, BLOCK as u32)
                    .map_err(io::Error::from_raw_os_error)?;
                if data != buffer {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "Storage benchmark data mismatch",
                    ));
                }
            }
            let read_s = start.elapsed().as_secs_f64();
            println!(
                "{}",
                serde_json::json!({
                    "rep": rep, "mib": mib, "write_s": write_s, "read_s": read_s, "fsync_s": fsync_s,
                    "write_mibs": f64::from(mib) / write_s, "read_mibs": f64::from(mib) / read_s,
                })
            );
            Ok(())
        })();
        let release = fs.empty(0x22, handle.0.to_be_bytes().to_vec());
        let remove = named(parent, name).and_then(|body| fs.mutate_empty(0x38, body));
        result?;
        release.and(remove).map_err(io::Error::from_raw_os_error)?;
    }
    Ok(())
}

struct AndroidFs {
    client: Client,
    read_window: usize,
    cache_pages: bool,
    // Android never reuses IDs inside a session and caps their total count.
    // FUSE can forget its references without invalidating the corresponding remote IDs.
    parents: Arc<Mutex<HashMap<u64, u64>>>,
    uid: u32,
    gid: u32,
}

impl AndroidFs {
    fn ttl(&self) -> Duration {
        if self.client.writable() {
            Duration::ZERO
        } else {
            READ_ONLY_TTL
        }
    }

    fn metadata(&self, id: u64) -> Result<Metadata, i32> {
        let body = self.client.call(0x11, id.to_be_bytes().to_vec())?;
        let mut bytes = body.as_slice();
        let entry = Metadata::decode(&mut bytes)?;
        if entry.id != id || !bytes.is_empty() {
            return Err(libc::EPROTO);
        }
        Ok(entry)
    }

    fn lookup_entry(&self, parent: u64, name: &OsStr) -> Result<Metadata, i32> {
        let name = name.to_str().ok_or(libc::ENOENT)?;
        match name {
            "." => return self.metadata(parent),
            ".." => return self.metadata(self.parent(parent)?),
            _ => {}
        }
        if name.len() > 255 {
            return Err(libc::ENAMETOOLONG);
        }
        let mut request = parent.to_be_bytes().to_vec();
        request.extend_from_slice(&(name.len() as u32).to_be_bytes());
        request.extend_from_slice(name.as_bytes());
        let body = self.client.call(0x10, request)?;
        let mut bytes = body.as_slice();
        let entry = Metadata::decode(&mut bytes)?;
        if entry.name != name || !bytes.is_empty() {
            return Err(libc::EPROTO);
        }
        self.remember_parent(&entry, parent);
        Ok(entry)
    }

    fn parent(&self, ino: u64) -> Result<u64, i32> {
        if ino == 1 {
            return Ok(1);
        }
        self.parents
            .lock()
            .unwrap()
            .get(&ino)
            .copied()
            .ok_or(libc::ESTALE)
    }

    fn remember_parent(&self, entry: &Metadata, parent: u64) {
        if (entry.directory || self.cache_pages) && entry.id != 1 {
            self.parents.lock().unwrap().insert(entry.id, parent);
        }
    }

    fn attr(&self, entry: &Metadata) -> FileAttr {
        let modified = UNIX_EPOCH
            .checked_add(Duration::from_millis(entry.modified.unwrap_or(0)))
            .unwrap_or(UNIX_EPOCH);
        let size = entry.size.unwrap_or(0);
        FileAttr {
            ino: INodeNo(entry.id),
            size,
            blocks: size.div_ceil(512),
            atime: modified,
            mtime: modified,
            ctime: modified,
            crtime: UNIX_EPOCH,
            kind: if entry.directory {
                FileType::Directory
            } else {
                FileType::RegularFile
            },
            perm: (if entry.directory { 0o500 } else { 0o400 })
                | if self.client.writable() { 0o200 } else { 0 },
            nlink: if entry.directory { 2 } else { 1 },
            uid: self.uid,
            gid: self.gid,
            rdev: 0,
            blksize: 4096,
            flags: 0,
        }
    }

    fn open_handle(&self, opcode: u8, id: u64) -> Result<FileHandle, i32> {
        let bytes = self.client.call(opcode, id.to_be_bytes().to_vec())?;
        decode_handle(&bytes)
    }

    fn empty(&self, opcode: u8, bytes: Vec<u8>) -> Result<(), i32> {
        if !self.client.call(opcode, bytes)?.is_empty() {
            return Err(libc::EPROTO);
        }
        Ok(())
    }

    fn mutation(&self, opcode: u8, body: Vec<u8>) -> Result<Vec<u8>, i32> {
        if !self.client.writable() {
            return Err(libc::EROFS);
        }
        self.client.call(opcode, body)
    }

    fn mutate_empty(&self, opcode: u8, body: Vec<u8>) -> Result<(), i32> {
        if !self.mutation(opcode, body)?.is_empty() {
            return Err(libc::EPROTO);
        }
        Ok(())
    }

    fn create_entry(
        &self,
        parent: INodeNo,
        name: &OsStr,
        flags: Option<i32>,
    ) -> Result<(Metadata, Option<FileHandle>), i32> {
        let mut body = named(parent, name)?;
        if let Some(flags) = flags {
            body.push(u8::from(flags & libc::O_APPEND != 0));
        }
        let response = self.mutation(if flags.is_some() { 0x30 } else { 0x36 }, body)?;
        let mut bytes = response.as_slice();
        let handle = if flags.is_some() {
            let (field, rest) = bytes.split_at_checked(8).ok_or(libc::EPROTO)?;
            bytes = rest;
            Some(decode_handle(field)?)
        } else {
            None
        };
        let entry = Metadata::decode(&mut bytes)?;
        if !bytes.is_empty()
            || entry.directory != flags.is_none()
            || Some(entry.name.as_str()) != name.to_str()
        {
            return Err(libc::EPROTO);
        }
        self.remember_parent(&entry, parent.0);
        Ok((entry, handle))
    }

    fn write_bytes(&self, handle: FileHandle, offset: u64, data: &[u8]) -> Result<u32, i32> {
        let mut written = 0;
        for chunk in data.chunks(self.client.max_read() - 20) {
            let result = (|| {
                let position = offset.checked_add(written as u64).ok_or(libc::EFBIG)?;
                let mut body = handle.0.to_be_bytes().to_vec();
                body.extend_from_slice(&position.to_be_bytes());
                body.extend_from_slice(&(chunk.len() as u32).to_be_bytes());
                body.extend_from_slice(chunk);
                let bytes = self.mutation(0x31, body)?;
                let count = u32::from_be_bytes(bytes.try_into().map_err(|_| libc::EPROTO)?);
                if count == 0 || count as usize > chunk.len() {
                    return Err(libc::EIO);
                }
                Ok(count)
            })();
            match result {
                Ok(count) => {
                    written += count;
                    if (count as usize) < chunk.len() {
                        break;
                    }
                }
                Err(_) if written > 0 => break,
                Err(error) => return Err(error),
            }
        }
        Ok(written)
    }

    fn read_request(handle: FileHandle, offset: u64, count: usize) -> Vec<u8> {
        let mut request = handle.0.to_be_bytes().to_vec();
        request.extend_from_slice(&offset.to_be_bytes());
        request.extend_from_slice(&(count as u32).to_be_bytes());
        request
    }

    fn read_batch(
        &self,
        handle: FileHandle,
        offset: u64,
        size: usize,
        result: &mut Vec<u8>,
    ) -> Result<bool, i32> {
        let mut pending = Vec::with_capacity(self.read_window);
        let mut next = result.len();
        while next < size && pending.len() < self.read_window {
            let count = (size - next).min(self.client.max_read());
            let Some(position) = offset.checked_add(next as u64) else {
                // A short read in the current batch may finish before an
                // overflowing speculative offset ever becomes necessary.
                break;
            };
            let reply = self
                .client
                .submit(0x21, Self::read_request(handle, position, count))?;
            pending.push((count, reply));
            next += count;
        }
        if pending.is_empty() {
            return Err(libc::EOVERFLOW);
        }
        let mut pending = pending.into_iter();
        for (count, reply) in pending.by_ref() {
            let bytes = reply.recv().map_err(|_| libc::ENODEV)??;
            if bytes.len() > count {
                return Err(libc::EPROTO);
            }
            result.extend_from_slice(&bytes);
            if bytes.len() < count {
                // Discard prefetch past a short block. The next batch, if
                // needed, starts immediately after the actual bytes read.
                for (_, later) in pending {
                    let _ = later.recv();
                }
                return Ok(bytes.is_empty());
            }
        }
        Ok(false)
    }

    fn read_bytes(&self, handle: FileHandle, offset: u64, size: u32) -> Result<Vec<u8>, i32> {
        let mut result = Vec::with_capacity(size as usize);
        while result.len() < size as usize {
            if self.read_window > 1 && size as usize - result.len() > self.client.max_read() {
                if self.read_batch(handle, offset, size as usize, &mut result)? {
                    break;
                }
                continue;
            }
            let count = (size as usize - result.len()).min(self.client.max_read());
            let position = offset
                .checked_add(result.len() as u64)
                .ok_or(libc::EOVERFLOW)?;
            let bytes = self
                .client
                .call(0x21, Self::read_request(handle, position, count))?;
            if bytes.len() > count {
                return Err(libc::EPROTO);
            }
            if bytes.is_empty() {
                break;
            }
            result.extend(bytes);
        }
        Ok(result)
    }

    fn visit_directory(
        &self,
        ino: u64,
        handle: FileHandle,
        offset: u64,
        mut add: impl FnMut(&FileAttr, u64, &str) -> bool,
    ) -> Result<(), i32> {
        for (index, name) in [".", ".."]
            .into_iter()
            .enumerate()
            .skip(offset.min(2) as usize)
        {
            let id = if index == 0 { ino } else { self.parent(ino)? };
            if add(&self.attr(&self.metadata(id)?), index as u64 + 1, name) {
                return Ok(());
            }
        }

        let mut cookie = offset.saturating_sub(2);
        loop {
            let mut request = handle.0.to_be_bytes().to_vec();
            request.extend_from_slice(&cookie.to_be_bytes());
            let body = self.client.call(0x13, request)?;
            let (header, mut bytes) = body.split_at_checked(10).ok_or(libc::EPROTO)?;
            let next = u64::from_be_bytes(header[..8].try_into().unwrap());
            let count = u16::from_be_bytes(header[8..].try_into().unwrap());
            let end = cookie.checked_add(u64::from(count)).ok_or(libc::EPROTO)?;
            if usize::from(count) > bytes.len() / 30
                || end > u64::MAX - 2
                || (next != 0 && (count == 0 || next != end))
            {
                return Err(libc::EPROTO);
            }
            // Validate the entire frame before adding any of its entries to the kernel buffer.
            let entries = (0..count)
                .map(|_| Metadata::decode(&mut bytes))
                .collect::<Result<Vec<_>, _>>()?;
            if !bytes.is_empty() {
                return Err(libc::EPROTO);
            }
            for entry in entries {
                cookie += 1;
                self.remember_parent(&entry, ino);
                if add(&self.attr(&entry), cookie + 2, &entry.name) {
                    return Ok(());
                }
            }
            if next == 0 {
                return Ok(());
            }
        }
    }
}

fn decode_handle(bytes: &[u8]) -> Result<FileHandle, i32> {
    let handle = u64::from_be_bytes(bytes.try_into().map_err(|_| libc::EPROTO)?);
    if handle == 0 {
        return Err(libc::EPROTO);
    }
    Ok(FileHandle(handle))
}

fn named(parent: INodeNo, name: &OsStr) -> Result<Vec<u8>, i32> {
    let name = name.to_str().ok_or(libc::EINVAL)?;
    if name.len() > 255 {
        return Err(libc::ENAMETOOLONG);
    }
    let mut body = parent.0.to_be_bytes().to_vec();
    body.extend_from_slice(&(name.len() as u32).to_be_bytes());
    body.extend_from_slice(name.as_bytes());
    Ok(body)
}

fn reply_empty(reply: ReplyEmpty, result: Result<(), i32>) {
    match result {
        Ok(()) => reply.ok(),
        Err(error) => reply.error(Errno::from_i32(error)),
    }
}

impl Filesystem for AndroidFs {
    fn init(&mut self, _: &Request, config: &mut KernelConfig) -> io::Result<()> {
        let _ = config.add_capabilities(InitFlags::FUSE_DO_READDIRPLUS);
        if self.client.writable() {
            let _ = config.add_capabilities(InitFlags::FUSE_ATOMIC_O_TRUNC);
        }
        let _ = config.set_max_readahead(MAX_READ_AHEAD);
        let _ = config.add_capabilities(InitFlags::FUSE_DIRECT_IO_ALLOW_MMAP);
        Ok(())
    }

    fn lookup(&self, _: &Request, parent: INodeNo, name: &OsStr, reply: ReplyEntry) {
        match self.lookup_entry(parent.0, name) {
            Ok(entry) => reply.entry(&self.ttl(), &self.attr(&entry), GENERATION),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn getattr(&self, _: &Request, ino: INodeNo, _: Option<FileHandle>, reply: ReplyAttr) {
        match self.metadata(ino.0) {
            Ok(entry) => reply.attr(&self.ttl(), &self.attr(&entry)),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn open(&self, _: &Request, ino: INodeNo, flags: OpenFlags, reply: ReplyOpen) {
        let mut body = ino.0.to_be_bytes().to_vec();
        let write = flags.0 & libc::O_ACCMODE != libc::O_RDONLY || flags.0 & libc::O_TRUNC != 0;
        let result = if write {
            body.push(
                u8::from(flags.0 & libc::O_APPEND != 0)
                    | (u8::from(flags.0 & libc::O_TRUNC != 0) << 1),
            );
            self.mutation(0x23, body)
                .and_then(|bytes| decode_handle(&bytes))
        } else {
            self.open_handle(0x20, ino.0)
        };
        match result {
            Ok(handle) if self.cache_pages && !write => reply.opened(handle, FopenFlags::empty()),
            Ok(handle) => reply.opened(handle, FopenFlags::FOPEN_DIRECT_IO),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn read(
        &self,
        _: &Request,
        _: INodeNo,
        handle: FileHandle,
        offset: u64,
        size: u32,
        _: OpenFlags,
        _: Option<LockOwner>,
        reply: ReplyData,
    ) {
        match self.read_bytes(handle, offset, size) {
            Ok(bytes) => reply.data(&bytes),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn write(
        &self,
        _: &Request,
        _: INodeNo,
        handle: FileHandle,
        offset: u64,
        data: &[u8],
        _: WriteFlags,
        _: OpenFlags,
        _: Option<LockOwner>,
        reply: ReplyWrite,
    ) {
        match self.write_bytes(handle, offset, data) {
            Ok(count) => reply.written(count),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn create(
        &self,
        _: &Request,
        parent: INodeNo,
        name: &OsStr,
        _: u32,
        _: u32,
        flags: i32,
        reply: ReplyCreate,
    ) {
        match self.create_entry(parent, name, Some(flags)) {
            Ok((entry, Some(handle))) => reply.created(
                &self.ttl(),
                &self.attr(&entry),
                GENERATION,
                handle,
                FopenFlags::FOPEN_DIRECT_IO,
            ),
            Ok(_) => reply.error(Errno::EPROTO),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn mkdir(&self, _: &Request, parent: INodeNo, name: &OsStr, _: u32, _: u32, reply: ReplyEntry) {
        match self.create_entry(parent, name, None) {
            Ok((entry, _)) => reply.entry(&self.ttl(), &self.attr(&entry), GENERATION),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn unlink(&self, _: &Request, parent: INodeNo, name: &OsStr, reply: ReplyEmpty) {
        reply_empty(
            reply,
            named(parent, name).and_then(|body| self.mutate_empty(0x38, body)),
        );
    }

    fn rmdir(&self, _: &Request, parent: INodeNo, name: &OsStr, reply: ReplyEmpty) {
        reply_empty(
            reply,
            named(parent, name).and_then(|body| self.mutate_empty(0x37, body)),
        );
    }

    fn rename(
        &self,
        _: &Request,
        parent: INodeNo,
        name: &OsStr,
        destination: INodeNo,
        new_name: &OsStr,
        flags: RenameFlags,
        reply: ReplyEmpty,
    ) {
        let result = (|| {
            if !flags.difference(RenameFlags::RENAME_NOREPLACE).is_empty() {
                return Err(libc::EOPNOTSUPP);
            }
            let mut body = named(parent, name)?;
            body.extend(named(destination, new_name)?);
            let source = self.lookup_entry(parent.0, name)?;
            let opcode = if flags.contains(RenameFlags::RENAME_NOREPLACE) {
                0x3c
            } else {
                0x39
            };
            self.mutate_empty(opcode, body)?;
            self.remember_parent(&source, destination.0);
            Ok(())
        })();
        reply_empty(reply, result);
    }

    fn flush(&self, _: &Request, _: INodeNo, handle: FileHandle, _: LockOwner, reply: ReplyEmpty) {
        let result = if self.client.writable() {
            self.mutate_empty(0x33, handle.0.to_be_bytes().to_vec())
        } else {
            Ok(())
        };
        reply_empty(reply, result);
    }

    fn fsync(&self, _: &Request, _: INodeNo, handle: FileHandle, _: bool, reply: ReplyEmpty) {
        let result = if self.client.writable() {
            self.mutate_empty(0x34, handle.0.to_be_bytes().to_vec())
        } else {
            Ok(())
        };
        reply_empty(reply, result);
    }

    fn setattr(
        &self,
        _: &Request,
        ino: INodeNo,
        mode: Option<u32>,
        uid: Option<u32>,
        gid: Option<u32>,
        size: Option<u64>,
        atime: Option<TimeOrNow>,
        mtime: Option<TimeOrNow>,
        ctime: Option<SystemTime>,
        handle: Option<FileHandle>,
        crtime: Option<SystemTime>,
        chgtime: Option<SystemTime>,
        bkuptime: Option<SystemTime>,
        flags: Option<BsdFileFlags>,
        reply: ReplyAttr,
    ) {
        let result = (|| {
            if mode.is_some()
                || uid.is_some()
                || gid.is_some()
                || atime.is_some()
                || mtime.is_some()
                || ctime.is_some()
                || crtime.is_some()
                || chgtime.is_some()
                || bkuptime.is_some()
                || flags.is_some()
            {
                return Err(libc::EOPNOTSUPP);
            }
            let Some(size) = size else {
                return self.metadata(ino.0);
            };
            let mut body = ino.0.to_be_bytes().to_vec();
            body.extend_from_slice(&size.to_be_bytes());
            body.extend_from_slice(&handle.map_or(0, |f| f.0).to_be_bytes());
            let response = self.mutation(0x35, body)?;
            let mut bytes = response.as_slice();
            let entry = Metadata::decode(&mut bytes)?;
            if entry.id != ino.0 || !bytes.is_empty() {
                return Err(libc::EPROTO);
            }
            Ok(entry)
        })();
        match result {
            Ok(entry) => reply.attr(&self.ttl(), &self.attr(&entry)),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn release(
        &self,
        _: &Request,
        _: INodeNo,
        handle: FileHandle,
        _: OpenFlags,
        _: Option<LockOwner>,
        _: bool,
        reply: ReplyEmpty,
    ) {
        match self.empty(0x22, handle.0.to_be_bytes().to_vec()) {
            Ok(()) => reply.ok(),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn opendir(&self, _: &Request, ino: INodeNo, _: OpenFlags, reply: ReplyOpen) {
        match self.open_handle(0x12, ino.0) {
            Ok(handle) if self.cache_pages => reply.opened(handle, FopenFlags::FOPEN_CACHE_DIR),
            Ok(handle) => reply.opened(handle, FopenFlags::empty()),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn readdir(
        &self,
        _: &Request,
        ino: INodeNo,
        handle: FileHandle,
        offset: u64,
        mut reply: ReplyDirectory,
    ) {
        match self.visit_directory(ino.0, handle, offset, |attr, next, name| {
            reply.add(attr.ino, next, attr.kind, name)
        }) {
            Ok(()) => reply.ok(),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn readdirplus(
        &self,
        _: &Request,
        ino: INodeNo,
        handle: FileHandle,
        offset: u64,
        mut reply: ReplyDirectoryPlus,
    ) {
        let ttl = if self.cache_pages {
            self.ttl()
        } else {
            Duration::ZERO
        };
        match self.visit_directory(ino.0, handle, offset, |attr, next, name| {
            reply.add(attr.ino, next, name, &ttl, attr, GENERATION)
        }) {
            Ok(()) => reply.ok(),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn fsyncdir(&self, _: &Request, _: INodeNo, handle: FileHandle, _: bool, reply: ReplyEmpty) {
        reply_empty(
            reply,
            self.mutate_empty(0x3d, handle.0.to_be_bytes().to_vec()),
        );
    }

    fn releasedir(
        &self,
        _: &Request,
        _: INodeNo,
        handle: FileHandle,
        _: OpenFlags,
        reply: ReplyEmpty,
    ) {
        match self.empty(0x14, handle.0.to_be_bytes().to_vec()) {
            Ok(()) => reply.ok(),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn statfs(&self, _: &Request, _: INodeNo, reply: ReplyStatfs) {
        match self.empty(0x3a, Vec::new()) {
            Ok(()) => reply.statfs(0, 0, 0, 0, 0, 4096, 255, 4096),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }
}
