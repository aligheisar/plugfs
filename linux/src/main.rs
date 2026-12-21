use clap::{CommandFactory, Parser, Subcommand};
mod automount;
mod bridge;
mod filesystem;
mod installation;
mod mount;
mod pairing;
mod protocol;
mod raw_bench;
mod raw_queue;
mod session;
mod transport;

use rusb::{Device, DeviceHandle, GlobalContext};
use std::{
    error::Error,
    fs::File,
    path::{Path, PathBuf},
    thread,
    time::Duration,
};
use tracing::info;

const AOA_VENDOR: u16 = 0x18d1;
const ACCESSORY_PIDS: [u16; 2] = [0x2d00, 0x2d01];
const MANUFACTURER: &str = "PlugFS";
const MODEL: &str = "PlugFS Host";

use session::{finish_upload, send_upload, start_upload, verify_echo};
use transport::{BatchTransport, BulkTransport};

#[derive(Parser)]
#[command(name = "plugfs", version, about = "PlugFS USB accessory foundation")]
struct Cli {
    #[command(subcommand)]
    command: Option<Command>,
}
#[derive(Subcommand)]
enum Command {
    Devices,
    /// Install PlugFS for Android or Linux
    Install {
        #[command(subcommand)]
        target: installation::Install,
    },
    /// Remove PlugFS from Android or Linux
    Uninstall {
        #[command(subcommand)]
        target: installation::Uninstall,
    },
    /// Mount one USB attachment and exit when its session ends
    Automount {
        /// USB topology and device address from the udev event (BUS-PORTS:ADDRESS)
        attachment: String,
    },
    /// Mount authorized Android storage in the foreground
    Mount {
        path: PathBuf,
        /// Developer only: accept one loopback connection via adb reverse on port 45831
        #[arg(long, conflicts_with = "device")]
        debug_bridge: bool,
        /// Maximum v2 payload to offer, in bytes
        #[arg(long, default_value_t = protocol::MAX_V2_FRAME as u32, value_parser = clap::value_parser!(u32).range(554..=protocol::MAX_V2_FRAME as i64))]
        max_frame: u32,
        /// Experimentally pipeline the ordered chunks of a large FUSE read
        #[arg(long)]
        pipeline_reads: bool,
        /// Request writable access for this mount
        #[arg(long)]
        write: bool,
        #[arg(long)]
        device: Option<String>,
    },
    /// Unmount a PlugFS mount
    Unmount {
        path: PathBuf,
    },
    /// Negotiate a v2 control session on a newly attached Android device
    V2Check {
        #[arg(long)]
        device: String,
    },
    Probe {
        #[arg(long)]
        device: Option<String>,
    },
    Echo {
        #[arg(long)]
        device: Option<String>,
    },
    Put {
        file: PathBuf,
        #[arg(long)]
        device: Option<String>,
    },
    /// Measure authorized v2 storage without mounting FUSE
    StorageBench {
        #[arg(long)]
        device: String,
        #[arg(long, default_value_t = 64, value_parser = clap::value_parser!(u32).range(1..=1024))]
        mib: u32,
        #[arg(long, default_value_t = 5, value_parser = clap::value_parser!(u32).range(1..=1000))]
        repeats: u32,
    },
    /// Measure v2 framed echo throughput without Android storage
    FramedBench {
        #[arg(long)]
        device: String,
        #[arg(long, default_value_t = 64, value_parser = clap::value_parser!(u32).range(1..=1024))]
        mib: u32,
        #[arg(long, default_value_t = 5, value_parser = clap::value_parser!(u32).range(1..=1000))]
        repeats: u32,
        #[arg(long, default_value_t = protocol::MAX_V2_FRAME as u32, value_parser = clap::value_parser!(u32).range(64..=protocol::MAX_V2_FRAME as i64))]
        max_frame: u32,
        #[arg(long, default_value_t = 4, value_parser = clap::value_parser!(u32).range(1..=4))]
        window: u32,
    },
    /// Measure memory-to-memory AOA with a debug Android build
    RawBench {
        #[arg(long)]
        device: String,
        /// Repeatable UPLOAD_MIB:DOWNLOAD_MIB:CHUNK_BYTES:QUEUE_DEPTH
        #[arg(long = "profile", required = true)]
        profiles: Vec<raw_bench::Profile>,
        #[arg(long, default_value_t = 5, value_parser = clap::value_parser!(u32).range(1..=1000))]
        repeats: u32,
    },
    /// Measure echo latency and optionally USB upload throughput
    Bench {
        #[arg(long, default_value_t = 100)]
        iterations: usize,
        #[arg(long, default_value_t = 4 * 1024 * 1024)]
        upload_bytes: u64,
        #[arg(long)]
        device: Option<String>,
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
        Some(Command::Install { target }) => target.run()?,
        Some(Command::Uninstall { target }) => target.run()?,
        Some(Command::Automount { attachment }) => automount::run(&attachment)?,
        Some(Command::Mount {
            path,
            debug_bridge,
            device,
            write,
            max_frame,
            pipeline_reads,
        }) => mount_storage(
            &path,
            debug_bridge,
            device.as_deref(),
            write,
            max_frame,
            pipeline_reads,
        )?,
        Some(Command::Unmount { path }) => {
            let status = std::process::Command::new("fusermount3")
                .arg("-u")
                .arg("--")
                .arg(path)
                .status()?;
            if !status.success() {
                return Err(format!("fusermount3 exited with {status}").into());
            }
        }
        Some(Command::V2Check { device }) => v2_check(&device)?,
        Some(Command::Probe { device }) => {
            let (device, handle) = negotiate(device.as_deref())?;
            println!(
                "AOA ready: {:04x}:{:04x}",
                device.device_descriptor()?.vendor_id(),
                device.device_descriptor()?.product_id()
            );
            drop(handle);
        }
        Some(Command::Echo { device }) => echo(device.as_deref())?,
        Some(Command::Put { file, device }) => put_file(&file, device.as_deref())?,
        Some(Command::StorageBench {
            device,
            mib,
            repeats,
        }) => {
            with_storage(
                Some(&device),
                true,
                protocol::MAX_V2_FRAME as u32,
                |client| mount::bench_storage(client, mib, repeats),
            )?;
        }
        Some(Command::FramedBench {
            device,
            mib,
            repeats,
            max_frame,
            window,
        }) => {
            let (device, handle) = negotiate_version(Some(&device), "bench-v2")?;
            let (_, input, output, packet) = claim_bulk(&handle)?;
            info!(speed = ?device.speed(), packet, "Negotiated framed benchmark USB link");
            let mut transport = BulkTransport::new(&handle, input, output, packet);
            raw_bench::framed(&mut transport, mib, repeats, max_frame, window)?;
        }
        Some(Command::RawBench {
            device,
            profiles,
            repeats,
        }) => {
            let (device, handle) = negotiate_version(Some(&device), "bench")?;
            let (_, input, output, packet) = claim_bulk(&handle)?;
            info!(speed = ?device.speed(), packet, "Negotiated raw benchmark USB link");
            let benchmark = raw_bench::Benchmark {
                handle: &handle,
                input,
                output,
                packet,
            };
            for profile in profiles {
                benchmark.run(profile, repeats)?;
            }
            benchmark.finish()?;
        }
        Some(Command::Bench {
            iterations,
            upload_bytes,
            device,
        }) => bench(iterations, upload_bytes, device.as_deref())?,
    }
    Ok(())
}

fn list_devices() -> Result<(), Box<dyn Error>> {
    let devices = rusb::devices()?;
    for device in devices.iter() {
        let d = device.device_descriptor()?;
        let topology = Topology::of(&device);
        let selector = topology.as_ref().map(Topology::selector);
        let name = selector
            .as_deref()
            .and_then(usb_device_name)
            .unwrap_or_else(|| {
                if d.vendor_id() == AOA_VENDOR && ACCESSORY_PIDS.contains(&d.product_id()) {
                    "Android accessory (name unavailable)".to_string()
                } else {
                    "Name unavailable".to_string()
                }
            });
        println!(
            "{} | topology {} | {:04x}:{:04x} bus {:03} address {:03}",
            name,
            selector.as_deref().unwrap_or("unknown"),
            d.vendor_id(),
            d.product_id(),
            device.bus_number(),
            device.address()
        );
    }
    Ok(())
}

fn usb_device_name(selector: &str) -> Option<String> {
    let base = Path::new("/sys/bus/usb/devices").join(selector);
    let read = |key| std::fs::read_to_string(base.join(key)).ok();
    device_name(read("manufacturer").as_deref(), read("product").as_deref())
}

fn device_name(manufacturer: Option<&str>, product: Option<&str>) -> Option<String> {
    let clean = |value: &str| value.split_whitespace().collect::<Vec<_>>().join(" ");
    let manufacturer = manufacturer.map(clean).filter(|s| !s.is_empty());
    let product = product.map(clean).filter(|s| !s.is_empty());
    match (manufacturer, product) {
        (Some(maker), Some(product))
            if product.to_lowercase().starts_with(&maker.to_lowercase()) =>
        {
            Some(product)
        }
        (Some(maker), Some(product)) => Some(format!("{maker} {product}")),
        (Some(name), None) | (None, Some(name)) => Some(name),
        (None, None) => None,
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct Topology {
    bus: u8,
    ports: Vec<u8>,
}

impl Topology {
    fn of(device: &Device<GlobalContext>) -> Option<Self> {
        Some(Self {
            bus: device.bus_number(),
            ports: device.port_numbers().ok()?,
        })
    }
    fn selector(&self) -> String {
        format!(
            "{}-{}",
            self.bus,
            self.ports
                .iter()
                .map(u8::to_string)
                .collect::<Vec<_>>()
                .join(".")
        )
    }
}

fn negotiate(
    selector: Option<&str>,
) -> Result<(Device<GlobalContext>, DeviceHandle<GlobalContext>), Box<dyn Error>> {
    negotiate_version(selector, "1")
}

fn negotiate_version(
    selector: Option<&str>,
    version: &str,
) -> Result<(Device<GlobalContext>, DeviceHandle<GlobalContext>), Box<dyn Error>> {
    negotiate_selected(selector, version, None)
}

fn negotiate_selected(
    selector: Option<&str>,
    version: &str,
    expected_address: Option<u8>,
) -> Result<(Device<GlobalContext>, DeviceHandle<GlobalContext>), Box<dyn Error>> {
    let devices = rusb::devices()?;
    let candidates = || {
        devices
            .iter()
            .filter(|device| expected_address.is_none_or(|address| device.address() == address))
    };
    let accessories = candidates()
        .filter(|device| {
            device.device_descriptor().is_ok_and(|desc| {
                desc.vendor_id() == AOA_VENDOR && ACCESSORY_PIDS.contains(&desc.product_id())
            })
        })
        .collect::<Vec<_>>();
    if let Some(device) = select_device(accessories, selector)? {
        if version != "1" {
            return Err("Reconnect the device outside accessory mode before selecting a different accessory protocol".into());
        }
        let handle = device.open().map_err(|e| {
            format!("Opening AOA device failed ({e}); check USB permissions and reconnect")
        })?;
        return Ok((device, handle));
    }

    let selector = selector.ok_or("No AOA accessory found; select your Android device explicitly with --device BUS-PORTS (see `plugfs devices`)")?;
    let selected = candidates()
        .find(|d| d.topology().as_deref() == Some(selector))
        .ok_or_else(|| format!("No USB device at topology {selector}"))?;
    let handle = selected
        .open()
        .map_err(|e| format!("Opening selected USB device failed ({e}); check USB permissions"))?;
    let mut version_bytes = [0u8; 2];
    let length = handle
        .read_control(
            0xC0,
            51,
            0,
            0,
            &mut version_bytes,
            Duration::from_millis(500),
        )
        .map_err(|e| format!("Selected device did not respond to AOA protocol request: {e}"))?;
    if length != 2 || u16::from_le_bytes(version_bytes) < 1 {
        return Err("Selected device does not support Android Open Accessory".into());
    }
    let selected_topology =
        Topology::of(&selected).ok_or("Selected USB device has no stable port topology")?;
    for (index, value) in [
        MANUFACTURER,
        MODEL,
        "PlugFS USB filesystem link",
        version,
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
    let topology = selected_topology;
    thread::sleep(Duration::from_secs(2));
    let accessory = (0..20)
        .find_map(|_| {
            let found = rusb::devices().ok()?.iter().find(|d| {
                d.device_descriptor().is_ok_and(|desc| {
                    desc.vendor_id() == AOA_VENDOR && ACCESSORY_PIDS.contains(&desc.product_id())
                }) && Topology::of(d).as_ref() == Some(&topology)
            });
            if found.is_none() {
                thread::sleep(Duration::from_millis(250));
            }
            found
        })
        .ok_or("AOA device did not re-enumerate; reconnect the device and retry")?;
    let mut opened = accessory.open();
    for _ in 0..10 {
        if !matches!(opened, Err(rusb::Error::Access)) {
            break;
        }
        thread::sleep(Duration::from_millis(100));
        opened = accessory.open();
    }
    let handle = opened.map_err(|e| {
        format!(
            "AOA re-enumerated but permission denied ({e}); install the udev rule and reconnect"
        )
    })?;
    Ok((accessory, handle))
}

fn select_device<T>(devices: Vec<T>, selector: Option<&str>) -> Result<Option<T>, Box<dyn Error>>
where
    T: HasTopology,
{
    let found = devices
        .into_iter()
        .filter(|d| selector.is_none_or(|s| d.topology().as_deref() == Some(s)))
        .collect::<Vec<_>>();
    match found.len() {
        0 => Ok(None),
        1 => Ok(found.into_iter().next()),
        _ => Err(
            "Multiple AOA devices found; choose one with --device BUS-PORTS (see `plugfs devices`)"
                .into(),
        ),
    }
}

trait HasTopology {
    fn topology(&self) -> Option<String>;
}
impl HasTopology for Device<GlobalContext> {
    fn topology(&self) -> Option<String> {
        Topology::of(self).map(|t| t.selector())
    }
}
impl HasTopology for (Device<GlobalContext>, DeviceHandle<GlobalContext>) {
    fn topology(&self) -> Option<String> {
        self.0.topology()
    }
}

fn claim_bulk(handle: &DeviceHandle<GlobalContext>) -> Result<(u8, u8, u8, usize), Box<dyn Error>> {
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
                        output =
                            Some((endpoint.address(), usize::from(endpoint.max_packet_size())));
                    }
                }
            }
            if let (Some(input), Some((output, packet_size @ 1..))) = (input, output) {
                handle.claim_interface(descriptor.interface_number())?;
                info!(
                    interface = descriptor.interface_number(),
                    input_endpoint = format_args!("0x{input:02x}"),
                    output_endpoint = format_args!("0x{output:02x}"),
                    "Claimed AOA bulk interface"
                );
                return Ok((descriptor.interface_number(), input, output, packet_size));
            }
        }
    }
    Err("AOA accessory has no bulk endpoint pair".into())
}

fn mount_storage(
    path: &Path,
    debug_bridge: bool,
    selector: Option<&str>,
    write: bool,
    max_frame: u32,
    pipeline_reads: bool,
) -> Result<(), Box<dyn Error>> {
    let path = path.canonicalize()?;
    if !path.is_dir() {
        return Err("mount point must be a directory".into());
    }
    if debug_bridge {
        let bridge = bridge::DebugBridge::accept()?;
        return Ok(filesystem::with_client(
            bridge,
            write,
            max_frame,
            |client| mount::mount(client, &path, pipeline_reads),
        )?);
    }
    with_storage(selector, write, max_frame, |client| {
        mount::mount(client, &path, pipeline_reads)
    })
}

fn with_storage(
    selector: Option<&str>,
    write: bool,
    max_frame: u32,
    run: impl FnOnce(filesystem::Client) -> std::io::Result<()>,
) -> Result<(), Box<dyn Error>> {
    let (device, handle) = negotiate_version(selector, "2")?;
    let (interface, input, output, packet_size) = claim_bulk(&handle)?;
    info!(speed = ?device.speed(), "Negotiated USB link");
    let result = filesystem::with_client(
        BulkTransport::new(&handle, input, output, packet_size),
        write,
        max_frame,
        run,
    );
    let release = handle.release_interface(interface);
    result?;
    release?;
    Ok(())
}

fn v2_check(selector: &str) -> Result<(), Box<dyn Error>> {
    let (device, handle) = negotiate_version(Some(selector), "2")?;
    let (interface, input, output, packet_size) = claim_bulk(&handle)?;
    info!(speed = ?device.speed(), "Negotiated USB link");
    let result = check_v2_session(&mut BulkTransport::new(&handle, input, output, packet_size));
    let release = handle.release_interface(interface);
    result?;
    release?;
    println!("V2 HELLO, pipelined requests, CANCEL and GOODBYE successful");
    Ok(())
}

fn check_v2_session(transport: &mut BulkTransport<'_>) -> std::io::Result<()> {
    use protocol::{V2Message, decode_v2, encode_v2};
    use std::{collections::BTreeSet, io};

    let limits = session::negotiate_v2(transport)?;
    info!(
        frame = limits.max_frame,
        outstanding = limits.max_outstanding,
        "Negotiated v2 limits"
    );
    let end = 2 + u64::from(limits.max_outstanding);
    let mut pending = (2..end).collect::<BTreeSet<_>>();
    // Put the metadata probe first and give bulk probes the remaining slots.
    let requests = pending
        .iter()
        .map(|&id| {
            encode_v2(&V2Message {
                minor: 0,
                kind: 0,
                opcode: if id == 2 { 0x11 } else { 0x21 },
                request_id: id,
                body: vec![
                    0;
                    if id == 2 {
                        limits.max_frame as usize - protocol::V2_HEADER_LEN
                    } else {
                        0
                    }
                ],
            })
        })
        .collect::<io::Result<Vec<_>>>()?;

    transport.exchange_batch(&requests, |payload| {
        let response = decode_v2(&payload)?;
        if payload.len() > limits.max_frame as usize
            || response.kind != 1
            || response.opcode != 3
            || !pending.remove(&response.request_id)
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid pipelined response",
            ));
        }
        let error = protocol::ProtocolError::decode_body(&response.body)?;
        if error.code != 7 {
            return Err(io::Error::other(format!(
                "unexpected request error: {}",
                error.code
            )));
        }
        Ok(())
    })?;
    // A completed target must report "already complete or unknown".
    transport.send_frame(&encode_v2(&V2Message {
        minor: 0,
        kind: 0,
        opcode: 4,
        request_id: end,
        body: 2u64.to_be_bytes().to_vec(),
    })?)?;
    let payload = transport.receive_frame()?;
    let reply = decode_v2(&payload)?;
    if payload.len() > limits.max_frame as usize
        || reply.kind != 1
        || reply.opcode != 4
        || reply.request_id != end
        || reply.body != [1]
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid CANCEL response",
        ));
    }
    session::goodbye_v2(transport, end + 1)
}

fn echo(selector: Option<&str>) -> Result<(), Box<dyn Error>> {
    let (_, handle) = negotiate(selector)?;
    let (interface, input, output, packet_size) = claim_bulk(&handle)
        .map_err(|error| format!("opening AOA bulk interface failed: {error}"))?;
    let response = exchange_echo(&handle, input, output, packet_size)?;
    println!("Echo successful: {}", String::from_utf8_lossy(&response));
    handle.release_interface(interface)?;
    Ok(())
}

fn put_file(path: &Path, selector: Option<&str>) -> Result<(), Box<dyn Error>> {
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
    let (_, handle) = negotiate(selector)?;
    let (interface, input, output, packet_size) = claim_bulk(&handle)?;
    let mut transport = BulkTransport::new(&handle, input, output, packet_size);
    start_upload(&mut transport, name_bytes, size)?;
    send_upload(&mut transport, &mut file, size)?;
    finish_upload(&mut transport, size)?;
    handle.release_interface(interface)?;
    println!(
        "Copied {} ({} bytes) to Downloads/PlugFS/{}",
        path.display(),
        size,
        name
    );
    Ok(())
}

fn bench(
    iterations: usize,
    upload_bytes: u64,
    selector: Option<&str>,
) -> Result<(), Box<dyn Error>> {
    if iterations == 0 {
        return Err("Iterations must be greater than zero".into());
    }
    let (_, handle) = negotiate(selector)?;
    let (interface, input, output, packet_size) = claim_bulk(&handle)?;
    let mut transport = BulkTransport::new(&handle, input, output, packet_size);
    let mut samples = Vec::with_capacity(iterations);
    for _ in 0..iterations {
        let started = std::time::Instant::now();
        verify_echo(&mut transport)?;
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
        start_upload(&mut transport, NAME, upload_bytes)?;
        let started = std::time::Instant::now();
        send_upload(&mut transport, &mut std::io::repeat(0xA5), upload_bytes)?;
        let elapsed = started.elapsed();
        finish_upload(&mut transport, upload_bytes)?;
        println!(
            "PUT1 payload: {upload_bytes} bytes in {:.3} s ({:.2} MiB/s); file Downloads/PlugFS/plugfs-benchmark.bin",
            elapsed.as_secs_f64(),
            upload_bytes as f64 / elapsed.as_secs_f64() / 1_048_576.0
        );
    }
    handle.release_interface(interface)?;
    Ok(())
}

fn exchange_echo(
    handle: &DeviceHandle<GlobalContext>,
    input: u8,
    output: u8,
    packet_size: usize,
) -> Result<Vec<u8>, Box<dyn Error>> {
    let mut transport = BulkTransport::new(handle, input, output, packet_size);
    Ok(verify_echo(&mut transport)?)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{MAX_FRAME, put_header};
    #[test]
    fn device_names_handle_missing_and_duplicate_values() {
        assert_eq!(
            device_name(Some("motorola\n"), Some("moto g84 5G\n")).as_deref(),
            Some("motorola moto g84 5G")
        );
        assert_eq!(
            device_name(Some("Motorola"), Some("Motorola phone")).as_deref(),
            Some("Motorola phone")
        );
        assert_eq!(device_name(None, Some(" phone ")).as_deref(), Some("phone"));
        assert_eq!(device_name(None, Some(" ")), None);
    }

    #[test]
    fn accessory_identity_matches_protocol() {
        assert_eq!(MANUFACTURER, "PlugFS");
        assert_eq!(MODEL, "PlugFS Host");
        assert_eq!(AOA_VENDOR, 0x18d1);
        assert_eq!(ACCESSORY_PIDS, [0x2d00, 0x2d01]);
    }

    #[test]
    fn topology_selection_requires_an_explicit_choice_when_ambiguous() {
        #[derive(Clone)]
        struct Fake(&'static str);
        impl HasTopology for Fake {
            fn topology(&self) -> Option<String> {
                Some(self.0.into())
            }
        }
        assert!(select_device(vec![Fake("1-2"), Fake("1-3")], None).is_err());
        assert_eq!(
            select_device(vec![Fake("1-2"), Fake("1-3")], Some("1-3"))
                .unwrap()
                .unwrap()
                .0,
            "1-3"
        );
        assert!(
            select_device(vec![Fake("1-2")], Some("1-9"))
                .unwrap()
                .is_none()
        );
    }

    #[test]
    fn topology_identity_uses_bus_and_full_port_chain() {
        let topology = Topology {
            bus: 2,
            ports: vec![3, 4, 1],
        };
        assert_eq!(topology.selector(), "2-3.4.1");
        assert_eq!(
            topology,
            Topology {
                bus: 2,
                ports: vec![3, 4, 1]
            }
        );
        assert_ne!(
            topology,
            Topology {
                bus: 2,
                ports: vec![3, 4, 2]
            }
        );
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
