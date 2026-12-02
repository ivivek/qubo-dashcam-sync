#!/usr/bin/env bash
# Pair a debug build on the phone (adb) with tools/devreceiver.py. Needs:
#   python3 tools/devreceiver.py 18443 &   and   adb reverse tcp:18443 tcp:18443
set -euo pipefail
. "$(dirname "$0")/../receiver-dev/pairing.env"
adb shell "am start -n io.github.ivivek.dashcamsync/.TapActivity --es upload '$RECEIVER_URL $RECEIVER_TOKEN $RECEIVER_PIN'"
