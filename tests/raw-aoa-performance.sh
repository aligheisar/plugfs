#!/usr/bin/env bash
# Run with the debug APK installed and the phone outside accessory mode.
set -euo pipefail

device=${1:?usage: raw-aoa-performance.sh BUS-PORTS [--sustained]}
mode=${2:-}
if [[ -n "$mode" && "$mode" != --sustained ]]; then
    echo "expected --sustained" >&2
    exit 2
fi
root=$(cd "$(dirname "$0")/.." && pwd)
cli=${PLUGFS_BIN:-"$root/linux/target/release/plugfs"}
profiles=(
    64:0:16384:0 0:64:16384:0 64:64:16384:0
    64:0:4095:0 0:64:4095:0 64:0:8191:0 0:64:8191:0
    0:64:16384:1 0:64:16384:2 0:64:16384:4 0:64:16384:8 0:64:16384:16
    64:0:16384:1 64:0:16384:2 64:0:16384:4 64:0:16384:8 64:0:16384:16
    64:0:65536:0 64:0:262144:0
    0:0:16384:0
)
if [[ "$mode" == --sustained ]]; then
    profiles+=(256:0:16384:0 0:256:16384:4 1024:0:16384:0 0:1024:16384:4)
fi
args=()
for profile in "${profiles[@]}"; do
    args+=(--profile "$profile")
done
exec "$cli" raw-bench --device "$device" "${args[@]}"
