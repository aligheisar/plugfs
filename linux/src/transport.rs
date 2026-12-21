//! USB bulk and developer loopback transport adapters. Protocol framing stays in `protocol`.

use crate::protocol;
use rusb::{DeviceHandle, GlobalContext};
use std::{
    io,
    time::{Duration, Instant},
};

pub trait BatchTransport: crate::session::SessionTransport + Send {
    fn exchange_batch(
        &mut self,
        requests: &[Vec<u8>],
        on_reply: impl FnMut(Vec<u8>) -> io::Result<()> + Send,
    ) -> io::Result<()>;
}

pub struct BulkTransport<'a> {
    handshake_deadline: Option<Instant>,
    reader: BulkReader<'a>,
    writer: BulkWriter<'a>,
}

struct BulkReader<'a> {
    handle: &'a DeviceHandle<GlobalContext>,
    input: u8,
    pending: Vec<u8>,
    chunk: Box<[u8]>,
    limit: usize,
}

struct BulkWriter<'a> {
    handle: &'a DeviceHandle<GlobalContext>,
    output: u8,
    packet_size: usize,
    frame: Vec<u8>,
    limit: usize,
}

impl<'a> BulkTransport<'a> {
    pub fn new(
        handle: &'a DeviceHandle<GlobalContext>,
        input: u8,
        output: u8,
        packet_size: usize,
    ) -> Self {
        Self {
            handshake_deadline: None,
            reader: BulkReader {
                handle,
                input,
                pending: Vec::new(),
                chunk: vec![0; 16 * 1024].into_boxed_slice(),
                limit: protocol::MAX_FRAME,
            },
            writer: BulkWriter {
                handle,
                output,
                packet_size,
                frame: Vec::new(),
                limit: protocol::MAX_FRAME,
            },
        }
    }

    pub fn with_handshake_timeout(mut self, timeout: Duration) -> Self {
        self.handshake_deadline = Some(Instant::now() + timeout);
        self
    }

    pub fn send_frame(&mut self, payload: &[u8]) -> io::Result<()> {
        self.writer.send_until(
            payload,
            self.handshake_deadline
                .unwrap_or_else(|| Instant::now() + Duration::from_secs(5)),
        )
    }

    pub fn receive_frame(&mut self) -> io::Result<Vec<u8>> {
        match self.handshake_deadline.take() {
            Some(deadline) => self.reader.receive_until(deadline),
            None => self.reader.receive_frame(),
        }
    }
}

impl BatchTransport for BulkTransport<'_> {
    /// One reader and one writer operate independently on distinct endpoints.
    fn exchange_batch(
        &mut self,
        requests: &[Vec<u8>],
        mut on_reply: impl FnMut(Vec<u8>) -> io::Result<()> + Send,
    ) -> io::Result<()> {
        let reader = &mut self.reader;
        let writer = &mut self.writer;
        let deadline = Instant::now() + Duration::from_secs(10);
        exchange_frames(
            requests,
            |payload| writer.send_until(payload, deadline),
            || reader.receive_until(deadline),
            &mut on_reply,
        )
    }
}

impl BulkWriter<'_> {
    fn send_until(&mut self, payload: &[u8], deadline: Instant) -> io::Result<()> {
        if payload.is_empty() || payload.len() > self.limit {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Invalid outgoing frame length",
            ));
        }
        self.frame.clear();
        self.frame
            .extend_from_slice(&(payload.len() as u32).to_be_bytes());
        self.frame.extend_from_slice(payload);
        let write = |chunk: &[u8]| {
            self.handle
                .write_bulk(self.output, chunk, remaining(deadline)?)
                .map_err(io::Error::other)
        };
        // Terminate packet-aligned OUT frames with short transfers. The gadget
        // may otherwise wait for more bytes before returning its read.
        let split = self.frame.len() - usize::from(self.frame.len() % self.packet_size == 0);
        let (first, last) = self.frame.split_at(split);
        write_all(first, write)?;
        write_all(last, write)
    }
}

impl BulkReader<'_> {
    fn receive_frame(&mut self) -> io::Result<Vec<u8>> {
        self.receive_until(Instant::now() + Duration::from_secs(10))
    }

    fn receive_until(&mut self, deadline: Instant) -> io::Result<Vec<u8>> {
        read_frame_into(&mut self.pending, &mut self.chunk, self.limit, |chunk| {
            loop {
                let count = self
                    .handle
                    .read_bulk(self.input, chunk, remaining(deadline)?)
                    .map_err(io::Error::other)?;
                if count != 0 {
                    return Ok(count);
                }
            }
        })
    }
}

fn exchange_frames(
    requests: &[Vec<u8>],
    mut send: impl FnMut(&[u8]) -> io::Result<()>,
    mut read: impl FnMut() -> io::Result<Vec<u8>> + Send,
    mut on_reply: impl FnMut(Vec<u8>) -> io::Result<()> + Send,
) -> io::Result<()> {
    if let [request] = requests {
        send(request)?;
        return on_reply(read()?);
    }

    std::thread::scope(|scope| {
        let receive = scope.spawn(|| {
            for _ in requests {
                on_reply(read()?)?;
            }
            Ok(())
        });
        let sent = requests.iter().try_for_each(|payload| send(payload));
        let received = receive
            .join()
            .map_err(|_| io::Error::other("USB reader panicked"))?;
        sent.and(received)
    })
}

pub(crate) fn remaining(deadline: Instant) -> io::Result<Duration> {
    let remaining = deadline.saturating_duration_since(Instant::now());
    // libusb interprets a zero millisecond timeout as an infinite wait.
    if remaining < Duration::from_millis(1) {
        return Err(io::Error::from(io::ErrorKind::TimedOut));
    }
    Ok(remaining)
}

fn write_all(
    mut bytes: &[u8],
    mut write: impl FnMut(&[u8]) -> io::Result<usize>,
) -> io::Result<()> {
    while !bytes.is_empty() {
        let written = write(bytes)?;
        if written == 0 {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                "USB bulk write made no progress",
            ));
        }
        bytes = &bytes[written..];
    }
    Ok(())
}

#[cfg(test)]
fn read_frame(
    pending: &mut Vec<u8>,
    mut read: impl FnMut(&mut [u8]) -> io::Result<usize>,
) -> io::Result<Vec<u8>> {
    read_frame_into(
        pending,
        &mut [0; protocol::MAX_FRAME + 4],
        protocol::MAX_FRAME,
        &mut read,
    )
}

fn read_frame_into(
    pending: &mut Vec<u8>,
    chunk: &mut [u8],
    limit: usize,
    mut read: impl FnMut(&mut [u8]) -> io::Result<usize>,
) -> io::Result<Vec<u8>> {
    loop {
        if pending.len() >= 4 {
            let size =
                u32::from_be_bytes(pending[..4].try_into().expect("four-byte header")) as usize;
            if size == 0 || size > limit {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "Invalid response frame length",
                ));
            }
            let frame_len = 4 + size;
            if pending.len() >= frame_len {
                let payload = pending[4..frame_len].to_vec();
                pending.drain(..frame_len);
                return Ok(payload);
            }
        }
        let count = read(chunk)?;
        if count == 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "USB response ended before the frame was complete",
            ));
        }
        pending.extend_from_slice(&chunk[..count]);
    }
}

impl crate::session::SessionTransport for BulkTransport<'_> {
    fn set_frame_limit(&mut self, limit: usize) {
        self.reader.limit = limit;
        self.writer.limit = limit;
    }

    fn send_frame(&mut self, payload: &[u8]) -> io::Result<()> {
        BulkTransport::send_frame(self, payload)
    }

    fn receive_frame(&mut self) -> io::Result<Vec<u8>> {
        BulkTransport::receive_frame(self)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn negotiated_record_spans_multiple_usb_reads() {
        let size = protocol::MAX_V2_FRAME;
        let payload = (0..size).map(|i| i as u8).collect::<Vec<_>>();
        let mut bytes = (size as u32).to_be_bytes().to_vec();
        bytes.extend_from_slice(&payload);
        bytes.extend_from_slice(&[0, 0, 0, 1, 42]);
        let mut source = bytes.as_slice();
        let mut pending = Vec::new();
        let actual = read_frame_into(&mut pending, &mut [0; 16384], size, |buf| {
            io::Read::read(&mut source, buf)
        })
        .unwrap();
        assert_eq!(actual, payload);
        assert_eq!(pending, [0, 0, 0, 1, 42]);
    }

    #[test]
    fn expired_deadline_never_becomes_an_infinite_usb_timeout() {
        let expired = Instant::now() - Duration::from_secs(1);
        assert_eq!(
            remaining(expired).unwrap_err().kind(),
            io::ErrorKind::TimedOut
        );
    }

    #[test]
    fn one_request_write_failure_returns_without_starting_a_read() {
        let error = exchange_frames(
            &[vec![1]],
            |_| Err(io::Error::from(io::ErrorKind::BrokenPipe)),
            || panic!("read started despite the write failure"),
            |_| panic!("unexpected reply"),
        )
        .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::BrokenPipe);
    }

    #[test]
    fn concurrent_batch_propagates_disconnect_with_replies_pending() {
        let (sent, received) = std::sync::mpsc::sync_channel(2);
        let mut replies = Vec::new();
        let complete = protocol::encode_frame(&[2]).unwrap();
        let incomplete = protocol::encode_frame(&[1]).unwrap();
        let joined = [complete, incomplete[..4].to_vec()].concat();
        let mut fragments = [joined[..2].to_vec(), joined[2..].to_vec()].into_iter();
        let mut pending = Vec::new();
        let mut first = true;
        let error = exchange_frames(
            &[vec![1], vec![2]],
            |bytes| {
                sent.send(bytes[0]).unwrap();
                Ok(())
            },
            move || {
                if std::mem::take(&mut first) {
                    assert_eq!(received.recv_timeout(Duration::from_secs(1)).unwrap(), 1);
                    assert_eq!(received.recv_timeout(Duration::from_secs(1)).unwrap(), 2);
                }
                read_frame(&mut pending, |buffer| {
                    let Some(chunk) = fragments.next() else {
                        return Ok(0);
                    };
                    buffer[..chunk.len()].copy_from_slice(&chunk);
                    Ok(chunk.len())
                })
            },
            |reply| {
                replies.push(reply);
                Ok(())
            },
        )
        .unwrap_err();
        assert_eq!(replies, [vec![2]]);
        assert_eq!(error.kind(), io::ErrorKind::UnexpectedEof);
    }

    #[derive(Default)]
    struct FrameReader {
        pending: Vec<u8>,
    }

    impl FrameReader {
        fn receive(&mut self, chunks: &mut impl Iterator<Item = Vec<u8>>) -> io::Result<Vec<u8>> {
            read_frame(&mut self.pending, |buffer| {
                let chunk = chunks
                    .next()
                    .ok_or_else(|| io::Error::from(io::ErrorKind::UnexpectedEof))?;
                if chunk.len() > buffer.len() {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "USB read exceeded frame buffer",
                    ));
                }
                buffer[..chunk.len()].copy_from_slice(&chunk);
                Ok(chunk.len())
            })
        }
    }

    #[test]
    fn retains_coalesced_frames_and_fragmented_bytes() {
        let mut reader = FrameReader::default();
        let first = protocol::encode_frame(b"PING").unwrap();
        let second = protocol::encode_frame(b"READY").unwrap();
        let joined = [first, second].concat();
        let mut chunks = vec![joined[..2].to_vec(), joined[2..].to_vec()].into_iter();
        assert_eq!(reader.receive(&mut chunks).unwrap(), b"PING");
        assert_eq!(reader.receive(&mut chunks).unwrap(), b"READY");
        assert!(chunks.next().is_none());
    }

    #[test]
    fn rejects_invalid_and_oversized_frame_lengths() {
        for size in [0, (protocol::MAX_FRAME + 1) as u32] {
            let mut reader = FrameReader::default();
            let bytes = size.to_be_bytes().to_vec();
            assert_eq!(
                reader.receive(&mut [bytes].into_iter()).unwrap_err().kind(),
                io::ErrorKind::InvalidData
            );
        }
        let mut reader = FrameReader::default();
        let oversized_read = vec![0; protocol::MAX_FRAME + 5];
        assert_eq!(
            reader
                .receive(&mut [oversized_read].into_iter())
                .unwrap_err()
                .kind(),
            io::ErrorKind::InvalidData
        );
    }

    #[test]
    fn partial_writes_finish_and_zero_or_timeout_stops() {
        let mut output = Vec::new();
        write_all(b"abcdef", |bytes| {
            let count = bytes.len().min(2);
            output.extend_from_slice(&bytes[..count]);
            Ok(count)
        })
        .unwrap();
        assert_eq!(output, b"abcdef");
        assert_eq!(
            write_all(b"x", |_| Ok(0)).unwrap_err().kind(),
            io::ErrorKind::WriteZero
        );
        let error = write_all(b"x", |_| Err(io::Error::other(rusb::Error::Timeout))).unwrap_err();
        assert_eq!(
            error
                .get_ref()
                .and_then(|e| e.downcast_ref::<rusb::Error>()),
            Some(&rusb::Error::Timeout)
        );
    }

    #[test]
    fn usb_timeout_is_preserved_after_partial_response() {
        let mut pending = Vec::new();
        let mut first = true;
        let error = read_frame(&mut pending, |buffer| {
            if first {
                first = false;
                buffer[..5].copy_from_slice(&[0, 0, 0, 4, b'P']);
                Ok(5)
            } else {
                Err(io::Error::other(rusb::Error::Timeout))
            }
        })
        .unwrap_err();
        assert_eq!(
            error
                .get_ref()
                .and_then(|e| e.downcast_ref::<rusb::Error>()),
            Some(&rusb::Error::Timeout)
        );
        assert_eq!(pending, [0, 0, 0, 4, b'P']);
    }

    #[test]
    fn consumes_partial_header_and_payload_reads() {
        let frame = protocol::encode_frame(b"fragmented payload").unwrap();
        let chunks = frame.chunks(1).map(<[u8]>::to_vec).collect::<Vec<_>>();
        let mut reader = FrameReader::default();
        assert_eq!(
            reader.receive(&mut chunks.into_iter()).unwrap(),
            b"fragmented payload"
        );
    }

    #[test]
    fn partial_response_is_unexpected_eof_and_timeout_is_preserved() {
        let mut reader = FrameReader::default();
        let incomplete = vec![vec![0, 0], vec![0, 4, b'P']];
        assert_eq!(
            reader
                .receive(&mut incomplete.into_iter())
                .unwrap_err()
                .kind(),
            io::ErrorKind::UnexpectedEof
        );

        let mut reader = FrameReader::default();
        let timeout = io::Error::new(io::ErrorKind::TimedOut, "read timed out");
        let error = read_frame(&mut reader.pending, |_| {
            Err(io::Error::new(timeout.kind(), timeout.to_string()))
        })
        .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    }

    #[test]
    fn coalesced_frames_are_returned_one_at_a_time_even_when_larger_than_one_frame_buffer() {
        let first = protocol::encode_frame(b"one").unwrap();
        let second = protocol::encode_frame(&vec![b'x'; protocol::MAX_FRAME]).unwrap();
        let third = protocol::encode_frame(b"three").unwrap();
        let joined = [first, second, third].concat();
        let mut reader = FrameReader::default();
        let mut chunks = vec![
            joined[..protocol::MAX_FRAME + 4].to_vec(),
            joined[protocol::MAX_FRAME + 4..].to_vec(),
        ]
        .into_iter();
        assert_eq!(reader.receive(&mut chunks).unwrap(), b"one");
        assert_eq!(
            reader.receive(&mut chunks).unwrap(),
            vec![b'x'; protocol::MAX_FRAME]
        );
        assert_eq!(reader.receive(&mut chunks).unwrap(), b"three");
    }
}
