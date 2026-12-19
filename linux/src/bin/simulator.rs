//! USB/IP AOA 1.0 simulator for exercising PlugFS against vhci_hcd.

use std::{
    error::Error,
    io::{Read, Write},
    net::{TcpListener, TcpStream},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
        mpsc,
    },
    thread,
    time::Duration,
};

use vusb::{
    control::{Address, Client},
    descriptor::{self, DeviceDescriptor},
    model::{BULK, Descriptors, DeviceModel, Reply, Setup, Speed, VENDOR, Violations},
    session::Builder,
};

const AOA_VENDOR: u16 = 0x18d1;
const AOA_PID: u16 = 0x2d00;
const TCP_PORT: u16 = 45831;
const MAX_FRAME: usize = 128 * 1024 + 40;
const MAX_QUEUED: usize = MAX_FRAME + 4;
static STOP_REQUESTED: AtomicBool = AtomicBool::new(false);

extern "C" fn request_stop(_: libc::c_int) {
    STOP_REQUESTED.store(true, Ordering::Relaxed);
}

fn control_socket_path() -> std::path::PathBuf {
    if let Some(path) = std::env::var_os("PLUGFS_SIM_SOCKET") {
        return PathBuf::from(path);
    }
    let uid = std::env::var("SUDO_UID")
        .ok()
        .and_then(|value| value.parse::<u32>().ok())
        .unwrap_or_else(|| unsafe { libc::geteuid() });
    std::env::temp_dir().join(format!("plugfs-sim-{uid}.sock"))
}

fn pid_path(socket: &Path) -> PathBuf {
    socket.with_extension("pid")
}

fn command(socket: &Path, cmd: &str) -> Result<serde_json::Value, Box<dyn Error>> {
    let mut client = Client::connect(&Address::Unix(socket.to_path_buf()))?;
    Ok(client.call(cmd, &serde_json::json!({}))?)
}

fn simulator_status(socket: &Path) -> Result<serde_json::Value, Box<dyn Error>> {
    let mut result = command(socket, "status")?;
    if let Some(object) = result.as_object_mut() {
        object.insert(
            "pid".into(),
            serde_json::json!(
                std::fs::read_to_string(pid_path(socket))
                    .ok()
                    .and_then(|s| s.trim().parse::<u32>().ok())
            ),
        );
        object.insert("socket".into(), serde_json::json!(socket));
    }
    Ok(result)
}

fn run_child(action: &str) -> Result<(), Box<dyn Error>> {
    let socket = control_socket_path();
    let pid = std::fs::read_to_string(pid_path(&socket))?
        .trim()
        .parse::<u32>()?;
    if !Path::new(&format!("/proc/{pid}")).exists() {
        return Err(format!(
            "simulator pid {pid} is not running; remove stale {} if needed",
            pid_path(&socket).display()
        )
        .into());
    }
    let cmd = match action {
        "connect" => "replug",
        "disconnect" => "unplug",
        "reconnect" => "reset",
        "status" => "status",
        "stop" => "quit",
        _ => return Err("unknown simulator action".into()),
    };
    let result = if action == "status" {
        simulator_status(&socket)?
    } else {
        command(&socket, cmd)?
    };
    println!("{}", serde_json::to_string_pretty(&result)?);
    Ok(())
}

fn start_detached() -> Result<(), Box<dyn Error>> {
    let socket = control_socket_path();
    if socket.exists() {
        if Client::connect(&Address::Unix(socket.clone())).is_ok() {
            return Err(format!("simulator already running at {}", socket.display()).into());
        }
        return Err(format!(
            "stale socket exists at {}; refusing unsafe cleanup",
            socket.display()
        )
        .into());
    }
    let exe = std::env::current_exe()?;
    let log_path = socket.with_extension("log");
    let mut child = std::process::Command::new(exe)
        .env("PLUGFS_SIM_SOCKET", &socket)
        .env("PLUGFS_SIM_LOG", &log_path)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .spawn()?;
    let pid = child.id();
    for _ in 0..100 {
        if let Some(status) = child.try_wait()? {
            return Err(format!(
                "simulator exited during startup: {status}; see {}",
                log_path.display()
            )
            .into());
        }
        if Client::connect(&Address::Unix(socket.clone())).is_ok() {
            println!("simulator started pid={pid} socket={}", socket.display());
            return Ok(());
        }
        thread::sleep(Duration::from_millis(100));
    }
    // Let the session detach its own VHCI port before considering a hard kill.
    unsafe { libc::kill(pid as libc::pid_t, libc::SIGTERM) };
    for _ in 0..50 {
        if child.try_wait()?.is_some() {
            return Err(format!("simulator pid {pid} did not create its control socket").into());
        }
        thread::sleep(Duration::from_millis(100));
    }
    let _ = child.kill();
    let _ = child.wait();
    Err(format!("simulator pid {pid} did not create its control socket").into())
}

#[derive(Default)]
struct BridgeState {
    client: Option<TcpStream>,
    rx: Vec<u8>,
    tx: Vec<u8>,
    frame: Vec<u8>,
    frame_offset: usize,
    disconnected: bool,
}

fn start_bridge(state: Arc<Mutex<BridgeState>>) -> std::io::Result<()> {
    let listener = TcpListener::bind(("127.0.0.1", TCP_PORT))?;
    listener.set_nonblocking(true)?;
    tracing::info!(address = %format!("127.0.0.1:{TCP_PORT}"), "debug TCP bridge listening");
    thread::spawn(move || {
        loop {
            match listener.accept() {
                Ok((stream, _)) => {
                    let _ = stream.set_nonblocking(true);
                    match state.lock() {
                        Ok(mut bridge) if bridge.client.is_none() => {
                            bridge.rx.clear();
                            bridge.tx.clear();
                            bridge.frame.clear();
                            bridge.frame_offset = 0;
                            bridge.disconnected = false;
                            bridge.client = Some(stream);
                            tracing::info!("debug TCP client connected");
                        }
                        _ => {
                            let _ = stream.shutdown(std::net::Shutdown::Both);
                        }
                    }
                }
                Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(10))
                }
                Err(error) => {
                    tracing::warn!(%error, "debug TCP listener stopped");
                    break;
                }
            }
        }
    });
    Ok(())
}

fn bridge_poll(state: &mut BridgeState) {
    let Some(stream) = state.client.as_mut() else {
        return;
    };
    let mut chunk = [0u8; 2048];
    loop {
        let room = MAX_QUEUED.saturating_sub(state.rx.len());
        if room == 0 {
            break;
        }
        let capacity = room.min(chunk.len());
        match stream.read(&mut chunk[..capacity]) {
            Ok(0) => {
                state.client = None;
                state.rx.clear();
                state.tx.clear();
                state.frame.clear();
                state.frame_offset = 0;
                state.disconnected = true;
                return;
            }
            Ok(n) => {
                state.rx.extend_from_slice(&chunk[..n]);
                if n < chunk.len() {
                    break;
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => break,
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => {
                state.client = None;
                state.rx.clear();
                state.tx.clear();
                state.frame.clear();
                state.frame_offset = 0;
                state.disconnected = true;
                return;
            }
        }
    }
    if !state.tx.is_empty() {
        match stream.write(&state.tx) {
            Ok(n) => {
                state.tx.drain(..n);
            }
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {}
            Err(_) => {
                state.client = None;
                state.rx.clear();
                state.tx.clear();
                state.frame.clear();
                state.frame_offset = 0;
                state.disconnected = true;
            }
        }
    }
    if state.rx.len() >= 4 {
        let length = u32::from_be_bytes(state.rx[..4].try_into().unwrap()) as usize;
        if length == 0 || length > MAX_FRAME {
            state.client = None;
            state.rx.clear();
            state.tx.clear();
            state.frame.clear();
            state.frame_offset = 0;
            state.disconnected = true;
        }
    }
}

fn validate_frame_prefix(bytes: &[u8]) -> Option<usize> {
    let header: [u8; 4] = bytes.get(..4)?.try_into().ok()?;
    let length = u32::from_be_bytes(header) as usize;
    (1..=MAX_FRAME).contains(&length).then_some(length + 4)
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Mode {
    Android,
    Accessory,
}

struct PlugFs {
    mode: Mode,
    descriptors: Descriptors,
    strings: [String; 6],
    reenumerate: bool,
    input: Vec<u8>,
    output: Vec<u8>,
    bridge: Arc<Mutex<BridgeState>>,
}

impl PlugFs {
    fn new(bridge: Arc<Mutex<BridgeState>>) -> Self {
        Self {
            mode: Mode::Android,
            descriptors: descriptors(0x04e8, 0x6860),
            strings: Default::default(),
            reenumerate: false,
            input: Vec::new(),
            output: Vec::new(),
            bridge,
        }
    }
}

fn descriptors(vendor: u16, product: u16) -> Descriptors {
    let mut body = Vec::new();
    body.extend_from_slice(&descriptor::interface(0, 0, 2, [0xff, 0, 0], 0));
    body.extend_from_slice(&descriptor::endpoint(0x81, BULK, 512, 0));
    body.extend_from_slice(&descriptor::endpoint(0x02, BULK, 512, 0));
    let device = DeviceDescriptor {
        usb: 0x0200,
        class: [0, 0, 0],
        max_packet0: 64,
        vendor,
        product,
        device: 0x0100,
        strings: [1, 2, 3],
        configurations: 1,
    };
    let config = descriptor::configuration(1, 0, 0x80, 100, &body);
    let mut strings = vec![
        "PlugFS AOA simulator".into(),
        "Android phone".into(),
        "plugfs-sim".into(),
    ];
    if vendor == AOA_VENDOR {
        strings.extend(["PlugFS".into(), "PlugFS Host".into(), "plugfs-sim".into()]);
    }
    Descriptors {
        speed: Speed::High,
        device: device.bytes(),
        configs: vec![config],
        strings,
    }
}

impl DeviceModel for PlugFs {
    fn name(&self) -> &'static str {
        "plugfs-aoa"
    }
    fn descriptors(&self) -> &Descriptors {
        &self.descriptors
    }

    fn control(&mut self, setup: Setup, data: &[u8], _violations: &mut Violations) -> Reply {
        if setup.kind() != VENDOR || setup.recipient() != 0 {
            return Reply::Stall;
        }
        match (setup.request, setup.is_in()) {
            (51, true) if self.mode == Mode::Android => Reply::Data(1u16.to_le_bytes().to_vec()),
            (52, false) if self.mode == Mode::Android && setup.index < 6 => {
                let bytes = data.split(|byte| *byte == 0).next().unwrap_or_default();
                self.strings[setup.index as usize] = String::from_utf8_lossy(bytes).into_owned();
                Reply::ack()
            }
            (53, false) if self.mode == Mode::Android && setup.index == 0 => {
                self.mode = Mode::Accessory;
                self.descriptors = descriptors(AOA_VENDOR, AOA_PID);
                self.reenumerate = true;
                Reply::ack()
            }
            _ => Reply::Stall,
        }
    }

    fn out(&mut self, ep: u8, data: &[u8], _violations: &mut Violations) -> Reply {
        if self.mode != Mode::Accessory || ep != 2 {
            return Reply::Stall;
        }
        let Ok(mut bridge) = self.bridge.try_lock() else {
            return Reply::Nak;
        };
        bridge_poll(&mut bridge);
        if bridge.disconnected {
            bridge.disconnected = false;
            self.input.clear();
            self.output.clear();
            return Reply::Nak;
        }
        if bridge.client.is_some() {
            if bridge.tx.len() + data.len() > MAX_QUEUED {
                return Reply::Nak;
            }
            bridge.tx.extend_from_slice(data);
            bridge_poll(&mut bridge);
            return Reply::ack();
        }
        Reply::Nak
    }

    fn in_transfer(&mut self, ep: u8, max: usize, _violations: &mut Violations) -> Reply {
        if self.mode != Mode::Accessory || ep != 1 {
            return Reply::Nak;
        }
        if let Ok(mut bridge) = self.bridge.try_lock() {
            bridge_poll(&mut bridge);
            if bridge.disconnected {
                bridge.disconnected = false;
                self.input.clear();
                self.output.clear();
                return Reply::Nak;
            }
            if bridge.client.is_some() {
                if bridge.frame.is_empty() {
                    let Some(total) = validate_frame_prefix(&bridge.rx) else {
                        return Reply::Nak;
                    };
                    if total == 4 {
                        bridge.client = None;
                        bridge.rx.clear();
                        bridge.tx.clear();
                        bridge.disconnected = true;
                        return Reply::Stall;
                    }
                    if bridge.rx.len() < total {
                        return Reply::Nak;
                    }
                    bridge.frame = bridge.rx.drain(..total).collect();
                    bridge.frame_offset = 0;
                }
                let end = (bridge.frame_offset + max).min(bridge.frame.len());
                let data = bridge.frame[bridge.frame_offset..end].to_vec();
                bridge.frame_offset = end;
                if end == bridge.frame.len() {
                    bridge.frame.clear();
                    bridge.frame_offset = 0;
                }
                return Reply::Data(data);
            }
        }
        Reply::Nak
    }

    fn reset(&mut self) {
        self.input.clear();
        self.output.clear();
        if let Ok(mut bridge) = self.bridge.lock() {
            bridge.tx.clear();
            bridge.rx.clear();
            bridge.frame.clear();
            bridge.frame_offset = 0;
            bridge.disconnected = false;
        }
    }
    fn in_unlinked(&mut self, ep: u8, _max: usize) -> Option<Vec<u8>> {
        if ep != 1 {
            return None;
        }
        match self.bridge.try_lock() {
            Ok(mut bridge) if !bridge.frame.is_empty() => {
                let bytes = bridge.frame[bridge.frame_offset..].to_vec();
                bridge.frame.clear();
                bridge.frame_offset = 0;
                Some(bytes)
            }
            _ => None,
        }
    }
    fn take_renumeration(&mut self) -> bool {
        std::mem::take(&mut self.reenumerate)
    }
}

fn main() -> Result<(), Box<dyn Error>> {
    // The handler only sets an atomic flag; cleanup runs on a normal thread.
    unsafe {
        libc::signal(
            libc::SIGINT,
            request_stop as *const () as libc::sighandler_t,
        );
        libc::signal(
            libc::SIGTERM,
            request_stop as *const () as libc::sighandler_t,
        );
    }
    let filter = tracing_subscriber::EnvFilter::try_from_default_env()
        .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info"));
    if let Some(log_path) = std::env::var_os("PLUGFS_SIM_LOG") {
        let log = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW)
            .open(log_path)?;
        tracing_subscriber::fmt()
            .json()
            .with_target(false)
            .with_env_filter(filter)
            .with_writer(log)
            .init();
    } else {
        tracing_subscriber::fmt()
            .json()
            .with_target(false)
            .with_env_filter(filter)
            .init();
    }
    let mut args = std::env::args().skip(1);
    let first = args.next();
    if matches!(first.as_deref(), Some("--help" | "-h" | "help")) {
        println!(
            "plugfs-sim — opt-in AOA USB/IP simulator\n\nUSAGE:\n    plugfs-sim <COMMAND>\n\nCOMMANDS:\n    start       Start a detached simulator instance\n    connect     Attach/replug its virtual USB device\n    disconnect  Detach its virtual USB device\n    reconnect   Reset and re-enumerate the virtual device\n    status      Show lifecycle and AOA identity as JSON\n    stop        Detach and stop this simulator instance\n\nWith no command, run attached in the foreground. --cycles COUNT retains the legacy bounded mode."
        );
        return Ok(());
    }
    if let Some(action) = first.as_deref() {
        if [
            "start",
            "connect",
            "disconnect",
            "reconnect",
            "status",
            "stop",
        ]
        .contains(&action)
        {
            if args.next().is_some() {
                return Err("too many arguments".into());
            }
            return if action == "start" {
                start_detached()
            } else {
                run_child(action)
            };
        }
    }
    let cycles = match (first.as_deref(), args.next()) {
        (Some("--cycles"), Some(value)) => value.parse::<usize>()?,
        (None, None) => 0,
        _ => return Err("usage: plugfs-sim [start|connect|disconnect|reconnect|status] or plugfs-sim [--cycles COUNT]".into()),
    };
    let bridge = Arc::new(Mutex::new(BridgeState::default()));
    start_bridge(bridge.clone())?;
    for cycle in 1..=if cycles == 0 { usize::MAX } else { cycles } {
        eprintln!("starting Android identity attach cycle {cycle}");
        let model_bridge = bridge.clone();
        let session = Builder::new(Box::new(move |_: &[(String, String)]| {
            Ok(Box::new(PlugFs::new(model_bridge.clone())) as Box<dyn DeviceModel>)
        }))
        .attach(true)
        .control(Address::Unix(control_socket_path()))
        .start()?;
        let socket = control_socket_path();
        let pidfile = pid_path(&socket);
        let mut pid_file = std::fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW)
            .open(&pidfile)?;
        writeln!(pid_file, "{}", std::process::id())?;
        tracing::info!(socket = %socket.display(), cycle, "simulator session started");
        let stopper = session.stopper();
        let (done_tx, done_rx) = mpsc::channel();
        let worker = thread::spawn(move || {
            let _ = done_tx.send(session.run().map(|report| report.violations));
        });
        tracing::info!("attached 04e8:6860 AOA 1.0 simulator; negotiate with plugfs probe");
        if cycles == 0 {
            let result = loop {
                match done_rx.recv_timeout(Duration::from_millis(100)) {
                    Ok(result) => break result,
                    Err(mpsc::RecvTimeoutError::Timeout) => {
                        if STOP_REQUESTED.load(Ordering::Relaxed) {
                            stopper.finish();
                        }
                    }
                    Err(error) => return Err(error.into()),
                }
            };
            tracing::info!(?result, "simulator session ended");
            worker.join().map_err(|_| "simulator worker panicked")?;
            let _ = std::fs::remove_file(pidfile);
            result?;
            return Ok(());
        }
        thread::sleep(Duration::from_secs(8));
        stopper.finish();
        done_rx.recv_timeout(Duration::from_secs(10))??;
        worker.join().map_err(|_| "simulator worker panicked")?;
        let _ = std::fs::remove_file(pidfile);
        if cycle < cycles {
            thread::sleep(Duration::from_millis(500));
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_prefix_waits_for_header_and_rejects_bad_lengths() {
        assert_eq!(validate_frame_prefix(&[]), None);
        assert_eq!(validate_frame_prefix(&[0, 0, 0]), None);
        assert_eq!(validate_frame_prefix(&[0, 0, 0, 0]), None);
        assert_eq!(
            validate_frame_prefix(&(MAX_FRAME as u32 + 1).to_be_bytes()),
            None
        );
        assert_eq!(validate_frame_prefix(&[0, 0, 0, 1]), Some(5));
        assert_eq!(validate_frame_prefix(&[0, 0, 0x10, 0]), Some(4100));
    }

    #[test]
    fn queues_are_bounded_by_protocol_frame_size() {
        assert_eq!(
            validate_frame_prefix(&(MAX_FRAME as u32).to_be_bytes()),
            Some(MAX_QUEUED)
        );
    }

    #[test]
    fn bridge_disconnect_clears_pending_requests_and_requires_reconnect() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let client_thread = thread::spawn(move || TcpStream::connect(address).unwrap());
        let (peer, _) = listener.accept().unwrap();
        let client = client_thread.join().unwrap();
        client.set_nonblocking(true).unwrap();
        drop(peer);
        let mut state = BridgeState {
            client: Some(client),
            rx: vec![0, 0, 0, 4, b'P', b'I'],
            tx: vec![1, 2, 3],
            frame: vec![0, 0, 0, 4, b'P', b'I'],
            frame_offset: 2,
            disconnected: false,
        };
        bridge_poll(&mut state);
        assert!(state.client.is_none());
        assert!(state.rx.is_empty());
        assert!(state.tx.is_empty());
        assert!(state.frame.is_empty());
        assert_eq!(state.frame_offset, 0);
        assert!(state.disconnected);
    }

    #[test]
    fn pending_frame_is_not_overwritten_by_the_next_response() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (_peer, _) = listener.accept().unwrap();
        client.set_nonblocking(true).unwrap();
        let state = Arc::new(Mutex::new(BridgeState {
            client: Some(client),
            rx: vec![0, 0, 0, 1, b'B'],
            frame: vec![0, 0, 0, 1, b'A'],
            ..BridgeState::default()
        }));
        let mut model = PlugFs::new(state);
        model.mode = Mode::Accessory;
        let mut violations = Violations::default();
        assert_eq!(
            model.in_transfer(1, 5, &mut violations),
            Reply::Data(vec![0, 0, 0, 1, b'A'])
        );
        assert_eq!(
            model.in_transfer(1, 5, &mut violations),
            Reply::Data(vec![0, 0, 0, 1, b'B'])
        );
    }

    #[test]
    fn no_android_connection_never_emulates_a_successful_echo() {
        let mut model = PlugFs::new(Arc::new(Mutex::new(BridgeState::default())));
        model.mode = Mode::Accessory;
        let mut violations = Violations::default();
        assert_eq!(
            model.out(2, &[0, 0, 0, 4, b'P', b'I', b'N', b'G'], &mut violations),
            Reply::Nak
        );
        assert_eq!(model.in_transfer(1, 8, &mut violations), Reply::Nak);
    }
}
