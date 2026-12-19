use crate::transport::BatchTransport;
use rusb::{DeviceHandle, GlobalContext};
use std::{
    io,
    time::{Duration, Instant},
};

const BLOCK: usize = 16 * 1024;
const MIB: usize = 1024 * 1024;
const MAGIC: &[u8; 4] = b"PFB1";
const TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Clone)]
pub struct Profile {
    upload: u32,
    download: u32,
    chunk: usize,
    depth: usize,
}

impl std::str::FromStr for Profile {
    type Err = io::Error;

    fn from_str(text: &str) -> io::Result<Self> {
        let values = text
            .split(':')
            .map(str::parse::<u32>)
            .collect::<Result<Vec<_>, _>>()
            .map_err(|_| invalid("Expected UPLOAD_MIB:DOWNLOAD_MIB:CHUNK_BYTES:QUEUE_DEPTH"))?;
        let [upload, download, chunk, depth] = values.as_slice() else {
            return Err(invalid(
                "Expected UPLOAD_MIB:DOWNLOAD_MIB:CHUNK_BYTES:QUEUE_DEPTH",
            ));
        };
        if *upload > 1024
            || *download > 1024
            || !(1..=262_144).contains(chunk)
            || (*chunk > BLOCK as u32
                && (*download != 0 || *upload == 0 || *chunk % BLOCK as u32 != 0))
            || !matches!(depth, 0 | 1 | 2 | 4 | 8 | 16)
            || (*depth != 0
                && !((*upload == 0 && *download != 0)
                    || (*upload != 0 && *download == 0 && *chunk == BLOCK as u32)))
        {
            return Err(invalid(
                "Invalid profile (async requires download-only or upload-only with 16 KiB chunks; use 0 for blocking)",
            ));
        }
        Ok(Self {
            upload: *upload,
            download: *download,
            chunk: *chunk as usize,
            depth: *depth as usize,
        })
    }
}

pub struct Benchmark<'a> {
    pub handle: &'a DeviceHandle<GlobalContext>,
    pub input: u8,
    pub output: u8,
    pub packet: usize,
}

impl Benchmark<'_> {
    pub fn run(&self, profile: Profile, repeats: u32) -> io::Result<()> {
        let Profile {
            upload,
            download,
            chunk,
            depth,
        } = profile;
        for rep in 1..=repeats {
            let mut command = *b"PFB1............";
            for (field, value) in
                command[4..]
                    .chunks_exact_mut(4)
                    .zip([upload, download, chunk.min(BLOCK) as u32])
            {
                field.copy_from_slice(&value.to_be_bytes());
            }
            let ping_start = Instant::now();
            self.write(&command)?;
            let mut receive = [0; BLOCK];
            let count = self.read_nonempty(&mut receive)?;
            if &receive[..count] != MAGIC {
                return Err(invalid("Missing raw benchmark acknowledgment"));
            }
            let handshake_us = ping_start.elapsed().as_micros();
            let cpu_before = host_usage()?;
            let start = Instant::now();
            let (send, received) = if depth != 0 && upload != 0 {
                let data = pattern(false);
                crate::raw_queue::upload(
                    self.handle,
                    self.output,
                    BLOCK,
                    depth,
                    upload as usize * MIB / BLOCK,
                    |index, buffer| {
                        buffer.copy_from_slice(&data);
                        stamp(buffer, index);
                    },
                )?;
                (Ok(()), Ok(Duration::ZERO))
            } else if depth != 0 {
                let mut verify = Verify::new(download as usize * MIB);
                let mut progress = Instant::now();
                crate::raw_queue::download(self.handle, self.input, BLOCK, depth, |bytes| {
                    if !bytes.is_empty() {
                        progress = Instant::now();
                    } else if progress.elapsed() >= TIMEOUT {
                        return Err(io::Error::from(io::ErrorKind::TimedOut));
                    }
                    verify.consume(bytes)
                })?;
                (Ok(()), Ok(start.elapsed()))
            } else {
                std::thread::scope(|scope| {
                    let reader = (download != 0).then(|| {
                        scope.spawn(|| {
                            self.download(download as usize * MIB, &mut receive)?;
                            Ok::<_, io::Error>(start.elapsed())
                        })
                    });
                    let send = self.upload(upload as usize * MIB, chunk);
                    let received = reader.map_or(Ok(Duration::ZERO), |task| {
                        task.join()
                            .map_err(|_| io::Error::other("Raw receiver panicked"))?
                    });
                    (send, received)
                })
            };
            send?;
            let download_elapsed = received?;
            self.write(&[1])?;
            let count = self.read_nonempty(&mut receive)?;
            if count != 20 || &receive[..4] != MAGIC {
                return Err(invalid("Invalid raw benchmark result"));
            }
            let reader_cpu = u64::from_be_bytes(receive[4..12].try_into().unwrap());
            let writer_cpu = u64::from_be_bytes(receive[12..20].try_into().unwrap());
            let elapsed = start.elapsed().as_secs_f64();
            let cpu_after = host_usage()?;
            println!(
                "{}",
                serde_json::json!({
                    "rep": rep, "chunk": chunk, "in_queue_depth": if download != 0 { depth } else { 0 }, "out_queue_depth": if upload != 0 { depth } else { 0 }, "upload_mib": upload, "download_mib": download,
                    "handshake_us": handshake_us, "completion_s": elapsed,
                    "upload_mibs": f64::from(upload) / elapsed,
                    "download_mibs": if download == 0 { 0.0 } else { f64::from(download) / download_elapsed.as_secs_f64() },
                    "host_cpu_s": cpu_after.0 - cpu_before.0, "host_peak_rss_kib": cpu_after.1,
                "android_reader_cpu_s": reader_cpu as f64 / 1e9,
                    "android_writer_cpu_s": writer_cpu as f64 / 1e9,
                })
            );
        }
        Ok(())
    }

    pub fn finish(&self) -> io::Result<()> {
        self.write(b"PFB1\0\0\0\0\0\0\0\0\0\0\0\0")?;
        let mut reply = [0; BLOCK];
        let count = self.read_nonempty(&mut reply)?;
        if &reply[..count] == MAGIC {
            Ok(())
        } else {
            Err(invalid("Invalid raw benchmark shutdown acknowledgment"))
        }
    }

    fn upload(&self, length: usize, chunk: usize) -> io::Result<()> {
        let mut expected = pattern(false);
        if chunk > BLOCK {
            let mut buffer = expected.repeat(chunk / BLOCK);
            let mut sequence = 0;
            while sequence < length / BLOCK {
                let count = buffer.len().min(length - sequence * BLOCK);
                for block in buffer[..count].chunks_exact_mut(BLOCK) {
                    stamp(block, sequence);
                    sequence += 1;
                }
                self.write(&buffer[..count])?;
            }
            return Ok(());
        }
        for sequence in 0..length / BLOCK {
            stamp(&mut expected, sequence);
            for bytes in expected.chunks(chunk) {
                // A short OUT packet completes a gadget read below its full buffer size.
                let split = bytes.len()
                    - usize::from(bytes.len() < BLOCK && bytes.len() % self.packet == 0);
                self.write(&bytes[..split])?;
                self.write(&bytes[split..])?;
            }
        }
        Ok(())
    }

    fn download(&self, length: usize, receive: &mut [u8]) -> io::Result<()> {
        let mut verify = Verify::new(length);
        loop {
            let count = self.read_nonempty(receive)?;
            if verify.consume(&receive[..count])? {
                return Ok(());
            }
        }
    }

    fn write(&self, bytes: &[u8]) -> io::Result<()> {
        if !bytes.is_empty()
            && self
                .handle
                .write_bulk(self.output, bytes, TIMEOUT)
                .map_err(io::Error::other)?
                != bytes.len()
        {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                "Short raw USB write",
            ));
        }
        Ok(())
    }

    fn read_nonempty(&self, bytes: &mut [u8]) -> io::Result<usize> {
        let start = Instant::now();
        loop {
            let count = self
                .handle
                .read_bulk(
                    self.input,
                    bytes,
                    crate::transport::remaining(start + TIMEOUT)?,
                )
                .map_err(io::Error::other)?;
            if count != 0 {
                return Ok(count);
            }
        }
    }
}

struct Verify {
    expected: [u8; BLOCK],
    offset: usize,
    length: usize,
}

impl Verify {
    fn new(length: usize) -> Self {
        Self {
            expected: pattern(true),
            offset: 0,
            length,
        }
    }

    fn consume(&mut self, mut bytes: &[u8]) -> io::Result<bool> {
        if bytes.len() > self.length - self.offset {
            return Err(invalid("Oversized raw stream"));
        }
        while !bytes.is_empty() {
            let in_block = self.offset % BLOCK;
            if in_block == 0 {
                stamp(&mut self.expected, self.offset / BLOCK);
            }
            let step = bytes.len().min(BLOCK - in_block);
            if bytes[..step] != self.expected[in_block..in_block + step] {
                return Err(invalid(format!(
                    "Raw download data mismatch at offset {}",
                    self.offset
                )));
            }
            self.offset += step;
            bytes = &bytes[step..];
        }
        Ok(self.offset == self.length)
    }
}

fn pattern(download: bool) -> [u8; BLOCK] {
    std::array::from_fn(|i| (i * 13 + (i >> 8) * 31 + usize::from(download) * 73) as u8)
}

fn stamp(bytes: &mut [u8], sequence: usize) {
    bytes[..4].copy_from_slice(&(sequence as u32).to_le_bytes());
}

fn invalid(message: impl Into<Box<dyn std::error::Error + Send + Sync>>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn host_usage() -> io::Result<(f64, libc::c_long)> {
    let mut usage = std::mem::MaybeUninit::<libc::rusage>::uninit();
    if unsafe { libc::getrusage(libc::RUSAGE_SELF, usage.as_mut_ptr()) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let usage = unsafe { usage.assume_init() };
    let seconds = |value: libc::timeval| value.tv_sec as f64 + value.tv_usec as f64 / 1e6;
    Ok((
        seconds(usage.ru_utime) + seconds(usage.ru_stime),
        usage.ru_maxrss,
    ))
}

pub fn framed(
    transport: &mut crate::transport::BulkTransport<'_>,
    mib: u32,
    repeats: u32,
    frame: u32,
    window: u32,
) -> io::Result<()> {
    use crate::protocol::{V2_HEADER_LEN, V2Message, decode_v2, encode_v2};
    let limits = crate::session::negotiate_v2_with(transport, 0, frame, window)?;
    let capacity = limits.max_frame as usize - V2_HEADER_LEN;
    let length = mib as usize * MIB;
    let mut next = 2u64;
    let expected = pattern(false).repeat(capacity.div_ceil(BLOCK));
    for rep in 1..=repeats {
        let start = Instant::now();
        let usage = host_usage()?;
        let mut sent = 0;
        while sent < length {
            let first = next;
            let mut requests = Vec::new();
            for _ in 0..limits.max_outstanding {
                if sent == length {
                    break;
                }
                let count = (length - sent).min(capacity);
                let mut body = expected[..count].to_vec();
                for (target, stamp) in body.iter_mut().zip(next.to_le_bytes()) {
                    *target = stamp;
                }
                requests.push(encode_v2(&V2Message {
                    minor: 0,
                    kind: 0,
                    opcode: 0x60,
                    request_id: next,
                    body,
                })?);
                next += 1;
                sent += count;
            }
            let mut received = [false; 4];
            transport.exchange_batch(&requests, |payload| {
                let message = decode_v2(&payload)?;
                let index = message
                    .request_id
                    .checked_sub(first)
                    .filter(|&value| value < requests.len() as u64)
                    .ok_or_else(|| invalid("Unexpected framed benchmark response ID"))?
                    as usize;
                if message.minor != 0
                    || message.kind != 1
                    || message.opcode != 0x60
                    || received[index]
                    || message.body != requests[index][V2_HEADER_LEN..]
                {
                    return Err(invalid("Invalid framed benchmark response"));
                }
                received[index] = true;
                Ok(())
            })?;
        }
        let seconds = start.elapsed().as_secs_f64();
        let after = host_usage()?;
        println!(
            "{}",
            serde_json::json!({
                "rep": rep, "mib_per_direction": mib, "mibs_per_direction": f64::from(mib) / seconds,
                "seconds": seconds, "frame": limits.max_frame, "window": limits.max_outstanding,
                "host_cpu_s": after.0 - usage.0, "host_peak_rss_kib": after.1,
            })
        );
    }
    crate::session::goodbye_v2(transport, next)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checks_order_and_integrity_across_usb_boundaries() {
        let mut first = pattern(true);
        let mut second = first;
        stamp(&mut first, 0);
        stamp(&mut second, 1);
        let mut data = [first, second].concat();
        let mut verifier = Verify::new(data.len());
        assert!(!verifier.consume(&data[..BLOCK - 1]).unwrap());
        assert!(verifier.consume(&data[BLOCK - 1..]).unwrap());
        assert!(verifier.consume(&[0]).is_err());
        data[BLOCK] ^= 1;
        assert!(Verify::new(data.len()).consume(&data).is_err());
    }

    #[test]
    fn restricts_usb_queue_and_aggregation_to_supported_directions() {
        for profile in [
            "64:64:4095:0",
            "0:64:16384:16",
            "64:0:16384:4",
            "1024:0:262144:0",
        ] {
            assert!(profile.parse::<Profile>().is_ok());
        }
        for profile in [
            "64:64:4095:4",
            "0:64:65536:0",
            "64:0:30000:0",
            "1025:0:16:0",
            "0:64:16384:32",
            "64:0:4095:4",
        ] {
            assert!(profile.parse::<Profile>().is_err(), "{profile}");
        }
    }
}
