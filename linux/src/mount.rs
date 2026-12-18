use crate::filesystem::{Client, Metadata};
use fuser::{
    Config, Errno, FileAttr, FileHandle, FileType, Filesystem, FopenFlags, Generation, INodeNo,
    InitFlags, KernelConfig, LockOwner, MountOption, OpenFlags, ReplyAttr, ReplyData,
    ReplyDirectory, ReplyDirectoryPlus, ReplyEmpty, ReplyEntry, ReplyOpen, ReplyStatfs, Request,
};
use std::collections::HashMap;
use std::ffi::OsStr;
use std::io;
use std::path::Path;
use std::sync::Mutex;
use std::time::{Duration, Instant, UNIX_EPOCH};

const TTL: Duration = Duration::ZERO;
const GENERATION: Generation = Generation(1);

pub fn mount(client: Client, path: &Path) -> io::Result<()> {
    let mut config = Config::default();
    config.n_threads = Some(client.window());
    config.mount_options = vec![
        MountOption::FSName("plugfs".into()),
        MountOption::Subtype("plugfs".into()),
        MountOption::RO,
        MountOption::NoDev,
        MountOption::NoSuid,
        MountOption::NoExec,
        MountOption::DefaultPermissions,
    ];
    // Check access to the authorized root before exposing the mount.
    let fs = AndroidFs {
        client,
        parents: Mutex::new(HashMap::new()),
        uid: unsafe { libc::geteuid() },
        gid: unsafe { libc::getegid() },
    };
    let deadline = Instant::now() + Duration::from_secs(120);
    let mut prompted = false;
    loop {
        match fs.metadata(1) {
            Ok(root) if root.directory => break,
            Ok(_) => return Err(io::Error::from_raw_os_error(libc::ENOTDIR)),
            Err(libc::EACCES) if Instant::now() < deadline => {
                if !prompted {
                    eprintln!(
                        "Open PlugFS on Android and approve read access for this connection."
                    );
                    prompted = true;
                }
                std::thread::sleep(Duration::from_secs(1));
            }
            Err(error) => return Err(io::Error::from_raw_os_error(error)),
        }
    }
    fuser::mount2(fs, path, &config)
}

struct AndroidFs {
    client: Client,
    // Android never reuses IDs inside a session and caps their total count.
    // FUSE can forget its references without invalidating the corresponding remote IDs.
    parents: Mutex<HashMap<u64, u64>>,
    uid: u32,
    gid: u32,
}

impl AndroidFs {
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
        if entry.directory && entry.id != 1 {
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
            perm: if entry.directory { 0o500 } else { 0o400 },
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
        let handle = u64::from_be_bytes(bytes.try_into().map_err(|_| libc::EPROTO)?);
        if handle == 0 {
            return Err(libc::EPROTO);
        }
        Ok(FileHandle(handle))
    }

    fn empty(&self, opcode: u8, bytes: Vec<u8>) -> Result<(), i32> {
        if !self.client.call(opcode, bytes)?.is_empty() {
            return Err(libc::EPROTO);
        }
        Ok(())
    }

    fn read_bytes(&self, handle: FileHandle, offset: u64, size: u32) -> Result<Vec<u8>, i32> {
        let mut result = Vec::with_capacity(size as usize);
        while result.len() < size as usize {
            let count = (size as usize - result.len()).min(self.client.max_read());
            let position = offset
                .checked_add(result.len() as u64)
                .ok_or(libc::EOVERFLOW)?;
            let mut request = handle.0.to_be_bytes().to_vec();
            request.extend_from_slice(&position.to_be_bytes());
            request.extend_from_slice(&(count as u32).to_be_bytes());
            let bytes = self.client.call(0x21, request)?;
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

impl Filesystem for AndroidFs {
    fn init(&mut self, _: &Request, config: &mut KernelConfig) -> io::Result<()> {
        let _ = config.add_capabilities(InitFlags::FUSE_DO_READDIRPLUS);
        let _ = config.add_capabilities(InitFlags::FUSE_DIRECT_IO_ALLOW_MMAP);
        Ok(())
    }

    fn lookup(&self, _: &Request, parent: INodeNo, name: &OsStr, reply: ReplyEntry) {
        match self.lookup_entry(parent.0, name) {
            Ok(entry) => reply.entry(&TTL, &self.attr(&entry), GENERATION),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn getattr(&self, _: &Request, ino: INodeNo, _: Option<FileHandle>, reply: ReplyAttr) {
        match self.metadata(ino.0) {
            Ok(entry) => reply.attr(&TTL, &self.attr(&entry)),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
    }

    fn open(&self, _: &Request, ino: INodeNo, flags: OpenFlags, reply: ReplyOpen) {
        if flags.0 & libc::O_ACCMODE != libc::O_RDONLY {
            reply.error(Errno::EROFS);
            return;
        }
        match self.open_handle(0x20, ino.0) {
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
        match self.visit_directory(ino.0, handle, offset, |attr, next, name| {
            reply.add(attr.ino, next, name, &TTL, attr, GENERATION)
        }) {
            Ok(()) => reply.ok(),
            Err(error) => reply.error(Errno::from_i32(error)),
        }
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
