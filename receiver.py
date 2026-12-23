#!/usr/bin/env python3
"""Upload receiver on the Pi: the Android app pushes its synced files here over Tailscale.

    python3 receiver.py              # serve (systemd: dashcam-receiver.service, User=pi)
    python3 receiver.py --setup      # create the TLS certificate and token if missing,
                                     # then print the pairing info for the app
    python3 receiver.py --new-token  # replace the token (re-pair the app afterwards)

HTTPS with a self-signed certificate (the app pins its SHA-256 fingerprint) and a
bearer token. Binds only to the Pi's Tailscale address. Upload-only:
    GET /ping                -> ok (tests the token)
    PUT /upload/<relpath>    -> stores the body at DEST/<relpath>
Only GPS files and photos on a fixed path whitelist; photos are write-once and GPS
files may only grow (append-only). See DESIGN.md 2.5.

Config: dashcam.conf next to this script (RECEIVER_CONF=path overrides).
Logs only counts and status - never paths, dates, GPS values or the token.
"""
import hashlib
import hmac
import ipaddress
import json
import os
import re
import secrets
import shutil
import ssl
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import trips

HERE = os.path.dirname(os.path.abspath(__file__))
CONF_PATH = os.environ.get("RECEIVER_CONF") or os.path.join(HERE, "dashcam.conf")
sys.stdout.reconfigure(line_buffering=True)


def load_conf():
    conf = {
        "DEST": os.path.join(HERE, "footage"),
        "RECEIVER_TOKEN": "",
        "RECEIVER_PORT": "8443",
        "RECEIVER_BIND": "",           # "" = the Pi's Tailscale IPv4 (`tailscale ip -4`)
        "RECEIVER_DIR": os.path.join(HERE, "receiver"),   # cert, key, Telegram queue
        "RECEIVER_QUIET": "30",        # s without uploads that ends a batch (GPX + Telegram)
        "RECEIVER_MIN_FREE_MB": "1024",
        "TELEGRAM_TOKEN": "", "TELEGRAM_CHAT_ID": "",
    }
    if os.path.exists(CONF_PATH):
        for line in open(CONF_PATH):
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                conf[k.strip()] = v.strip().strip('"').strip("'")
    return conf


C = load_conf()
DEST = C["DEST"]
RDIR = C["RECEIVER_DIR"]
CERT = os.path.join(RDIR, "cert.pem")
KEY = os.path.join(RDIR, "key.pem")
PENDING = os.path.join(RDIR, "pending_telegram.json")
MAX_BYTES = 2 * 1024 * 1024
MIN_FREE = int(C["RECEIVER_MIN_FREE_MB"]) * 1024 * 1024
QUIET = float(C["RECEIVER_QUIET"])
TAILNET = ipaddress.ip_network("100.64.0.0/10")

_DEV = r"[0-9A-F]{2}(?:_[0-9A-F]{2}){5}"
_DAY = r"\d{2}-[A-Z][a-z]{2}-\d{4}"
GPS_PATH = re.compile(rf"{_DEV}/Recordings/{_DAY}/GPS/G_\d{{1,20}}\.gps")
PHOTO_PATH = re.compile(rf"{_DEV}/(?:Timelapse/{_DAY}/DRIVE_MODE/\d{{1,6}}/timelapse_\d{{1,20}}"
                        rf"|Images/{_DAY}/EVENT_\d{{14}})\.jpeg")
POINT = re.compile(rb"^T-?\d+.*\n", re.M)      # one complete GPS line (counted, never parsed)


def log(*a):
    print(time.strftime("%H:%M:%S"), *a)


def fingerprint():
    der = ssl.PEM_cert_to_DER_cert(open(CERT).read())
    h = hashlib.sha256(der).hexdigest().upper()
    return ":".join(h[i:i + 2] for i in range(0, len(h), 2))


# ------------------------------------------------------------------ setup
def set_conf_value(key, value):
    lines = open(CONF_PATH).read().splitlines() if os.path.exists(CONF_PATH) else []
    out, done = [], False
    for line in lines:
        if line.split("=", 1)[0].strip() == key:
            out.append(f"{key}={value}")
            done = True
        else:
            out.append(line)
    if not done:
        out.append(f"{key}={value}")
    fd = os.open(CONF_PATH, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write("\n".join(out) + "\n")
    os.chmod(CONF_PATH, 0o600)


def setup(new_token=False):
    os.makedirs(RDIR, exist_ok=True)
    os.chmod(RDIR, 0o700)
    if not (os.path.exists(CERT) and os.path.exists(KEY)):
        r = subprocess.run(["openssl", "req", "-x509", "-newkey", "ec",
                            "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                            "-keyout", KEY, "-out", CERT, "-days", "3650",
                            "-subj", "/CN=dashcam-receiver"], capture_output=True, text=True)
        if r.returncode:
            sys.exit("openssl failed: " + r.stderr.strip()[-300:])
        print("created TLS certificate")
    os.chmod(KEY, 0o600)
    token = C["RECEIVER_TOKEN"]
    if new_token or not token:
        token = secrets.token_urlsafe(32)
        set_conf_value("RECEIVER_TOKEN", token)
        print("created a new token" + (" - re-pair the app" if new_token else ""))
    host = C["RECEIVER_BIND"] or tailscale_ip() or "<tailscale-ip>"
    print("\nPair the app (Settings -> Upload):")
    print(f"  URL:         https://{host}:{C['RECEIVER_PORT']}")
    print(f"  Token:       {token}")
    print(f"  Fingerprint: {fingerprint()}")


# ------------------------------------------------------------------ batch summary
class Batch:
    """Counts of one upload burst; reported once no upload arrived for QUIET s."""

    KEYS = ("gps_new", "gps_grown", "points", "km", "photos", "same", "conflict", "rejected")

    def __init__(self):
        self.lock = threading.Lock()
        self.reset()

    def reset(self):
        self.n = dict.fromkeys(self.KEYS, 0)
        self.n["gps_paths"] = {}             # GPS file stored or grown -> bytes it had before: trip count
        self.last = 0.0

    def add(self, gps_path=None, gps_old=0, **kw):
        with self.lock:
            for k, v in kw.items():
                self.n[k] += v
            if gps_path:
                paths = self.n["gps_paths"]
                paths[gps_path] = min(paths.get(gps_path, gps_old), gps_old)
            self.last = time.time()

    def take_if_quiet(self):
        with self.lock:
            if not self.last or time.time() - self.last < QUIET:
                return None
            n = self.n
            self.reset()
            return n


BATCH = Batch()


def rebuild_gpx():
    t0 = time.time()
    try:
        r = subprocess.run([sys.executable, os.path.join(HERE, "sync.py"), "--gpx-only"],
                           env={**os.environ, "DASHCAM_DEST": DEST},
                           capture_output=True, text=True, timeout=600)
        ok = r.returncode == 0               # output names days: not logged
    except Exception:
        ok = False
    return f"gpx {'rebuilt' if ok else 'FAILED'} ({time.time() - t0:.1f} s)"


def finish(n):
    gps = n["gps_new"] + n["gps_grown"]
    gpx = rebuild_gpx() if gps else "gpx unchanged"
    try:
        n_trips = trips.count(n["gps_paths"])
    except Exception as e:
        n_trips = 0
        log(f"trips failed: {type(e).__name__}")
    log(f"batch: gps {n['gps_new']} new, {n['gps_grown']} grown, +{n['points']} pts, "
        f"{n_trips} trips {n['km']:.1f} km; "
        f"photos {n['photos']}; same {n['same']}; conflict {n['conflict']}; "
        f"rejected {n['rejected']}; {gpx}")
    # Same layout as car_watch.py's "Dashcam sync done" message.
    lines = []
    if gps:
        files = []
        if n["gps_new"]:
            files.append(f"+{n['gps_new']} file{'' if n['gps_new'] == 1 else 's'}")
        if n["gps_grown"]:
            files.append(f"{n['gps_grown']} grown")
        files = ", ".join(files)
        lines.append(f"📍 GPS: {trips.text(n_trips, n['km'])} ({files})" if n_trips else f"📍 GPS: {files}")
    if n["photos"]:
        lines.append(f"🖼 Photos: +{n['photos']}")
    warn = []
    if n["conflict"]:
        warn.append(f"{n['conflict']} conflicting files kept as is")
    if n["rejected"]:
        warn.append(f"{n['rejected']} rejected requests")
    if "FAILED" in gpx:
        warn.append("GPX rebuild failed")
    if lines or warn:
        lines += [f"⚠️ {w}" for w in warn]
        queue_message(f"🚗 Dashcam sync done via phone ({time.strftime('%H:%M')})\n" + "\n".join(lines))


def batch_loop():
    while True:
        time.sleep(1)
        n = BATCH.take_if_quiet()
        if n:
            try:
                finish(n)
            except Exception as e:
                log(f"batch error: {type(e).__name__}")


# ------------------------------------------------------------------ Telegram
# Same idea as car_watch.py: a persistent queue, sent by a background thread and
# retried while offline. Separate file, since this service runs as pi, not root.
_q_lock = threading.Lock()
_wake = threading.Event()


def _load_q():
    try:
        return json.load(open(PENDING))
    except Exception:
        return []


def _save_q(q):
    with open(PENDING + ".tmp", "w") as f:
        json.dump(q, f)
    os.replace(PENDING + ".tmp", PENDING)


def queue_message(text):
    if not (C["TELEGRAM_TOKEN"] and C["TELEGRAM_CHAT_ID"]):
        return
    with _q_lock:
        q = _load_q()
        q.append({"id": time.time_ns(), "text": text})
        _save_q(q)
    _wake.set()


def flush_telegram():
    while True:
        with _q_lock:
            q = _load_q()
        if not q:
            return
        msg = q[0]
        url = f"https://api.telegram.org/bot{C['TELEGRAM_TOKEN']}/sendMessage"
        data = urllib.parse.urlencode({"chat_id": C["TELEGRAM_CHAT_ID"], "text": msg["text"]})
        try:
            urllib.request.urlopen(url, data=data.encode(), timeout=20).read()
        except Exception as e:
            log(f"telegram send failed, {len(q)} queued (will retry): {type(e).__name__}")
            return
        with _q_lock:
            _save_q([m for m in _load_q() if m["id"] != msg["id"]])


def sender_loop():
    while True:
        _wake.wait(60)
        _wake.clear()
        try:
            flush_telegram()
        except Exception as e:
            log(f"sender error: {type(e).__name__}")


# ------------------------------------------------------------------ storage
_write_lock = threading.Lock()


def resolve(rel):
    """DEST path for a whitelisted relpath, or None."""
    kind = "gps" if GPS_PATH.fullmatch(rel) else "photo" if PHOTO_PATH.fullmatch(rel) else None
    if not kind:
        return None, None
    root = os.path.realpath(DEST)
    path = os.path.realpath(os.path.join(root, rel))
    if not path.startswith(root + os.sep):
        return None, None
    return kind, path


def write_atomic(path, body):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    part = path + ".rcv.part"
    with open(part, "wb") as f:
        f.write(body)
        f.flush()
        os.fsync(f.fileno())
    os.replace(part, path)


def store(kind, path, body):
    """-> (status, message). Photos write-once; GPS files may only grow."""
    with _write_lock:
        try:
            old = open(path, "rb").read()
        except FileNotFoundError:
            old = None
        if old == body:
            BATCH.add(same=1)
            return 200, "already stored"
        if old is not None:
            if kind == "gps" and body.startswith(old):
                write_atomic(path, body)
                BATCH.add(gps_path=path, gps_old=len(old), gps_grown=1, points=len(POINT.findall(body)) - len(POINT.findall(old)),
                          km=max(0.0, trips.km(body) - trips.km(old)))
                return 201, "grown"
            if kind == "gps" and old.startswith(body):
                BATCH.add(same=1)              # the Pi already has more of this open file
                return 200, "already stored (longer)"
            BATCH.add(conflict=1)
            return 409, "different file already stored"
        write_atomic(path, body)
        if kind == "gps":
            BATCH.add(gps_path=path, gps_new=1, points=len(POINT.findall(body)), km=trips.km(body))
        else:
            BATCH.add(photos=1)
        return 201, "stored"


# ------------------------------------------------------------------ HTTP
class Handler(BaseHTTPRequestHandler):
    server_version = "dashcam-receiver"
    sys_version = ""
    protocol_version = "HTTP/1.1"
    timeout = 60

    def setup(self):
        self.request.settimeout(self.timeout)
        self.request.do_handshake()          # here, in the worker thread, not in accept()
        super().setup()

    def log_message(self, *a):               # default logs paths (dates): silenced
        pass

    def reply(self, code, text, close=False):
        body = (text + "\n").encode()
        self.send_response(code)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(body)))
        if close:                            # request body left unread: drop the connection
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        self.wfile.write(body)

    def authed(self, close=False):
        got = self.headers.get("Authorization", "").encode()
        if hmac.compare_digest(got, f"Bearer {C['RECEIVER_TOKEN']}".encode()):
            return True
        BATCH.add(rejected=1)
        self.reply(401, "unauthorized", close)
        return False

    def do_GET(self):
        if not self.authed():
            return
        if self.path == "/ping":
            self.reply(200, "ok")
        else:
            self.reply(404, "not found")

    def do_PUT(self):
        if not self.authed(close=True):
            return
        rel = self.path[len("/upload/"):] if self.path.startswith("/upload/") else ""
        kind, path = resolve(rel)
        if not kind:
            BATCH.add(rejected=1)
            return self.reply(400, "path not allowed", close=True)
        want = self.headers.get("X-Sha256", "").lower()
        if not re.fullmatch(r"[0-9a-f]{64}", want):
            BATCH.add(rejected=1)
            return self.reply(400, "missing X-Sha256", close=True)
        try:
            length = int(self.headers["Content-Length"])
        except (TypeError, ValueError):
            return self.reply(411, "Content-Length required", close=True)
        if length < 0 or length > MAX_BYTES:
            return self.reply(413, "too large", close=True)
        if shutil.disk_usage(DEST).free - length < MIN_FREE:
            return self.reply(507, "disk nearly full", close=True)
        body = self.rfile.read(length)
        if len(body) != length:
            return self.reply(400, "short body", close=True)
        if not hmac.compare_digest(hashlib.sha256(body).hexdigest(), want):
            BATCH.add(rejected=1)
            return self.reply(400, "hash mismatch")
        code, text = store(kind, path, body)
        self.reply(code, text)


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 16

    def handle_error(self, request, client_address):
        log(f"connection error: {type(sys.exc_info()[1]).__name__}")   # no traceback, no paths


def tailscale_ip():
    try:
        r = subprocess.run(["tailscale", "ip", "-4"], capture_output=True, text=True, timeout=10)
        ip = r.stdout.split()[0] if r.returncode == 0 and r.stdout.split() else ""
        return ip if ip and ipaddress.ip_address(ip) in TAILNET else ""
    except Exception:
        return ""


def bind_address():
    if C["RECEIVER_BIND"]:
        addr = ipaddress.ip_address(C["RECEIVER_BIND"])   # tests: 127.0.0.1
        if not (addr in TAILNET or addr.is_loopback):
            sys.exit("RECEIVER_BIND must be a Tailscale (100.64.0.0/10) or loopback address")
        return str(addr)
    waited = False
    while True:
        ip = tailscale_ip()
        if ip:
            return ip
        if not waited:
            log("waiting for Tailscale...")
            waited = True
        time.sleep(10)


def main():
    if "--setup" in sys.argv or "--new-token" in sys.argv:
        return setup(new_token="--new-token" in sys.argv)
    if len(C["RECEIVER_TOKEN"]) < 32:
        sys.exit("RECEIVER_TOKEN missing or too short: run `python3 receiver.py --setup`")
    if not (os.path.exists(CERT) and os.path.exists(KEY)):
        sys.exit("no TLS certificate: run `python3 receiver.py --setup`")
    os.makedirs(DEST, exist_ok=True)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(CERT, KEY)
    host = bind_address()
    srv = Server((host, int(C["RECEIVER_PORT"])), Handler)
    srv.socket = ctx.wrap_socket(srv.socket, server_side=True, do_handshake_on_connect=False)
    threading.Thread(target=batch_loop, daemon=True).start()
    if C["TELEGRAM_TOKEN"] and C["TELEGRAM_CHAT_ID"]:
        threading.Thread(target=sender_loop, daemon=True).start()
        _wake.set()                          # send anything queued before a restart
    log(f"receiver listening on port {C['RECEIVER_PORT']} "
        f"({'Tailscale' if ipaddress.ip_address(host) in TAILNET else 'loopback'})")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
