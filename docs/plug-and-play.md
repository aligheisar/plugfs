# Automatic mounts on Linux

With the phone connected in its normal USB mode, run `plugfs devices`.
Use the phone's four-digit vendor and product ID to opt in to negotiation.
The USB ID can vary with the phone's USB mode. Configure only IDs you want
PlugFS to switch out of their current mode.

Run `plugfs install linux --usb-id 18d1:4e11` with the phone's actual ID,
then reconnect it. Repeat `--usb-id` for additional device IDs. The installer
writes a per-user rule file and installs the service template. An upgrade
without `--usb-id` keeps the existing allowlist. Run `plugfs uninstall linux`
to stop automatic mounts and remove the installed CLI, unit and rule file.

### Manual setup

1. Install the [systemd user service template](../packaging/systemd/README.md).
2. Install [70-plugfs.rules](../packaging/udev/70-plugfs.rules) under
   `/etc/udev/rules.d/`. Create `/etc/udev/rules.d/71-plugfs-automount.rules`
   with one rule per normal-mode USB ID. For example:

   ```udev
   ACTION=="add", SUBSYSTEM=="usb", ENV{DEVTYPE}=="usb_device", ATTR{idVendor}=="18d1", ATTR{idProduct}=="4e11", MODE="0660", TAG+="uaccess", TAG+="systemd", ENV{SYSTEMD_USER_WANTS}+="plugfs@%k:$attr{devnum}.service"
   ```

3. Run `sudo udevadm control --reload` and reconnect the phone.

Rules are a one-time administrator setup. The active-seat ACL grants the
desktop user USB access, and systemd runs the connection service as that
user. If you enabled an earlier `plugfs.service`, disable it with
`systemctl --user disable --now plugfs.service` when switching to this setup.

udev requests a service on initial attach. The port and USB address identify
that attachment, and the same process follows the switch into AOA mode.
[systemd device activation](https://www.freedesktop.org/software/systemd/man/latest/systemd.device.html)

Android may ask for permission to open the accessory. Accept that prompt within
25 seconds of the host opening the accessory. Then open PlugFS and
approve storage for that USB connection.

For writable phone storage, tap **Grant all-files access** and enable the
Android setting for PlugFS. Return to PlugFS and tap **Share phone storage for
this USB connection (read and write)**. This shares the primary shared storage,
including Downloads, DCIM and Documents. The Android app directory is excluded.
Removable SD cards are outside this mount. Use the existing folder approval
option for a read-only mount. Shared files can also change on the phone, so
close a file on one side before editing it on the other.
[Android all-files access](https://developer.android.com/training/data-storage/manage-all-files)

The connection service mounts at
`$XDG_RUNTIME_DIR/plugfs/BUS-PORTS`. For example, `1-3.2` names port 2 on
the hub connected to bus 1 port 3. This name describes the port, so it
changes if you move the phone. Several approved phones on different
ports can be mounted at once. The service notification opens PlugFS for
approval and reports cumulative file bytes read and written across
concurrent operations. Its Disconnect action closes the connection.

## Nemo Devices

Install with `plugfs install linux --nemo` to register the PlugFS volume
monitor. This requires GVfs and Python GIO bindings. Sign out and back in
to load the registration in existing desktop apps. Nemo shows the attached
phone under **Devices** with a phone icon. Use **Unmount** to close the
filesystem while keeping the USB session available, and **Mount** to reopen
it. The per-connection process exits when you disconnect the cable or end
USB access on Android. The desktop volume monitor starts on demand through
D-Bus.

## Remember a computer

1. Install OpenSSL on Linux. On the first connection, enable **Always open
   PlugFS** in Android's USB chooser to remember the app association.
2. Enable Android all-files access for PlugFS. In PlugFS, tap **Trust this
   computer for shared storage**.
3. Compare the fingerprint with the **PlugFS computer key** line in
   `journalctl --user -u 'plugfs@*.service'`. Tap **Trust** when it matches.

PlugFS remembers one computer key and approves primary shared storage on
subsequent USB connections after that key proves possession. **Forget
trusted computer** removes trust and ends any active remembered access.
**End USB access** affects the current session. Authorization has a
two-minute deadline when the phone needs manual approval.

A trusted computer can connect while the screen is locked when Android
permits a new USB data connection. Unlock the phone once after a reboot.
If Android blocks new USB data connections on the lock screen, unlock it
before connecting.
[Android USB protection](https://support.google.com/android/answer/16778864)

To repeat the emulator check, add `04e8:6860` to the udev rule and use the
[USB/IP simulator](usb-simulator.md). Start the simulator, promptly open
`plugfs-debug://v2` on the emulator, then open PlugFS and approve the workspace.
Check the mount with `findmnt -rn -t fuse.plugfs` and the service with
`systemctl --user list-units 'plugfs@*.service'`. Disconnect the simulator
and confirm that both the mount and service instance disappear.
