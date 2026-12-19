//! Optional host endpoint for the debug APK's existing adb reverse bridge.
use crate::{protocol, session::SessionTransport, transport::BatchTransport};
use std::io::{self, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::time::Duration;

pub struct DebugBridge {
    stream: TcpStream,
    limit: usize,
}

impl DebugBridge {
    pub fn accept() -> io::Result<Self> {
        let listener = TcpListener::bind(("127.0.0.1", 45831))?;
        eprintln!("Waiting for the debug APK on loopback port 45831. Only use on a trusted host.");
        let (stream, _) = listener.accept()?;
        stream.set_nodelay(true)?;
        stream.set_read_timeout(Some(Duration::from_secs(10)))?;
        stream.set_write_timeout(Some(Duration::from_secs(10)))?;
        Ok(Self {
            stream,
            limit: protocol::MAX_FRAME,
        })
    }
}

impl SessionTransport for DebugBridge {
    fn set_frame_limit(&mut self, limit: usize) {
        self.limit = limit;
    }

    fn send_frame(&mut self, payload: &[u8]) -> io::Result<()> {
        if !(1..=self.limit).contains(&payload.len()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Invalid outgoing frame length",
            ));
        }
        self.stream
            .write_all(&(payload.len() as u32).to_be_bytes())?;
        self.stream.write_all(payload)
    }

    fn receive_frame(&mut self) -> io::Result<Vec<u8>> {
        let mut header = [0; 4];
        self.stream.read_exact(&mut header)?;
        let size = u32::from_be_bytes(header) as usize;
        if !(1..=self.limit).contains(&size) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Invalid response frame length",
            ));
        }
        let mut payload = vec![0; size];
        self.stream.read_exact(&mut payload)?;
        Ok(payload)
    }
}

impl BatchTransport for DebugBridge {
    fn exchange_batch(
        &mut self,
        requests: &[Vec<u8>],
        mut on_reply: impl FnMut(Vec<u8>) -> io::Result<()> + Send,
    ) -> io::Result<()> {
        // Android has independent reader and writer threads and a bounded response
        // queue large enough for the entire negotiated window.
        for request in requests {
            self.send_frame(request)?;
        }
        for _ in requests {
            on_reply(self.receive_frame()?)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pair() -> (DebugBridge, TcpStream) {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let peer = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (stream, _) = listener.accept().unwrap();
        (
            DebugBridge {
                stream,
                limit: protocol::MAX_FRAME,
            },
            peer,
        )
    }

    #[test]
    fn rejects_invalid_lengths_before_reading_the_body() {
        for size in [0u32, protocol::MAX_FRAME as u32 + 1, u32::MAX] {
            let (mut bridge, mut peer) = pair();
            peer.write_all(&size.to_be_bytes()).unwrap();
            drop(peer);
            assert_eq!(
                bridge.receive_frame().unwrap_err().kind(),
                io::ErrorKind::InvalidData
            );
        }
    }

    #[test]
    fn truncated_response_fails_the_batch_after_complete_replies() {
        let (mut bridge, mut peer) = pair();
        peer.write_all(&[0, 0, 0, 1, 7, 0, 0, 0, 2, 8]).unwrap();
        peer.shutdown(std::net::Shutdown::Write).unwrap();
        let mut replies = Vec::new();
        let err = bridge
            .exchange_batch(&[vec![1], vec![2]], |reply| {
                replies.push(reply);
                Ok(())
            })
            .unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::UnexpectedEof);
        assert_eq!(replies, [vec![7]]);
    }
}
