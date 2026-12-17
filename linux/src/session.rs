//! Sequential v1 request flows over a framed byte stream.

use std::io;

use crate::protocol::{MAX_FRAME, put_header};

pub trait SessionTransport {
    fn send_frame(&mut self, payload: &[u8]) -> io::Result<()>;
    fn receive_frame(&mut self) -> io::Result<Vec<u8>>;
}

pub fn verify_echo<T: SessionTransport>(transport: &mut T) -> io::Result<Vec<u8>> {
    transport.send_frame(b"PING")?;
    let response = transport.receive_frame()?;
    if response != b"PING" {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("Echo payload did not match PING: {response:02x?}"),
        ));
    }
    Ok(response)
}

pub fn start_upload<T: SessionTransport>(
    transport: &mut T,
    name: &[u8],
    size: u64,
) -> io::Result<()> {
    transport.send_frame(&put_header(name, size))?;
    validate_upload_reply(&transport.receive_frame()?, b"READY")
}

pub fn send_upload<T: SessionTransport, R: io::Read>(
    transport: &mut T,
    input: &mut R,
    size: u64,
) -> io::Result<()> {
    let mut remaining = size;
    let mut chunk = [0; MAX_FRAME];
    while remaining > 0 {
        let count = upload_chunk_size(remaining);
        input.read_exact(&mut chunk[..count])?;
        transport.send_frame(&chunk[..count])?;
        remaining -= count as u64;
    }
    transport.send_frame(b"DONE")
}

pub fn finish_upload<T: SessionTransport>(transport: &mut T, size: u64) -> io::Result<()> {
    validate_upload_reply(
        &transport.receive_frame()?,
        format!("OK\t{size}").as_bytes(),
    )
}

pub fn validate_upload_reply(response: &[u8], expected: &[u8]) -> io::Result<()> {
    if response == expected {
        Ok(())
    } else {
        Err(io::Error::other(format!(
            "Phone rejected the transfer: {}",
            String::from_utf8_lossy(response)
        )))
    }
}

pub fn upload_chunk_size(remaining: u64) -> usize {
    remaining.min(MAX_FRAME as u64) as usize
}

#[cfg(test)]
mod tests {
    use super::*;

    struct MemoryTransport {
        incoming: Vec<u8>,
        outgoing: Vec<Vec<u8>>,
    }

    impl SessionTransport for MemoryTransport {
        fn send_frame(&mut self, payload: &[u8]) -> io::Result<()> {
            self.outgoing.push(payload.to_vec());
            Ok(())
        }

        fn receive_frame(&mut self) -> io::Result<Vec<u8>> {
            Ok(self.incoming.clone())
        }
    }

    #[test]
    fn echo_session_uses_ping_and_checks_peer_reply() {
        let mut transport = MemoryTransport {
            incoming: b"PING".to_vec(),
            outgoing: Vec::new(),
        };
        let result = verify_echo(&mut transport).unwrap();
        assert_eq!(result, b"PING");
        assert_eq!(transport.outgoing, [b"PING"]);
    }

    #[test]
    fn session_chunks_uploads_at_the_v1_limit() {
        assert_eq!(upload_chunk_size(4097), 4096);
        assert_eq!(upload_chunk_size(12), 12);
    }

    #[test]
    fn upload_session_sends_metadata_chunks_and_completion() {
        let mut transport = MemoryTransport {
            incoming: b"READY".to_vec(),
            outgoing: Vec::new(),
        };
        start_upload(&mut transport, b"a.txt", 4097).unwrap();
        send_upload(&mut transport, &mut &vec![7u8; 4097][..], 4097).unwrap();
        transport.incoming = b"OK\t4097".to_vec();
        finish_upload(&mut transport, 4097).unwrap();
        assert_eq!(transport.outgoing[0], put_header(b"a.txt", 4097));
        assert_eq!(transport.outgoing[1], vec![7; 4096]);
        assert_eq!(transport.outgoing[2], [7]);
        assert_eq!(transport.outgoing[3], b"DONE");
    }
}
