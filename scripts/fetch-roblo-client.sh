#!/bin/bash
# The Roblosats client of the ROBLO tab into roblo-bin/, checked against the pin of the Kilowallet
# submodule (kilowallet/roblo-client/CLIENT, the app's own).
#   scripts/fetch-roblo-client.sh <zip>   a zip already built (by the app's build or another checkout)
#   scripts/fetch-roblo-client.sh         builds it from the pinned Roblosats commit (git, node 24, npm ci),
#                                         as the desktop workflow does; the result must match the pin byte for byte
set -euo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
PIN=$HERE/kilowallet/roblo-client/CLIENT
val() { grep "^$1=" "$PIN" | cut -d= -f2-; }
FILE=$(val file); SHA=$(val sha256)
mkdir -p "$HERE/roblo-bin"
if [ $# -ge 1 ]; then
  cp "$1" "$HERE/roblo-bin/$FILE"
else
  W=$(mktemp -d)
  git clone -q --filter=blob:none --branch "$(val branch)" "$(val repo)" "$W/roblosats"
  git -C "$W/roblosats" checkout -q "$(val commit)"
  (cd "$W/roblosats/frontend" && npm ci --no-audit --no-fund)
  bash "$W/roblosats/scripts/kilowallet-client.sh" "$(val tag)" "$HERE/roblo-bin"
  rm -rf "$W"
fi
echo "$SHA  $HERE/roblo-bin/$FILE" | sha256sum -c -
