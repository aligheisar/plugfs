"""Expose attached PlugFS sessions through GVfs's remote volume monitor."""
import os
from pathlib import Path
import re
import socket
import stat
import sys
import time

from gi.repository import Gio, GLib

try:
    from gi.repository import GioUnix
except ImportError:
    GioUnix = None

BUS_NAME = f"org.plugfs.VolumeMonitor.User{os.getuid()}"
INTERFACE = "org.gtk.Private.RemoteVolumeMonitor"
OBJECT_PATH = "/org/gtk/Private/RemoteVolumeMonitor"
VOLUME = "(ssssssbbssa{ss}sa{sv})"
MOUNT = "(ssssssbsassa{sv})"
DRIVE = "(ssssbbbbbbbbuasa{ss}sa{sv})"
PORT = re.compile(r"[0-9]+-[0-9]+(?:\.[0-9]+)*")
ROOT = Path(os.environ["XDG_RUNTIME_DIR"]) / "plugfs"

METHODS = """
<method name="IsSupported"><arg type="b" direction="out"/></method>
<method name="List"><arg type="a{drive}" direction="out"/>
<arg type="a{volume}" direction="out"/><arg type="a{mount}" direction="out"/></method>
<method name="CancelOperation"><arg type="s"/><arg type="b" direction="out"/></method>
<method name="VolumeMount"><arg type="s"/><arg type="s"/><arg type="u"/><arg type="s"/></method>
<method name="MountUnmount"><arg type="s"/><arg type="s"/><arg type="u"/><arg type="s"/></method>
""".format(drive=DRIVE, volume=VOLUME, mount=MOUNT)
SIGNALS = "".join(
    f'<signal name="{kind}{action}"><arg type="s"/><arg type="s"/><arg type="{signature}"/></signal>'
    for kind, signature in (("Mount", MOUNT), ("Volume", VOLUME))
    for action in ("Added", "Removed", "Changed")
)
NODE = Gio.DBusNodeInfo.new_for_xml(f'<node><interface name="{INTERFACE}">{METHODS}{SIGNALS}</interface></node>')


class Monitor:
    def __init__(self, bus):
        self.bus = bus
        self.volumes = {}
        self.mounts = {}
        self.cancellations = {}
        ROOT.mkdir(mode=0o700, exist_ok=True)
        self.directory = Gio.File.new_for_path(str(ROOT)).monitor_directory(Gio.FileMonitorFlags.NONE)
        self.directory.connect("changed", self.refresh)
        monitor_type = GioUnix.MountMonitor if GioUnix is not None else Gio.UnixMountMonitor
        self.mount_monitor = monitor_type.get()
        self.mount_monitor.connect("mounts-changed", self.refresh)
        self.refresh()

    def refresh(self, *_):
        volumes = {}
        mounts = {}
        for address in ROOT.glob("*.control"):
            port = address.stem
            if not PORT.fullmatch(port) or not Path("/sys/bus/usb/devices", port).exists():
                continue
            try:
                if not stat.S_ISSOCK(address.lstat().st_mode):
                    continue
                with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as control:
                    control.connect(str(address))
            except OSError:
                continue
            path = ROOT / port
            mount_at = GioUnix.MountEntry.at if GioUnix is not None else Gio.unix_mount_at
            mount, _timestamp = mount_at(str(path))
            mounted = mount is not None and mount.get_fs_type() == "fuse.plugfs"
            name = f"Android phone ({port})"
            mount_id = port if mounted else ""
            volumes[port] = (
                port, name, "phone", "phone-symbolic", "", "", not mounted, False,
                "", mount_id, {}, port, {},
            )
            if mounted:
                mounts[port] = (
                    port, name, "phone", "phone-symbolic", "", path.as_uri(),
                    True, port, [], port, {},
                )
        self.emit_changes("Mount", MOUNT, self.mounts, mounts, removals_only=True)
        self.emit_changes("Volume", VOLUME, self.volumes, volumes)
        self.emit_changes("Mount", MOUNT, self.mounts, mounts, skip_removals=True)
        self.volumes, self.mounts = volumes, mounts

    def emit_changes(self, kind, signature, old, new, *, removals_only=False, skip_removals=False):
        for port in old.keys() | new.keys():
            if port not in new:
                if skip_removals:
                    continue
                action, value = "Removed", old[port]
            elif removals_only or old.get(port) == new[port]:
                continue
            else:
                action, value = ("Changed" if port in old else "Added"), new[port]
            self.bus.emit_signal(
                None, OBJECT_PATH, INTERFACE, kind + action,
                GLib.Variant(f"(ss{signature})", (BUS_NAME, port, value)),
            )

    def call(self, _bus, sender, _path, _interface, method, parameters, invocation):
        if method == "IsSupported":
            invocation.return_value(GLib.Variant("(b)", (True,)))
        elif method == "List":
            self.refresh()
            invocation.return_value(GLib.Variant(
                f"(a{DRIVE}a{VOLUME}a{MOUNT})",
                ([], list(self.volumes.values()), list(self.mounts.values())),
            ))
        elif method == "CancelOperation":
            key = (sender, parameters.unpack()[0])
            pending = self.cancellations.get(key)
            if pending is not None:
                pending.cancel()
            invocation.return_value(GLib.Variant("(b)", (pending is not None,)))
        else:
            port, cancellation, flags, _operation = parameters.unpack()
            self.refresh()
            if port not in self.volumes:
                self.error(invocation, Gio.IOErrorEnum.NOT_FOUND, "The PlugFS phone has disconnected")
            elif method == "MountUnmount":
                self.unmount(port, flags, invocation)
            else:
                self.mount(port, (sender, cancellation), invocation)

    def unmount(self, port, flags, invocation):
        if port not in self.mounts:
            self.error(invocation, Gio.IOErrorEnum.NOT_MOUNTED, "The PlugFS phone is already unmounted")
            return
        arguments = ["fusermount3", "-u"]
        if flags & int(Gio.MountUnmountFlags.FORCE):
            arguments.append("-z")
        arguments.extend(["--", str(ROOT / port)])
        try:
            process = Gio.Subprocess.new(arguments, Gio.SubprocessFlags.NONE)
        except GLib.Error as error:
            invocation.return_gerror(error)
            return

        def done(proc, result):
            try:
                proc.wait_check_finish(result)
                self.refresh()
                invocation.return_value(GLib.Variant("()", ()))
            except GLib.Error as error:
                invocation.return_gerror(error)

        process.wait_check_async(None, done)

    def mount(self, port, key, invocation):
        if port in self.mounts:
            invocation.return_value(GLib.Variant("()", ()))
            return
        if key in self.cancellations:
            self.error(invocation, Gio.IOErrorEnum.PENDING, "A mount operation is already pending")
            return
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as control:
                control.setblocking(False)
                control.sendto(b"mount", str(ROOT / f"{port}.control"))
        except OSError as error:
            self.error(invocation, Gio.IOErrorEnum.FAILED, str(error))
            return
        cancellable = Gio.Cancellable()
        self.cancellations[key] = cancellable
        deadline = time.monotonic() + 120

        def check():
            self.refresh()
            if cancellable.is_cancelled():
                self.error(invocation, Gio.IOErrorEnum.CANCELLED, "Mount request cancelled")
            elif port in self.mounts:
                invocation.return_value(GLib.Variant("()", ()))
            elif port not in self.volumes:
                self.error(invocation, Gio.IOErrorEnum.NOT_FOUND, "The PlugFS phone disconnected")
            elif time.monotonic() >= deadline:
                self.error(invocation, Gio.IOErrorEnum.TIMED_OUT, "The phone did not approve the mount")
            else:
                return GLib.SOURCE_CONTINUE
            self.cancellations.pop(key)
            return GLib.SOURCE_REMOVE

        GLib.timeout_add(200, check)

    @staticmethod
    def error(invocation, code, message):
        invocation.return_error_literal(Gio.io_error_quark(), int(code), message)


def main():
    loop = GLib.MainLoop()

    def acquired(bus, _name):
        monitor = Monitor(bus)
        bus.register_object(OBJECT_PATH, NODE.interfaces[0], monitor.call)

    def lost(_bus, _name):
        loop.quit()

    Gio.bus_own_name(Gio.BusType.SESSION, BUS_NAME, Gio.BusNameOwnerFlags.NONE, acquired, None, lost)
    loop.run()


if __name__ == "__main__":
    sys.exit(main())
