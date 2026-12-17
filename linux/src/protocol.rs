//! Pure PlugFS v1 wire codec. This module has no USB dependency.

use std::io;

pub const MAX_FRAME: usize = 4096;
const PUT_MAGIC: &[u8; 4] = b"PUT1";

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
