# Initial architecture

The host begins Android Open Accessory negotiation over USB control endpoint zero, then waits for Google accessory-mode re-enumeration before opening bulk endpoints. The Android app handles the attached-accessory intent and obtains user permission before opening the accessory file descriptor. It runs a connected-device foreground service only for the active accessory session.

The existing v1 protocol supports framed `PING` echo and the narrow `PUT1` upload to Android's `Downloads/PlugFS` through MediaStore. A preliminary v2 control session is implemented on both platforms; it does not expose a filesystem. The host explicitly selects v2 through the accessory version string on a fresh connection, and the operator must ensure the installed Android app supports it. V2 control-session checks have passed on the simulator and a Motorola phone; see [the protocol specification](../protocol/PROTOCOL.md).
