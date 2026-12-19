//! Pure PlugFS wire codecs. This module has no USB dependency.

use std::io;

pub const MAX_FRAME: usize = 4096;
pub const MAX_V2_FRAME: usize = 128 * 1024 + 40;
pub const V2_HEADER_LEN: usize = 20;
pub const V2_MAJOR: u8 = 2;
pub const V2_MINOR: u8 = 0;
const PUT_MAGIC: &[u8; 4] = b"PUT1";
const V2_MAGIC: &[u8; 4] = b"PFS2";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct V2Message {
    pub minor: u8,
    pub kind: u8,
    pub opcode: u8,
    pub request_id: u64,
    pub body: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Hello {
    pub min_minor: u8,
    pub max_minor: u8,
    pub max_frame: u32,
    pub max_outstanding: u32,
    pub capabilities: u32,
}

#[allow(dead_code)] // Control bodies will be used by the multiplexed session.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProtocolError {
    pub code: u32,
    pub detail: u32,
    pub message: String,
}

fn invalid_v2(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

pub fn encode_v2(message: &V2Message) -> io::Result<Vec<u8>> {
    if message.minor != V2_MINOR
        || message.kind > 2
        || (message.request_id == 0) != (message.kind == 2)
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Invalid v2 header fields",
        ));
    }
    let total = V2_HEADER_LEN
        .checked_add(message.body.len())
        .ok_or_else(|| invalid_v2("v2 length overflow"))?;
    if total > MAX_V2_FRAME {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "v2 message exceeds frame limit",
        ));
    }
    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(V2_MAGIC);
    out.extend_from_slice(&[V2_MAJOR, message.minor, message.kind, message.opcode]);
    out.extend_from_slice(&message.request_id.to_be_bytes());
    out.extend_from_slice(&(message.body.len() as u32).to_be_bytes());
    out.extend_from_slice(&message.body);
    Ok(out)
}

pub fn decode_v2(bytes: &[u8]) -> io::Result<V2Message> {
    if bytes.len() < V2_HEADER_LEN {
        return Err(invalid_v2("truncated v2 header"));
    }
    if &bytes[..4] != V2_MAGIC {
        return Err(invalid_v2("invalid v2 magic"));
    }
    if bytes[4] != V2_MAJOR {
        return Err(invalid_v2("unsupported v2 major version"));
    }
    if bytes[5] != V2_MINOR {
        return Err(invalid_v2("unsupported v2 minor version"));
    }
    if bytes[6] > 2 {
        return Err(invalid_v2("unknown v2 message kind"));
    }
    let request_id = u64::from_be_bytes(bytes[8..16].try_into().unwrap());
    if (request_id == 0) != (bytes[6] == 2) {
        return Err(invalid_v2("zero request id is reserved for events"));
    }
    let body_len = u32::from_be_bytes(bytes[16..20].try_into().unwrap()) as usize;
    if body_len > MAX_V2_FRAME - V2_HEADER_LEN || bytes.len() != V2_HEADER_LEN + body_len {
        return Err(invalid_v2("inconsistent v2 message length"));
    }
    Ok(V2Message {
        minor: bytes[5],
        kind: bytes[6],
        opcode: bytes[7],
        request_id,
        body: bytes[20..].to_vec(),
    })
}

impl Hello {
    pub fn encode_body(&self) -> io::Result<Vec<u8>> {
        if self.min_minor > self.max_minor || self.max_frame == 0 || self.max_outstanding == 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid HELLO limits or minor range",
            ));
        }
        let mut b = vec![self.min_minor, self.max_minor, 0, 0];
        b.extend_from_slice(&self.max_frame.to_be_bytes());
        b.extend_from_slice(&self.max_outstanding.to_be_bytes());
        b.extend_from_slice(&self.capabilities.to_be_bytes());
        Ok(b)
    }
    pub fn decode_body(b: &[u8]) -> io::Result<Self> {
        if b.len() != 16 || b[2] != 0 || b[3] != 0 {
            return Err(invalid_v2("invalid HELLO body"));
        }
        let h = Self {
            min_minor: b[0],
            max_minor: b[1],
            max_frame: u32::from_be_bytes(b[4..8].try_into().unwrap()),
            max_outstanding: u32::from_be_bytes(b[8..12].try_into().unwrap()),
            capabilities: u32::from_be_bytes(b[12..16].try_into().unwrap()),
        };
        if h.min_minor > h.max_minor || h.max_frame == 0 || h.max_outstanding == 0 {
            return Err(invalid_v2("invalid HELLO limits or minor range"));
        }
        Ok(h)
    }
}

#[allow(dead_code)]
impl ProtocolError {
    pub fn encode_body(&self) -> io::Result<Vec<u8>> {
        if self.message.len() > 256 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "error text exceeds 256 UTF-8 bytes",
            ));
        }
        let mut b = Vec::with_capacity(12 + self.message.len());
        b.extend_from_slice(&self.code.to_be_bytes());
        b.extend_from_slice(&self.detail.to_be_bytes());
        b.extend_from_slice(&(self.message.len() as u32).to_be_bytes());
        b.extend_from_slice(self.message.as_bytes());
        Ok(b)
    }
    pub fn decode_body(b: &[u8]) -> io::Result<Self> {
        if b.len() < 12 {
            return Err(invalid_v2("truncated ERROR body"));
        }
        let len = u32::from_be_bytes(b[8..12].try_into().unwrap()) as usize;
        if len > 256 || b.len() != 12 + len {
            return Err(invalid_v2("invalid ERROR message length"));
        }
        let message = std::str::from_utf8(&b[12..])
            .map_err(|_| invalid_v2("ERROR message is not UTF-8"))?
            .to_owned();
        Ok(Self {
            code: u32::from_be_bytes(b[..4].try_into().unwrap()),
            detail: u32::from_be_bytes(b[4..8].try_into().unwrap()),
            message,
        })
    }
}

#[allow(dead_code)]
pub fn encode_cancel(target: u64) -> Vec<u8> {
    target.to_be_bytes().to_vec()
}
#[allow(dead_code)]
pub fn decode_cancel(body: &[u8]) -> io::Result<u64> {
    if body.len() != 8 {
        return Err(invalid_v2("CANCEL body must be eight bytes"));
    }
    let id = u64::from_be_bytes(body.try_into().unwrap());
    if id == 0 {
        return Err(invalid_v2("CANCEL target id must be nonzero"));
    }
    Ok(id)
}
#[allow(dead_code)]
pub fn decode_cancel_result(body: &[u8]) -> io::Result<u8> {
    if body.len() != 1 || body[0] > 2 {
        return Err(invalid_v2("invalid CANCEL result"));
    }
    Ok(body[0])
}

#[cfg(test)]
pub fn encode_frame(payload: &[u8]) -> io::Result<Vec<u8>> {
    if payload.is_empty() || payload.len() > MAX_FRAME {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Frame payload must contain 1..=4096 bytes",
        ));
    }
    let mut frame = Vec::with_capacity(4 + payload.len());
    frame.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    frame.extend_from_slice(payload);
    Ok(frame)
}

pub fn put_header(name: &[u8], size: u64) -> Vec<u8> {
    let mut frame = Vec::with_capacity(14 + name.len());
    frame.extend_from_slice(PUT_MAGIC);
    frame.extend_from_slice(&size.to_be_bytes());
    frame.extend_from_slice(&(name.len() as u16).to_be_bytes());
    frame.extend_from_slice(name);
    frame
}

#[cfg(test)]
pub fn decode_frame(frame: &[u8]) -> io::Result<Vec<u8>> {
    if frame.len() < 4 {
        return Err(io::Error::new(
            io::ErrorKind::UnexpectedEof,
            "USB response ended before the frame header was complete",
        ));
    }
    let size = u32::from_be_bytes(frame[..4].try_into().expect("four-byte header")) as usize;
    if size == 0 || size > MAX_FRAME {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Invalid response frame length",
        ));
    }
    if frame.len() < 4 + size {
        return Err(io::Error::new(
            io::ErrorKind::UnexpectedEof,
            "USB response ended before the frame was complete",
        ));
    }
    Ok(frame[4..4 + size].to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn vectors() -> Vec<(String, bool, Vec<u8>)> {
        include_str!("../../protocol/v2-vectors.txt")
            .lines()
            .filter(|l| !l.starts_with('#') && !l.is_empty())
            .map(|l| {
                let mut p = l.split('|');
                let name = p.next().unwrap().to_string();
                let valid = p.next().unwrap() == "valid";
                let hex = p.next().unwrap();
                let bytes = (0..hex.len())
                    .step_by(2)
                    .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
                    .collect();
                (name, valid, bytes)
            })
            .collect()
    }

    #[test]
    fn shared_v2_envelope_vectors() {
        for (name, valid, bytes) in vectors() {
            let decoded = decode_v2(&bytes);
            assert_eq!(decoded.is_ok(), valid, "vector {name}");
            if valid {
                let msg = decoded.unwrap();
                match name.as_str() {
                    "hello-request" => {
                        assert_eq!(msg.opcode, 1);
                        let h = Hello::decode_body(&msg.body).unwrap();
                        assert_eq!(
                            (
                                h.min_minor,
                                h.max_minor,
                                h.max_frame,
                                h.max_outstanding,
                                h.capabilities
                            ),
                            (0, 0, 4096, 4, 0)
                        );
                    }
                    "error-response" => {
                        assert_eq!(msg.opcode, 3);
                        assert_eq!(ProtocolError::decode_body(&msg.body).unwrap().code, 12);
                    }
                    "cancel-request" => {
                        assert_eq!(msg.opcode, 4);
                        assert_eq!(decode_cancel(&msg.body).unwrap(), 2);
                    }
                    _ => panic!("unrecognized valid vector {name}"),
                }
                assert_eq!(encode_v2(&msg).unwrap(), bytes, "round trip {name}");
            }
        }
    }

    #[test]
    fn defined_control_body_validation() {
        let h = Hello {
            min_minor: 0,
            max_minor: 0,
            max_frame: 64,
            max_outstanding: 1,
            capabilities: 0,
        };
        assert_eq!(Hello::decode_body(&h.encode_body().unwrap()).unwrap(), h);
        assert!(Hello::decode_body(&[0; 15]).is_err());
        assert!(decode_cancel(&[0; 8]).is_err());
        assert!(decode_cancel_result(&[3]).is_err());
        let e = ProtocolError {
            code: 12,
            detail: 0,
            message: "bad ☃".into(),
        };
        assert_eq!(
            ProtocolError::decode_body(&e.encode_body().unwrap()).unwrap(),
            e
        );
        let mut malformed = e.encode_body().unwrap();
        *malformed.last_mut().unwrap() = 0xff;
        assert!(ProtocolError::decode_body(&malformed).is_err());
    }
    #[test]
    fn frame_round_trip_and_rejects_invalid_lengths() {
        let frame = encode_frame(b"PING").unwrap();
        assert_eq!(&frame[..4], &[0, 0, 0, 4]);
        assert_eq!(decode_frame(&frame).unwrap(), b"PING");
        assert_eq!(
            encode_frame(b"").unwrap_err().kind(),
            io::ErrorKind::InvalidInput
        );
        assert_eq!(
            encode_frame(&vec![0; MAX_FRAME + 1]).unwrap_err().kind(),
            io::ErrorKind::InvalidInput
        );
        assert_eq!(
            decode_frame(&[0, 0, 0, 0]).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
        assert_eq!(
            decode_frame(&[0, 0, 0, 17]).unwrap_err().kind(),
            io::ErrorKind::UnexpectedEof
        );
    }

    #[test]
    fn put_metadata_matches_v1() {
        let metadata = put_header(b"a.txt", 0x0102);
        assert_eq!(&metadata[..14], b"PUT1\0\0\0\0\0\0\x01\x02\0\x05");
        assert_eq!(&metadata[14..], b"a.txt");
    }
}
