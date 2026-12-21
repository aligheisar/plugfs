use crate::{
    protocol::{Hello, ProtocolError, V2_HEADER_LEN, V2Message, decode_v2, encode_v2},
    session,
    transport::BatchTransport,
};
use std::{
    io,
    sync::mpsc::{self, Receiver, SyncSender},
};

const CAP_READ_ONLY: u32 = 1;
const CAP_WRITE: u32 = 2;

pub struct Metadata {
    pub id: u64,
    pub directory: bool,
    pub size: Option<u64>,
    pub modified: Option<u64>,
    pub name: String,
}

fn take<'a>(input: &mut &'a [u8], count: usize) -> Result<&'a [u8], i32> {
    let (field, rest) = input.split_at_checked(count).ok_or(libc::EPROTO)?;
    *input = rest;
    Ok(field)
}

impl Metadata {
    pub fn decode(input: &mut &[u8]) -> Result<Self, i32> {
        let id = u64::from_be_bytes(take(input, 8)?.try_into().unwrap());
        let directory = match take(input, 1)?[0] {
            1 => false,
            2 => true,
            _ => return Err(libc::EPROTO),
        };
        let size = u64::from_be_bytes(take(input, 8)?.try_into().unwrap());
        let modified = u64::from_be_bytes(take(input, 8)?.try_into().unwrap());
        let len = u32::from_be_bytes(take(input, 4)?.try_into().unwrap()) as usize;
        let name = std::str::from_utf8(take(input, len)?).map_err(|_| libc::EPROTO)?;
        if id == 0
            || name.is_empty()
            || len > 255
            || matches!(name, "." | "..")
            || name.contains(['/', '\\', '\0'])
        {
            return Err(libc::EPROTO);
        }
        Ok(Self {
            id,
            directory,
            size: (size != u64::MAX).then_some(size),
            modified: (modified != u64::MAX).then_some(modified),
            name: name.into(),
        })
    }
}

struct Request {
    opcode: u8,
    body: Vec<u8>,
    reply: SyncSender<Result<Vec<u8>, i32>>,
}

#[derive(Clone)]
pub struct Client {
    requests: SyncSender<Request>,
    limits: Hello,
}

impl Client {
    pub fn call(&self, opcode: u8, body: Vec<u8>) -> Result<Vec<u8>, i32> {
        self.submit(opcode, body)?
            .recv()
            .map_err(|_| libc::ENODEV)?
    }

    pub fn submit(&self, opcode: u8, body: Vec<u8>) -> Result<Receiver<Result<Vec<u8>, i32>>, i32> {
        if body.len() > self.max_read() {
            return Err(libc::EINVAL);
        }
        let (reply, result) = mpsc::sync_channel(1);
        self.requests
            .send(Request {
                opcode,
                body,
                reply,
            })
            .map_err(|_| libc::ENODEV)?;
        Ok(result)
    }

    pub fn max_read(&self) -> usize {
        self.limits.max_frame as usize - V2_HEADER_LEN
    }

    pub fn writable(&self) -> bool {
        self.limits.capabilities & CAP_WRITE != 0
    }

    pub fn make_read_only(&mut self) {
        self.limits.capabilities &= !CAP_WRITE;
    }

    pub fn window(&self) -> usize {
        self.limits.max_outstanding as usize
    }
}

pub fn with_client<T>(
    transport: impl BatchTransport,
    write: bool,
    max_frame: u32,
    run: impl FnOnce(Client) -> io::Result<T>,
) -> io::Result<T> {
    let required = CAP_READ_ONLY | if write { CAP_WRITE } else { 0 };
    with_capabilities(transport, required, required, max_frame, run)
}

pub fn with_automount_client<T>(
    transport: impl BatchTransport,
    max_frame: u32,
    run: impl FnOnce(Client) -> io::Result<T>,
) -> io::Result<T> {
    with_capabilities(
        transport,
        CAP_READ_ONLY | CAP_WRITE,
        CAP_READ_ONLY,
        max_frame,
        run,
    )
}

fn with_capabilities<T>(
    mut transport: impl BatchTransport,
    offered: u32,
    required: u32,
    max_frame: u32,
    run: impl FnOnce(Client) -> io::Result<T>,
) -> io::Result<T> {
    let mut limits = session::negotiate_v2_with(&mut transport, offered, max_frame, 4)?;
    if limits.max_frame < 554 {
        limits.capabilities &= !CAP_WRITE;
    }
    tracing::info!(
        frame = limits.max_frame,
        outstanding = limits.max_outstanding,
        "Negotiated v2 limits"
    );
    if limits.capabilities & required != required || limits.max_frame < 512 {
        return Err(io::Error::other(
            "Android did not negotiate the requested storage capabilities",
        ));
    }
    let (requests, queue) = mpsc::sync_channel(limits.max_outstanding as usize);
    std::thread::scope(|scope| {
        let window = limits.clone();
        let worker = scope.spawn(move || serve(&mut transport, window, queue));
        let result = run(Client { requests, limits });
        let transport_result = worker
            .join()
            .map_err(|_| io::Error::other("USB session worker panicked"))?;
        result.and_then(|value| transport_result.map(|()| value))
    })
}

fn serve(
    transport: &mut impl BatchTransport,
    limits: Hello,
    queue: Receiver<Request>,
) -> io::Result<()> {
    let mut next = 2u64;
    let window = limits.max_outstanding as usize;
    let bulk_limit = window.saturating_sub(1).max(1);
    let mut deferred: Option<Request> = None;
    while let Ok(first) = deferred.take().map_or_else(|| queue.recv(), Ok) {
        let mut bulk = usize::from(matches!(first.opcode, 0x21 | 0x31));
        let mut batch = vec![first];
        for request in queue.try_iter().take(window - 1) {
            if matches!(request.opcode, 0x21 | 0x31) {
                if bulk == bulk_limit {
                    deferred = Some(request);
                    break;
                }
                bulk += 1;
            }
            batch.push(request);
        }
        let start = next;
        next = next
            .checked_add(batch.len() as u64)
            .ok_or_else(|| io::Error::other("request ID space exhausted"))?;
        let encoded = batch
            .iter_mut()
            .zip(start..next)
            .map(|(request, id)| {
                encode_v2(&V2Message {
                    minor: 0,
                    kind: 0,
                    opcode: request.opcode,
                    request_id: id,
                    body: std::mem::take(&mut request.body),
                })
            })
            .collect::<io::Result<Vec<_>>>()?;
        let mut pending = batch.into_iter().map(Some).collect::<Vec<_>>();
        let result = transport.exchange_batch(&encoded, |payload| {
            let response = decode_v2(&payload)?;
            let invalid = || io::Error::new(io::ErrorKind::InvalidData, "invalid filesystem reply");
            if payload.len() > limits.max_frame as usize
                || response.kind != 1
                || response.minor != 0
                || !(start..next).contains(&response.request_id)
            {
                return Err(invalid());
            }
            let request = pending[(response.request_id - start) as usize]
                .as_ref()
                .ok_or_else(invalid)?;
            let reply = match response.opcode {
                3 => Err(errno(ProtocolError::decode_body(&response.body)?.code)),
                opcode if opcode == request.opcode => Ok(response.body),
                _ => return Err(invalid()),
            };
            let _ = request.reply.send(reply);
            pending[(response.request_id - start) as usize] = None;
            Ok(())
        });
        if let Err(error) = result {
            for request in pending.into_iter().flatten() {
                let _ = request.reply.send(Err(libc::EIO));
            }
            return Err(error);
        }
    }
    session::goodbye_v2(transport, next)
}

fn errno(code: u32) -> i32 {
    match code {
        1 => libc::EINVAL,
        2 => libc::ENOENT,
        3 => libc::EACCES,
        4 => libc::ENOTDIR,
        5 => libc::EISDIR,
        6 => libc::EEXIST,
        7 => libc::EOPNOTSUPP,
        9 => libc::EBADF,
        10 => libc::ENOSPC,
        11 => libc::EMFILE,
        12 => libc::EPROTO,
        14 => libc::EINTR,
        16 => libc::EBUSY,
        17 => libc::EXDEV,
        18 => libc::EFBIG,
        19 => libc::ENOTEMPTY,
        _ => libc::EIO,
    }
}
