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

Android may ask for permission to open the accessory. Open PlugFS and
approve storage for that USB connection. The connection service mounts read-only at
`$XDG_RUNTIME_DIR/plugfs/BUS-PORTS`. For example, `1-3.2` names port 2 on
the hub connected to bus 1 port 3. This name describes the port, so it
changes if you move the phone. Several approved phones on different
ports can be mounted at once. The service notification opens PlugFS for
approval and reports cumulative file bytes read and written across
concurrent operations. Its Disconnect action closes the connection.

Open the mount by path in a terminal, GNOME Files or Dolphin. A bookmark
to `$XDG_RUNTIME_DIR/plugfs` gives quick access to the active mount
directories. FUSE already serves these paths to GIO and other desktop
applications. A GVfs backend would add another I/O implementation and
provide a GIO-specific URI. Sidebar device discovery could use a volume
monitor in the future. Phase 10 uses the FUSE path directly.
[GIO architecture](https://gnome.pages.gitlab.gnome.org/gtk/gio/overview.html)

Unplugging, ending Android storage access, or stopping the connection
service unmounts storage and ends that process. Reconnect for a fresh
udev event and approve again. Authorization has a two-minute deadline.

To repeat the emulator check, add `04e8:6860` to the udev rule and use the
[USB/IP simulator](usb-simulator.md). Start the simulator, promptly open
`plugfs-debug://v2` on the emulator, then open PlugFS and approve the workspace.
Check the mount with `findmnt -rn -t fuse.plugfs` and the service with
`systemctl --user list-units 'plugfs@*.service'`. Disconnect the simulator
and confirm that both the mount and service instance disappear.
