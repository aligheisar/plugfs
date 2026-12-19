//! Sequential v1 request flows over a framed byte stream.

use std::io;

use crate::protocol::{MAX_FRAME, put_header};

pub trait SessionTransport {
    fn send_frame(&mut self, payload: &[u8]) -> io::Result<()>;
    fn receive_frame(&mut self) -> io::Result<Vec<u8>>;
    fn set_frame_limit(&mut self, _limit: usize) {}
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

/// Verify the negotiated control messages, failing closed on a v1 echo or invalid response.
pub fn negotiate_v2<T: SessionTransport>(transport: &mut T) -> io::Result<crate::protocol::Hello> {
    negotiate_v2_with(transport, 0, crate::protocol::MAX_V2_FRAME as u32, 4)
}

pub fn negotiate_v2_with<T: SessionTransport>(
    transport: &mut T,
    capabilities: u32,
    max_frame: u32,
    max_outstanding: u32,
) -> io::Result<crate::protocol::Hello> {
    use crate::protocol::{Hello, V2Message, decode_v2, encode_v2};
    let offer = Hello {
        min_minor: 0,
        max_minor: 0,
        max_frame,
        max_outstanding,
        capabilities,
    };
    let hello = V2Message {
        minor: 0,
        kind: 0,
        opcode: 1,
        request_id: 1,
        body: offer.encode_body()?,
    };
    transport.send_frame(&encode_v2(&hello)?)?;
    let response = decode_v2(&transport.receive_frame()?)?;
    if response.kind != 1 || response.opcode != 1 || response.request_id != 1 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid HELLO response",
        ));
    }
    let selected = Hello::decode_body(&response.body)?;
    if selected.min_minor != 0
        || selected.max_minor != 0
        || !(64..=offer.max_frame).contains(&selected.max_frame)
        || !(1..=offer.max_outstanding).contains(&selected.max_outstanding)
        || selected.capabilities & !offer.capabilities != 0
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid HELLO selection",
        ));
    }
    transport.set_frame_limit(selected.max_frame as usize);
    Ok(selected)
}

pub fn goodbye_v2<T: SessionTransport>(transport: &mut T, id: u64) -> io::Result<()> {
    use crate::protocol::{V2Message, decode_v2, encode_v2};
    let goodbye = V2Message {
        minor: 0,
        kind: 0,
        opcode: 2,
        request_id: id,
        body: vec![],
    };
    transport.send_frame(&encode_v2(&goodbye)?)?;
    let response = decode_v2(&transport.receive_frame()?)?;
    if response.kind != 1
        || response.opcode != 2
        || response.request_id != id
        || !response.body.is_empty()
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid GOODBYE response",
        ));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn verify_v2<T: SessionTransport>(transport: &mut T) -> io::Result<()> {
        negotiate_v2(transport)?;
        goodbye_v2(transport, 2)
    }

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
    fn v2_check_validates_responses_and_rejects_v1_echo() {
        use crate::protocol::{Hello, V2Message, encode_v2};
        use std::collections::VecDeque;
        struct Peer {
            replies: VecDeque<Vec<u8>>,
        }
        impl SessionTransport for Peer {
            fn send_frame(&mut self, _: &[u8]) -> io::Result<()> {
                Ok(())
            }
            fn receive_frame(&mut self) -> io::Result<Vec<u8>> {
                self.replies
                    .pop_front()
                    .ok_or_else(|| io::Error::other("no response"))
            }
        }
        let response = |opcode, request_id, body| {
            encode_v2(&V2Message {
                minor: 0,
                kind: 1,
                opcode,
                request_id,
                body,
            })
            .unwrap()
        };
        let hello = Hello {
            min_minor: 0,
            max_minor: 0,
            max_frame: 4096,
            max_outstanding: 1,
            capabilities: 0,
        };
        let mut peer = Peer {
            replies: VecDeque::from([
                response(1, 1, hello.encode_body().unwrap()),
                response(2, 2, vec![]),
            ]),
        };
        verify_v2(&mut peer).unwrap();
        let mut four_slot_hello = hello.clone();
        four_slot_hello.max_outstanding = 4;
        let mut peer = Peer {
            replies: VecDeque::from([
                response(1, 1, four_slot_hello.encode_body().unwrap()),
                response(2, 2, vec![]),
            ]),
        };
        verify_v2(&mut peer).unwrap();
        four_slot_hello.max_outstanding = 5;
        let mut peer = Peer {
            replies: VecDeque::from([response(1, 1, four_slot_hello.encode_body().unwrap())]),
        };
        assert_eq!(
            verify_v2(&mut peer).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
        let echoed_request = encode_v2(&V2Message {
            minor: 0,
            kind: 0,
            opcode: 1,
            request_id: 1,
            body: hello.encode_body().unwrap(),
        })
        .unwrap();
        let mut v1_peer = Peer {
            replies: VecDeque::from([echoed_request]),
        };
        assert_eq!(
            verify_v2(&mut v1_peer).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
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
