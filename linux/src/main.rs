use clap::{CommandFactory, Parser, Subcommand};
use rusb::{Device, DeviceHandle, GlobalContext};
use std::{
    error::Error,
    fs::File,
    io::Read,
    path::{Path, PathBuf},
    thread,
    time::Duration,
};
use tracing::info;

const AOA_VENDOR: u16 = 0x18d1;
const ACCESSORY_PIDS: [u16; 2] = [0x2d00, 0x2d01];
const MANUFACTURER: &str = "PlugFS";
const MODEL: &str = "PlugFS Host";
const MAX_FRAME: usize = 4096;
const PUT_MAGIC: &[u8; 4] = b"PUT1";

#[derive(Parser)]
#[command(name = "plugfs", version, about = "PlugFS USB accessory foundation")]
struct Cli {
    #[command(subcommand)]
    command: Option<Command>,
}
#[derive(Subcommand)]
enum Command {
    Devices,
    Probe,
    Echo,
    Put {
        file: PathBuf,
    },
    /// Measure echo latency and optionally USB upload throughput
    Bench {
        #[arg(long, default_value_t = 100)]
        iterations: usize,
        #[arg(long, default_value_t = 4 * 1024 * 1024)]
        upload_bytes: u64,
    },
}

fn main() -> Result<(), Box<dyn Error>> {
    tracing_subscriber::fmt()
        .with_env_filter("info")
        .with_target(false)
        .init();
    match Cli::parse().command {
        None => println!("{}", Cli::command().render_help()),
        Some(Command::Devices) => list_devices()?,
        Some(Command::Probe) => {
            let (device, handle) = negotiate()?;
            println!(
                "AOA ready: {:04x}:{:04x}",
                device.device_descriptor()?.vendor_id(),
                device.device_descriptor()?.product_id()
            );
            drop(handle);
        }
        Some(Command::Echo) => echo()?,
        Some(Command::Put { file }) => put_file(&file)?,
        Some(Command::Bench {
            iterations,
            upload_bytes,
        }) => bench(iterations, upload_bytes)?,
    }
    Ok(())
}

fn list_devices() -> Result<(), Box<dyn Error>> {
    let devices = rusb::devices()?;
    for device in devices.iter() {
        let d = device.device_descriptor()?;
        println!(
            "{:04x}:{:04x} bus {:03} address {:03}",
            d.vendor_id(),
            d.product_id(),
            device.bus_number(),
            device.address()
        );
    }
    Ok(())
}

fn negotiate() -> Result<(Device<GlobalContext>, DeviceHandle<GlobalContext>), Box<dyn Error>> {
    let devices = rusb::devices()?;
    if let Some(device) = devices.iter().find(|device| {
        device.device_descriptor().is_ok_and(|desc| {
            desc.vendor_id() == AOA_VENDOR && ACCESSORY_PIDS.contains(&desc.product_id())
        })
    }) {
        let handle = device.open().map_err(|e| {
            format!("AOA device permission denied ({e}); check the udev rule and reconnect")
        })?;
        return Ok((device, handle));
    }

    let mut selected = None;
    let mut permission_denied = false;
    for device in devices.iter() {
        let Ok(desc) = device.device_descriptor() else {
            continue;
        };
        let handle = match device.open() {
            Ok(handle) => handle,
            Err(rusb::Error::Access) => {
                permission_denied = true;
                continue;
            }
            Err(_) => continue,
        };
        let mut version_bytes = [0u8; 2];
        let Ok(length) = handle.read_control(
            0xC0,
            51,
            0,
            0,
            &mut version_bytes,
            Duration::from_millis(500),
        ) else {
            continue;
        };
        if !(desc.vendor_id() == AOA_VENDOR && ACCESSORY_PIDS.contains(&desc.product_id()))
            && length == version_bytes.len()
            && u16::from_le_bytes(version_bytes) >= 1
        {
            selected = Some((device, handle));
            break;
        }
    }
    let (_, handle) = selected.ok_or({
        if permission_denied {
            "USB permission denied; install the matching udev rule or run the probe with USB access"
        } else {
            "No Android Open Accessory capable device found; connect an Android phone and retry"
        }
    })?;
    for (index, value) in [
        MANUFACTURER,
        MODEL,
        "PlugFS USB filesystem link",
        "1",
        "https://plugfs.dev",
        "plugfs-1",
    ]
    .iter()
    .enumerate()
    {
        handle.write_control(
            0x40,
            52,
            0,
            index as u16,
            value.as_bytes(),
            Duration::from_secs(2),
        )?;
    }
    handle.write_control(0x40, 53, 0, 0, &[], Duration::from_secs(2))?;
    info!("AOA negotiation sent; waiting for USB re-enumeration");
    drop(handle);
    thread::sleep(Duration::from_secs(2));
    let accessory = (0..20)
        .find_map(|_| {
            let found = rusb::devices().ok()?.iter().find(|d| {
                d.device_descriptor().is_ok_and(|desc| {
                    desc.vendor_id() == AOA_VENDOR && ACCESSORY_PIDS.contains(&desc.product_id())
                })
            });
            if found.is_none() {
                thread::sleep(Duration::from_millis(250));
            }
            found
        })
        .ok_or("AOA device did not re-enumerate; reconnect the device and retry")?;
    let handle = accessory.open().map_err(|e| {
        format!(
            "AOA re-enumerated but permission denied ({e}); install the udev rule and reconnect"
        )
    })?;
    Ok((accessory, handle))
}

fn claim_bulk(handle: &DeviceHandle<GlobalContext>) -> Result<(u8, u8, u8), Box<dyn Error>> {
    let config = handle.device().active_config_descriptor()?;
    for interface in config.interfaces() {
        for descriptor in interface.descriptors() {
            let mut input = None;
            let mut output = None;
            for endpoint in descriptor.endpoint_descriptors() {
                if endpoint.transfer_type() == rusb::TransferType::Bulk {
                    if endpoint.direction() == rusb::Direction::In {
                        input = Some(endpoint.address());
                    } else {
                        output = Some(endpoint.address());
                    }
                }
            }
            if let (Some(input), Some(output)) = (input, output) {
                handle.claim_interface(descriptor.interface_number())?;
                info!(
                    interface = descriptor.interface_number(),
                    input_endpoint = format_args!("0x{input:02x}"),
                    output_endpoint = format_args!("0x{output:02x}"),
                    "Claimed AOA bulk interface"
                );
                return Ok((descriptor.interface_number(), input, output));
            }
        }
    }
    Err("AOA accessory has no bulk endpoint pair".into())
}

fn echo() -> Result<(), Box<dyn Error>> {
    let (_, handle) = negotiate()?;
    let (interface, input, output) = claim_bulk(&handle)
        .map_err(|error| format!("opening AOA bulk interface failed: {error}"))?;
    send_frame(&handle, output, b"PING")?;
    let response = read_frame(&handle, input)?;
    if response != b"PING" {
        return Err(format!("Echo payload did not match PING: {response:02x?}").into());
    }
    println!("Echo successful: {}", String::from_utf8_lossy(&response));
    handle.release_interface(interface)?;
    Ok(())
}

fn put_file(path: &Path) -> Result<(), Box<dyn Error>> {
    let name = path
        .file_name()
        .and_then(|value| value.to_str())
        .ok_or("File needs a valid UTF-8 filename")?;
    let name_bytes = name.as_bytes();
    if name_bytes.is_empty()
        || name_bytes.len() > u8::MAX as usize
        || name_bytes
            .iter()
            .any(|byte| *byte == b'/' || *byte == b'\\' || *byte < 0x20)
    {
        return Err("Filename must be a plain name of at most 255 UTF-8 bytes".into());
    }
    let mut file = File::open(path)?;
    let size = file.metadata()?.len();
    let (_, handle) = negotiate()?;
    let (interface, input, output) = claim_bulk(&handle)?;
    let metadata = put_header(name_bytes, size);
    send_frame(&handle, output, &metadata)?;
    let ready = read_frame(&handle, input)?;
    if ready != b"READY" {
        return Err(response_error(&ready));
    }

    let mut remaining = size;
    while remaining > 0 {
        let chunk_size = remaining.min(MAX_FRAME as u64) as usize;
        let mut chunk = vec![0u8; chunk_size];
        file.read_exact(&mut chunk)?;
        send_frame(&handle, output, &chunk)?;
        remaining -= chunk_size as u64;
    }
    send_frame(&handle, output, b"DONE")?;
    let result = read_frame(&handle, input)?;
    let expected = format!("OK\t{size}");
    if result != expected.as_bytes() {
        return Err(response_error(&result));
    }
    handle.release_interface(interface)?;
    println!(
        "Copied {} ({} bytes) to Downloads/PlugFS/{}",
        path.display(),
        size,
        name
    );
    Ok(())
}

fn bench(iterations: usize, upload_bytes: u64) -> Result<(), Box<dyn Error>> {
    if iterations == 0 {
        return Err("Iterations must be greater than zero".into());
    }
    let (_, handle) = negotiate()?;
    let (interface, input, output) = claim_bulk(&handle)?;
    let mut samples = Vec::with_capacity(iterations);
    for _ in 0..iterations {
        let started = std::time::Instant::now();
        send_frame(&handle, output, b"PING")?;
        if read_frame(&handle, input)? != b"PING" {
            return Err("Echo payload did not match PING".into());
        }
        samples.push(started.elapsed().as_secs_f64() * 1000.0);
    }
    samples.sort_by(f64::total_cmp);
    let percentile = |p: f64| samples[((samples.len() - 1) as f64 * p).round() as usize];
    println!(
        "PING round-trip ({iterations} iterations): median {:.3} ms, p95 {:.3} ms, min {:.3} ms, max {:.3} ms",
        percentile(0.5),
        percentile(0.95),
        samples[0],
        samples[samples.len() - 1]
    );

    if upload_bytes > 0 {
        const NAME: &[u8] = b"plugfs-benchmark.bin";
        send_frame(&handle, output, &put_header(NAME, upload_bytes))?;
        let ready = read_frame(&handle, input)?;
        if ready != b"READY" {
            return Err(response_error(&ready));
        }
        let chunk = [0xA5; MAX_FRAME];
        let started = std::time::Instant::now();
        let mut remaining = upload_bytes;
        while remaining > 0 {
            let count = remaining.min(MAX_FRAME as u64) as usize;
            send_frame(&handle, output, &chunk[..count])?;
            remaining -= count as u64;
        }
        send_frame(&handle, output, b"DONE")?;
        let elapsed = started.elapsed();
        let result = read_frame(&handle, input)?;
        if result != format!("OK\t{upload_bytes}").as_bytes() {
            return Err(response_error(&result));
        }
        println!(
            "PUT1 payload: {upload_bytes} bytes in {:.3} s ({:.2} MiB/s); file Downloads/PlugFS/plugfs-benchmark.bin",
            elapsed.as_secs_f64(),
            upload_bytes as f64 / elapsed.as_secs_f64() / 1_048_576.0
        );
    }
    handle.release_interface(interface)?;
    Ok(())
}

fn put_header(name: &[u8], size: u64) -> Vec<u8> {
    let mut frame = Vec::with_capacity(14 + name.len());
    frame.extend_from_slice(PUT_MAGIC);
    frame.extend_from_slice(&size.to_be_bytes());
    frame.extend_from_slice(&(name.len() as u16).to_be_bytes());
    frame.extend_from_slice(name);
    frame
}

fn send_frame(
    handle: &DeviceHandle<GlobalContext>,
    endpoint: u8,
    payload: &[u8],
) -> Result<(), Box<dyn Error>> {
    if payload.is_empty() || payload.len() > MAX_FRAME {
        return Err("Frame payload must contain 1..=4096 bytes".into());
    }
    let mut frame = Vec::with_capacity(4 + payload.len());
    frame.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    frame.extend_from_slice(payload);
    write_bulk_all(handle, endpoint, &frame)?;
    Ok(())
}

fn read_frame(
    handle: &DeviceHandle<GlobalContext>,
    endpoint: u8,
) -> Result<Vec<u8>, Box<dyn Error>> {
    let mut buffer = vec![0u8; MAX_FRAME + 4];
    let mut received = handle.read_bulk(endpoint, &mut buffer, Duration::from_secs(10))?;
    while received < 4 {
        let count = handle.read_bulk(endpoint, &mut buffer[received..], Duration::from_secs(10))?;
        if count == 0 {
            return Err("USB response ended before the frame header was complete".into());
        }
        received += count;
    }
    let size = u32::from_be_bytes(buffer[..4].try_into()?) as usize;
    if size == 0 || size > MAX_FRAME {
        return Err("Invalid response frame length".into());
    }
    let frame_size = 4 + size;
    while received < frame_size {
        let count = handle.read_bulk(
            endpoint,
            &mut buffer[received..frame_size],
            Duration::from_secs(10),
        )?;
        if count == 0 {
            return Err("USB response ended before the frame was complete".into());
        }
        received += count;
    }
    Ok(buffer[4..frame_size].to_vec())
}

fn response_error(response: &[u8]) -> Box<dyn Error> {
    let text = String::from_utf8_lossy(response);
    format!("Phone rejected the transfer: {text}").into()
}

fn write_bulk_all(
    handle: &DeviceHandle<GlobalContext>,
    endpoint: u8,
    mut bytes: &[u8],
) -> Result<(), Box<dyn Error>> {
    while !bytes.is_empty() {
        let written = handle.write_bulk(endpoint, bytes, Duration::from_secs(5))?;
        if written == 0 {
            return Err("USB bulk write made no progress".into());
        }
        bytes = &bytes[written..];
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn accessory_identity_matches_protocol() {
        assert_eq!(MANUFACTURER, "PlugFS");
        assert_eq!(MODEL, "PlugFS Host");
        assert_eq!(AOA_VENDOR, 0x18d1);
        assert_eq!(ACCESSORY_PIDS, [0x2d00, 0x2d01]);
    }
    #[test]
    fn frame_limit_matches_android() {
        assert_eq!(MAX_FRAME, 4096);
    }

    #[test]
    fn put_metadata_matches_protocol() {
        let metadata = put_header(b"a.txt", 0x0102);
        assert_eq!(&metadata[..4], b"PUT1");
        assert_eq!(&metadata[4..12], &0x0102u64.to_be_bytes());
        assert_eq!(&metadata[12..14], &5u16.to_be_bytes());
        assert_eq!(&metadata[14..], b"a.txt");
    }
}
