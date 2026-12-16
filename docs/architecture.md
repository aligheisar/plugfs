# Initial architecture

The host begins Android Open Accessory negotiation over USB control endpoint zero, then waits for Google accessory-mode re-enumeration before opening bulk endpoints. The Android app handles the attached-accessory intent and obtains user permission before opening the accessory file descriptor. It runs a connected-device foreground service only for the active accessory session.

The protocol provides framed echo plus a narrow single-file upload to Android's `Downloads/PlugFS` through MediaStore. It does not expose a general filesystem. See [protocol/PROTOCOL.md](../protocol/PROTOCOL.md) for identity strings, IDs, framing and version policy. The CLI and app must change together when that contract changes.
