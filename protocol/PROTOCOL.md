# PlugFS accessory protocol (initial)

## AOA identity

The host initiates Android Open Accessory negotiation using control requests `GET_PROTOCOL` (vendor request 51), then `SEND_STRING` (52) for string indexes 0 through 5, and `START` (53). PlugFS identifies as:

| Index | Value |
|---|---|
| 0 manufacturer | PlugFS |
| 1 model | PlugFS Host |
| 2 description | PlugFS USB filesystem link |
| 3 version | 1 |
| 4 URI | https://plugfs.dev |
| 5 serial | plugfs-1 |

The AOA protocol version must be at least 1. After START, the device disconnects and re-enumerates in accessory mode (Google VID `0x18d1`; accessory PID commonly `0x2d00`, accessory+ADB `0x2d01`). Hosts should wait for re-enumeration rather than assuming the original handle remains valid. Android's accessory filter advertises matching manufacturer/model strings.

## Framing

Accessory bulk streams carry records as a 4-byte unsigned big-endian payload length followed by exactly that many bytes. Maximum payload is 4096 bytes; zero length and larger frames are invalid. Data frames are binary unless a command explicitly defines UTF-8 text.

## Echo

A client sends the bytes `PING` in a single frame; the peer returns the same framed payload.

## Downloads upload

The host starts one file upload with a single metadata frame:

| Offset | Size | Value |
|---|---:|---|
| 0 | 4 | ASCII `PUT1` |
| 4 | 8 | File size, unsigned big-endian |
| 12 | 2 | Filename byte length, unsigned big-endian |
| 14 | variable | UTF-8 basename (1–255 bytes) |

The phone replies with UTF-8 `READY` or `ERR\t<message>`. After `READY`, the host sends file bytes in one or more binary frames, each at most 4096 bytes, then sends UTF-8 `DONE`. The phone writes only a plain filename into `Downloads/PlugFS` through Android MediaStore and replies `OK\t<size>` after publishing the complete file. An error reply starts with `ERR\t`. A disconnect or invalid transfer removes any pending partial file. This command is a narrow file-copy smoke test, not a general filesystem API.

## Versioning

The AOA identity version string and initial PlugFS protocol version are `1`. Future incompatible framing changes must increment the protocol major version and update both implementations. AOA transport version and PlugFS framing version are separate concepts; do not infer framing compatibility from AOA's GET_PROTOCOL value.
