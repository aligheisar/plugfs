use crate::filesystem::Client;
use std::fs::{self, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt};
use std::path::PathBuf;
use std::process::{Command, Stdio};

const DOMAIN: &[u8] = b"PlugFS computer authentication v2\0";

pub fn authenticate(client: &Client) -> io::Result<()> {
    let identity = identity()?;
    let public = openssl(
        Command::new("openssl")
            .args(["pkey", "-pubout", "-outform", "DER", "-in"])
            .arg(&identity),
        &[],
    )?;
    let nonce = match client.call(0x40, public.clone()) {
        Ok(nonce) if nonce.len() == 32 => nonce,
        Err(libc::EOPNOTSUPP) => return Ok(()),
        Err(error) => return Err(io::Error::from_raw_os_error(error)),
        Ok(_) => {
            return Err(io::Error::other(
                "Invalid computer authentication challenge",
            ));
        }
    };
    let signature = openssl(
        Command::new("openssl")
            .args(["dgst", "-sha256", "-sign"])
            .arg(identity),
        &[DOMAIN, &nonce].concat(),
    )?;
    let response = client
        .call(0x41, signature)
        .map_err(io::Error::from_raw_os_error)?;
    if !response.is_empty() {
        return Err(io::Error::other("Invalid computer authentication response"));
    }
    let digest = openssl(
        Command::new("openssl").args(["dgst", "-sha256", "-binary"]),
        &public,
    )?;
    let fingerprint: String = digest.iter().map(|byte| format!("{byte:02x}")).collect();
    tracing::info!(%fingerprint, "PlugFS computer key");
    Ok(())
}

pub fn data_directory() -> io::Result<PathBuf> {
    let data = std::env::var_os("XDG_DATA_HOME")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
        .or_else(|| {
            std::env::var_os("HOME")
                .map(PathBuf::from)
                .filter(|path| path.is_absolute())
                .map(|path| path.join(".local/share"))
        })
        .ok_or_else(|| io::Error::other("An absolute data directory is required for pairing"))?;
    Ok(data.join("plugfs"))
}

pub fn private_data_directory() -> io::Result<PathBuf> {
    let directory = data_directory()?;
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(&directory)?;
    let metadata = fs::symlink_metadata(&directory)?;
    if !metadata.is_dir()
        || metadata.uid() != unsafe { libc::geteuid() }
        || metadata.mode() & 0o077 != 0
    {
        return Err(io::Error::other("PlugFS data directory must be private"));
    }
    Ok(directory)
}

fn identity() -> io::Result<PathBuf> {
    let key = private_data_directory()?.join("computer.pem");
    let directory = key.parent().expect("computer key directory");
    if !key.try_exists()? {
        let pem = openssl(
            Command::new("openssl").args([
                "genpkey",
                "-algorithm",
                "EC",
                "-pkeyopt",
                "ec_paramgen_curve:prime256v1",
            ]),
            &[],
        )?;
        let temporary = directory.join(format!(".computer-{}.pem", std::process::id()));
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&temporary)?;
        let result = file
            .write_all(&pem)
            .and_then(|()| fs::hard_link(&temporary, &key));
        let cleanup = fs::remove_file(temporary);
        match result {
            Err(error) if error.kind() != io::ErrorKind::AlreadyExists => return Err(error),
            _ => cleanup?,
        }
    }
    let metadata = fs::symlink_metadata(&key)?;
    if !metadata.is_file()
        || metadata.uid() != unsafe { libc::geteuid() }
        || metadata.mode() & 0o077 != 0
    {
        return Err(io::Error::other("PlugFS computer key must be private"));
    }
    Ok(key)
}

fn openssl(command: &mut Command, input: &[u8]) -> io::Result<Vec<u8>> {
    let mut child = command
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()?;
    let written = child.stdin.take().expect("piped stdin").write_all(input);
    let output = child.wait_with_output()?;
    if !output.status.success() {
        return Err(io::Error::other(format!(
            "OpenSSL exited with {}",
            output.status
        )));
    }
    written?;
    Ok(output.stdout)
}
