use clap::Subcommand;
use std::fmt::Write as _;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

const ANDROID_PACKAGE: &str = "com.plugfs.android";
const INSTALLED_CLI: &str = "# PlugFS installed CLI: ";
const UNIT: &str = include_str!("../../packaging/systemd/plugfs@.service");
const UDEV_RULES: &str = include_str!("../../packaging/udev/70-plugfs.rules");

#[derive(Subcommand)]
pub enum Install {
    /// Install or update the Android app from an APK
    Android {
        apk: PathBuf,
        /// ADB serial from adb devices
        #[arg(long)]
        serial: Option<String>,
    },
    /// Install this copy of the Linux CLI
    Linux {
        /// Destination directory (defaults to ~/.local/bin)
        #[arg(long)]
        bin_dir: Option<PathBuf>,
        /// Normal-mode USB VID:PID to enable automount for (repeat for more devices)
        #[arg(long = "usb-id", value_parser = usb_id)]
        usb_ids: Vec<(u16, u16)>,
    },
}

#[derive(Subcommand)]
pub enum Uninstall {
    /// Uninstall the Android app and delete its private data
    Android {
        /// ADB serial from adb devices
        #[arg(long)]
        serial: Option<String>,
    },
    /// Remove the installed Linux CLI
    Linux {
        /// Installation directory (defaults to the directory recorded during install)
        #[arg(long)]
        bin_dir: Option<PathBuf>,
    },
}

impl Install {
    pub fn run(self) -> io::Result<()> {
        match self {
            Self::Android { apk, serial } => {
                let apk = apk.canonicalize()?;
                if !apk.is_file() {
                    return Err(io::Error::other("APK path must be a file"));
                }
                check_status(adb(serial).args(["install", "-r"]).arg(apk), "adb")
            }
            Self::Linux { bin_dir, usb_ids } => install_linux(bin_dir, &usb_ids),
        }
    }
}

impl Uninstall {
    pub fn run(self) -> io::Result<()> {
        match self {
            Self::Android { serial } => {
                check_status(adb(serial).args(["uninstall", ANDROID_PACKAGE]), "adb")
            }
            Self::Linux { bin_dir } => uninstall_linux(bin_dir),
        }
    }
}

fn usb_id(value: &str) -> Result<(u16, u16), String> {
    let parse = |part: &str| {
        if part.len() == 4 && part.bytes().all(|byte| byte.is_ascii_hexdigit()) {
            u16::from_str_radix(part, 16).ok()
        } else {
            None
        }
    };
    value
        .split_once(':')
        .and_then(|(vendor, product)| Some((parse(vendor)?, parse(product)?)))
        .ok_or_else(|| "expected a USB ID in four-digit hexadecimal VID:PID format".into())
}

fn install_linux(bin_dir: Option<PathBuf>, usb_ids: &[(u16, u16)]) -> io::Result<()> {
    let (unit_path, rule_path) = setup_paths()?;
    let destination = linux_path(bin_dir)?;
    let source = std::env::current_exe()?.canonicalize()?;
    let executable = destination
        .to_str()
        .filter(|path| !path.chars().any(char::is_control))
        .ok_or_else(|| io::Error::other("Install path must be UTF-8 without control characters"))?;
    let installed_path = executable;
    let executable = executable
        .replace('\\', r"\\")
        .replace('"', r#"\""#)
        .replace('%', "%%");
    let unit = UNIT.replace(
        "ExecStart=/usr/bin/plugfs",
        &format!("ExecStart=:\"{executable}\""),
    );
    let unit = format!("{INSTALLED_CLI}{installed_path}\n{unit}");
    check_status(Command::new("fusermount3").arg("--version"), "fusermount3")?;
    check_status(
        systemctl().arg("show-environment").stdout(Stdio::null()),
        "systemctl",
    )?;
    check_status(Command::new("sudo").arg("-v"), "sudo")?;

    if destination != source {
        check_status(
            Command::new("install")
                .args(["-D", "-m", "0755", "-T", "--"])
                .arg(source)
                .arg(&destination),
            "install",
        )?;
    }
    std::fs::create_dir_all(unit_path.parent().expect("unit directory"))?;
    std::fs::write(&unit_path, unit)?;
    check_status(systemctl().arg("daemon-reload"), "systemctl")?;

    // Keep an existing allowlist when upgrading without --usb-id.
    if !usb_ids.is_empty() || !rule_path.try_exists()? {
        let mut rules = UDEV_RULES.to_owned();
        for &(vendor, product) in usb_ids {
            writeln!(
                rules,
                r#"ACTION=="add", SUBSYSTEM=="usb", ENV{{DEVTYPE}}=="usb_device", ATTR{{idVendor}}=="{vendor:04x}", ATTR{{idProduct}}=="{product:04x}", MODE="0660", TAG+="uaccess", TAG+="systemd", ENV{{SYSTEMD_USER_WANTS}}+="plugfs@%k:$attr{{devnum}}.service""#
            ).expect("writing to a String cannot fail");
        }
        let mut writer = Command::new("sudo")
            .arg("tee")
            .arg(&rule_path)
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .spawn()?;
        let written = writer
            .stdin
            .take()
            .expect("piped stdin")
            .write_all(rules.as_bytes());
        let status = writer.wait()?;
        written?;
        if !status.success() {
            return Err(io::Error::other(format!(
                "Writing udev rules failed with {status}"
            )));
        }
    }
    reload_udev()?;
    println!(
        "Installed PlugFS at {}. Reconnect USB devices to apply the rules.",
        destination.display()
    );
    Ok(())
}

fn uninstall_linux(bin_dir: Option<PathBuf>) -> io::Result<()> {
    let (unit_path, rule_path) = setup_paths()?;
    let unit = match std::fs::read_to_string(&unit_path) {
        Ok(contents) => Some(contents),
        Err(error) if error.kind() == io::ErrorKind::NotFound => None,
        Err(error) => return Err(error),
    };
    let recorded_path = unit
        .as_deref()
        .and_then(|contents| contents.lines().next())
        .and_then(|line| line.strip_prefix(INSTALLED_CLI))
        .map(PathBuf::from)
        .filter(|path| path.is_absolute() && path.file_name().is_some_and(|name| name == "plugfs"));
    let destination = match (bin_dir, recorded_path) {
        (None, Some(path)) => path,
        (directory, _) => linux_path(directory)?,
    };
    if rule_path.try_exists()? {
        check_status(
            Command::new("sudo").args(["rm", "-f", "--"]).arg(rule_path),
            "sudo",
        )?;
        reload_udev()?;
    }
    if unit.is_some() {
        check_status(systemctl().args(["stop", "plugfs@*.service"]), "systemctl")?;
    }
    remove_if_present(&destination)?;
    if unit.is_some() {
        remove_if_present(&unit_path)?;
        check_status(systemctl().arg("daemon-reload"), "systemctl")?;
    }
    if let Some(runtime) = std::env::var_os("XDG_RUNTIME_DIR")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
    {
        match std::fs::remove_dir(runtime.join("plugfs")) {
            Ok(()) => {}
            Err(error)
                if matches!(
                    error.kind(),
                    io::ErrorKind::NotFound | io::ErrorKind::DirectoryNotEmpty
                ) => {}
            Err(error) => return Err(error),
        }
    }
    println!("Removed PlugFS from {}", destination.display());
    Ok(())
}

fn setup_paths() -> io::Result<(PathBuf, PathBuf)> {
    let uid = unsafe { libc::geteuid() };
    if uid == 0 {
        return Err(io::Error::other(
            "Run this command as your desktop user. It calls sudo for udev setup.",
        ));
    }
    let config = match std::env::var_os("XDG_CONFIG_HOME").map(PathBuf::from) {
        Some(path) if path.is_absolute() => path,
        _ => home_path()?.join(".config"),
    };
    Ok((
        config.join("systemd/user/plugfs@.service"),
        PathBuf::from(format!("/etc/udev/rules.d/71-plugfs-{uid}.rules")),
    ))
}

fn reload_udev() -> io::Result<()> {
    check_status(
        Command::new("sudo").args(["udevadm", "control", "--reload"]),
        "sudo",
    )
}

fn systemctl() -> Command {
    let mut command = Command::new("systemctl");
    command.arg("--user");
    command
}

fn remove_if_present(path: &Path) -> io::Result<()> {
    match std::fs::remove_file(path) {
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}

fn home_path() -> io::Result<PathBuf> {
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
        .ok_or_else(|| io::Error::other("HOME must be set to an absolute path"))?;
    Ok(home)
}

fn linux_path(bin_dir: Option<PathBuf>) -> io::Result<PathBuf> {
    let directory = match bin_dir {
        Some(path) => std::path::absolute(path)?,
        None => home_path()?.join(".local/bin"),
    };
    Ok(directory.join("plugfs"))
}

fn adb(serial: Option<String>) -> Command {
    let mut command = Command::new("adb");
    if let Some(serial) = serial {
        command.arg("-s").arg(serial);
    }
    command
}

fn check_status(command: &mut Command, name: &str) -> io::Result<()> {
    let status = command
        .status()
        .map_err(|error| io::Error::new(error.kind(), format!("Could not run {name}: {error}")))?;
    if status.success() {
        Ok(())
    } else {
        Err(io::Error::other(format!("{name} exited with {status}")))
    }
}
