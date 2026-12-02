#!/usr/bin/env bash
# Install the dashcam garage watcher on a Raspberry Pi.
# Usage (on the Pi, inside the copied dashcam folder):
#   sudo bash install-pi.sh                     # garage watcher (dashcam-watch)
#   sudo bash install-pi.sh receiver            # upload receiver for the phone app (needs Tailscale)
#   sudo bash install-pi.sh receiver new-token  # same, with a new token (re-pair the app)
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"

[ "$(id -u)" -eq 0 ] || { echo "run with sudo"; exit 1; }

if [ "${1:-}" = receiver ]; then
  USER_NAME="${SUDO_USER:-}"
  [ -n "$USER_NAME" ] && [ "$USER_NAME" != root ] || { echo "run as your normal user with sudo"; exit 1; }
  command -v python3 >/dev/null || { echo "python3 missing"; exit 1; }
  command -v openssl >/dev/null || { echo "openssl missing: sudo apt install openssl"; exit 1; }
  command -v tailscale >/dev/null || { echo "Tailscale missing: see https://tailscale.com/download/linux"; exit 1; }
  [ -f "$DIR/dashcam.conf" ] || { echo "no dashcam.conf: run 'sudo bash install-pi.sh' first, or copy dashcam.conf.example"; exit 1; }
  tailscale ip -4 >/dev/null 2>&1 || echo "WARNING: Tailscale is not up yet - the receiver waits for it ('sudo tailscale up')"
  chmod 600 "$DIR/dashcam.conf"
  chown "$USER_NAME:" "$DIR/dashcam.conf"

  DEST="$(sed -n 's/^DEST=//p' "$DIR/dashcam.conf" | tail -1 | tr -d "\"'")"
  DEST="${DEST:-$DIR/footage}"
  mkdir -p "$DEST"
  chown "$USER_NAME:" "$DEST"
  grep -q '^DEST_OWNER=.' "$DIR/dashcam.conf" ||
    echo "WARNING: set DEST_OWNER=$USER_NAME:$USER_NAME in dashcam.conf, so folders the watcher (root) creates stay writable"

  echo "== certificate and token"
  if [ "${2:-}" = new-token ]; then MODE=--new-token; else MODE=--setup; fi
  sudo -u "$USER_NAME" python3 "$DIR/receiver.py" "$MODE"

  echo "== installing service"
  sed -e "s#__DIR__#$DIR#g" -e "s#__USER__#$USER_NAME#g" "$DIR/dashcam-receiver.service" \
    > /etc/systemd/system/dashcam-receiver.service
  systemctl daemon-reload
  systemctl enable dashcam-receiver.service
  systemctl restart dashcam-receiver.service
  sleep 2
  systemctl --no-pager --lines=5 status dashcam-receiver.service || true
  echo
  echo "Enter the URL, token and fingerprint above in the app (Settings -> Upload)."
  echo "Keep the token private. Logs: journalctl -u dashcam-receiver -f"
  exit 0
fi

echo "== checks"
command -v nmcli >/dev/null || { echo "nmcli missing. Enable NetworkManager: sudo raspi-config -> Advanced -> Network Config -> NetworkManager"; exit 1; }
systemctl is-active --quiet NetworkManager || { echo "NetworkManager not running (see above)"; exit 1; }
command -v python3 >/dev/null || { echo "python3 missing"; exit 1; }
for f in car_watch.py sync.py dashcam-watch.service dashcam.conf.example; do
  [ -f "$DIR/$f" ] || { echo "missing $f in $DIR"; exit 1; }
done
nmcli -t -f DEVICE,TYPE,STATE dev | grep ':wifi:' || { echo "no Wi-Fi adapter found"; exit 1; }
if ip -4 route | grep -q '^192\.168\.1\.0/24'; then
  echo "WARNING: your home LAN uses 192.168.1.0/24 - same subnet as the camera. Sync may fail."
fi

if [ ! -f "$DIR/dashcam.conf" ]; then
  cp "$DIR/dashcam.conf.example" "$DIR/dashcam.conf"
  chmod 600 "$DIR/dashcam.conf"
  [ -n "${SUDO_USER:-}" ] && chown "$SUDO_USER:" "$DIR/dashcam.conf"   # editable without sudo
  echo "== created $DIR/dashcam.conf - edit it (password, Telegram, CAM_IFACE, DEST), then re-run this script"
  exit 0
fi
chmod 600 "$DIR/dashcam.conf"
[ -n "${SUDO_USER:-}" ] && chown "$SUDO_USER:" "$DIR/dashcam.conf"

echo "== installing service"
sed "s#__DIR__#$DIR#g" "$DIR/dashcam-watch.service" > /etc/systemd/system/dashcam-watch.service
systemctl daemon-reload
systemctl enable --now dashcam-watch.service
sleep 2
systemctl --no-pager --lines=5 status dashcam-watch.service || true
echo
echo "Logs:            journalctl -u dashcam-watch -f"
echo "Test Telegram:   sudo python3 $DIR/car_watch.py --test-telegram"
