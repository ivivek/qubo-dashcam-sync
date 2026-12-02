#!/usr/bin/env bash
# Pair the phone app with the Pi's upload receiver without typing: reads the pairing info on the
# Pi over ssh and hands it to the app over adb. Debug builds only (phone connected over adb).
# The token is never printed.
#   bash tools/pair-phone.sh pi@pi-host              # current token
#   bash tools/pair-phone.sh pi@pi-host new-token    # replace the token first (asks for sudo on the Pi)
# Code folder on the Pi: DASHCAM_DIR (default dev/dashcam, relative to the Pi user's home).
set -euo pipefail
HOST="${1:?usage: bash tools/pair-phone.sh user@pi-host [new-token]}"
DIR="${DASHCAM_DIR:-dev/dashcam}"

if [ "${2:-}" = new-token ]; then
  echo "== new token on the Pi (restarts dashcam-receiver)"
  ssh -t "$HOST" sudo bash "$DIR/install-pi.sh" receiver new-token > /dev/null
fi

INFO="$(ssh "$HOST" python3 "$DIR/receiver.py" --setup)"
URL="$(sed -n 's/^ *URL: *//p' <<< "$INFO")"
TOKEN="$(sed -n 's/^ *Token: *//p' <<< "$INFO")"
PIN="$(sed -n 's/^ *Fingerprint: *//p' <<< "$INFO")"
[ -n "$URL" ] && [ -n "$TOKEN" ] && [ -n "$PIN" ] || { echo "couldn't read the pairing info from the Pi"; exit 1; }

adb shell "am start -n io.github.ivivek.dashcamsync/.TapActivity --es upload '$URL $TOKEN $PIN'" > /dev/null
echo "phone paired with $URL - check Settings > Upload to Pi > Test connection"
