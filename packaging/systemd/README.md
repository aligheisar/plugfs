Install [plugfs@.service](plugfs@.service) under
`~/.config/systemd/user/` and ensure the CLI is installed at
`/usr/bin/plugfs`. Adjust `ExecStart` for a different CLI path. Run
`systemctl --user daemon-reload` to make the template available.

Add a udev rule for each phone's normal USB ID using the
[plug-and-play setup guide](../../docs/plug-and-play.md). The rule requests a
new user service instance on attach. Each instance handles one connection
and exits when that session ends. The service has no login startup target.
View connection logs with `journalctl --user -u 'plugfs@*.service'`.
