#!/usr/bin/env python3
"""Tests for receiver.py: a local receiver with a throwaway certificate and token.

    python3 tools/test_receiver.py

Everything happens in a temp folder (synthetic GPS lines with made-up coordinates,
fake JPEG bytes). Uses port 18443 on 127.0.0.1. Prints only pass/fail lines.
"""
import hashlib
import http.client
import os
import re
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import warnings

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RECEIVER = os.path.join(HERE, "receiver.py")
PORT = 18443
TMP = tempfile.mkdtemp(prefix="receiver-test-")
DEST = os.path.join(TMP, "footage")
CONF = os.path.join(TMP, "dashcam.conf")
LOG = os.path.join(TMP, "receiver.log")
ENV = {**os.environ, "RECEIVER_CONF": CONF}
FAILS = []

DEV = "AA_BB_CC_DD_EE_FF"
DAY = "01-Jan-2026"
GPS_REL = f"{DEV}/Recordings/{DAY}/GPS/G_1767261600000.gps"
TL_REL = f"{DEV}/Timelapse/{DAY}/DRIVE_MODE/1/timelapse_1767261600000.jpeg"
EV_REL = f"{DEV}/Images/{DAY}/EVENT_01012026100000.jpeg"
EV2_REL = f"{DEV}/Images/{DAY}/EVENT_01012026100500.jpeg"


def gps(n, t0=1767261600):
    """n fake points (made-up coordinates near 1N 1E, like tools/mockcam.py)."""
    return "".join(f"T-{(t0 + 2 * k) * 1000}\tLT-N{1 + k * 1e-4:.6f}\tLG-E{1 + k * 1e-4:.6f}"
                   f"\tS-30\tpDS-{k * 0.016:.3f}\tAlt-10\n" for k in range(n)).encode()


JPEG = b"\xff\xd8TEST" + b"\0" * 5000 + b"\xff\xd9"


def check(name, ok):
    print(("ok   " if ok else "FAIL ") + name)
    if not ok:
        FAILS.append(name)


def write_conf(**extra):
    conf = {"DEST": DEST, "RECEIVER_DIR": os.path.join(TMP, "rcv"),
            "RECEIVER_BIND": "127.0.0.1", "RECEIVER_PORT": str(PORT), "RECEIVER_QUIET": "1"}
    old = {}
    if os.path.exists(CONF):                       # keep the token written by --setup
        for line in open(CONF):
            if "=" in line:
                k, v = line.strip().split("=", 1)
                old[k] = v
    conf = {**old, **conf, **extra}
    with open(CONF, "w") as f:
        f.write("".join(f"{k}={v}\n" for k, v in conf.items()))
    return conf


def token():
    for line in open(CONF):
        if line.startswith("RECEIVER_TOKEN="):
            return line.strip().split("=", 1)[1]
    return ""


def pinned():
    der = ssl.PEM_cert_to_DER_cert(open(os.path.join(TMP, "rcv", "cert.pem")).read())
    return hashlib.sha256(der).digest()


def request(method, path, body=None, tok=None, sha=None, headers_only_length=None):
    """-> (status, text). Verifies the server certificate by its pinned fingerprint."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE                # the pin below replaces CA + hostname checks
    conn = http.client.HTTPSConnection("127.0.0.1", PORT, context=ctx, timeout=10)
    conn.connect()
    if hashlib.sha256(conn.sock.getpeercert(binary_form=True)).digest() != PIN:
        raise SystemExit("certificate pin mismatch")
    conn.putrequest(method, path, skip_accept_encoding=True)
    if tok is not None:
        conn.putheader("Authorization", f"Bearer {tok}")
    if body is not None:
        conn.putheader("X-Sha256", sha if sha is not None else hashlib.sha256(body).hexdigest())
    length = headers_only_length if headers_only_length is not None else len(body or b"")
    if method == "PUT":
        conn.putheader("Content-Length", str(length))
    conn.endheaders()
    if body is not None and headers_only_length is None:
        conn.send(body)
    r = conn.getresponse()
    text = r.read().decode().strip()
    conn.close()
    return r.status, text


def put(rel, body, **kw):
    return request("PUT", "/upload/" + rel, body, tok=kw.pop("tok", TOKEN), **kw)


def start():
    log = open(LOG, "a")
    p = subprocess.Popen([sys.executable, RECEIVER], env=ENV, stdout=log, stderr=subprocess.STDOUT)
    for _ in range(50):
        try:
            socket.create_connection(("127.0.0.1", PORT), timeout=0.2).close()
            return p
        except OSError:
            if p.poll() is not None:
                break
            time.sleep(0.1)
    raise SystemExit("receiver did not start:\n" + open(LOG).read()[-2000:])


def stop(p):
    p.terminate()
    p.wait(5)


def stored(rel):
    try:
        return open(os.path.join(DEST, rel), "rb").read()
    except FileNotFoundError:
        return None


def files_under(root):
    return sorted(os.path.relpath(os.path.join(dp, f), root)
                  for dp, _, fs in os.walk(root) for f in fs)


# ------------------------------------------------------------------ setup
write_conf()
r = subprocess.run([sys.executable, RECEIVER, "--setup"], env=ENV, capture_output=True, text=True)
check("--setup creates cert and token", r.returncode == 0 and len(token()) >= 32
      and os.path.exists(os.path.join(TMP, "rcv", "key.pem")))
check("key file is mode 600", os.stat(os.path.join(TMP, "rcv", "key.pem")).st_mode & 0o777 == 0o600)
TOKEN, PIN = token(), pinned()
r = subprocess.run(["openssl", "x509", "-in", os.path.join(TMP, "rcv", "cert.pem"), "-noout", "-text"],
                   capture_output=True, text=True)
check("certificate is ECDSA P-256", "prime256v1" in r.stdout or "P-256" in r.stdout)

p = start()
try:
    # ---- auth and endpoints
    check("ping with token -> 200 ok", request("GET", "/ping", tok=TOKEN) == (200, "ok"))
    check("ping without token -> 401", request("GET", "/ping")[0] == 401)
    check("ping with wrong token -> 401", request("GET", "/ping", tok="x" * 43)[0] == 401)
    check("no download: GET of an uploaded path -> 404",
          request("GET", "/upload/" + GPS_REL, tok=TOKEN)[0] == 404)
    check("DELETE not supported", request("DELETE", "/upload/" + GPS_REL, tok=TOKEN)[0] in (405, 501))
    check("PUT with wrong token -> 401, nothing written",
          put(GPS_REL, gps(10), tok="wrong")[0] == 401 and stored(GPS_REL) is None)

    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname, ctx.verify_mode = False, ssl.CERT_NONE
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", DeprecationWarning)
        ctx.maximum_version = ssl.TLSVersion.TLSv1_1
    try:
        with socket.create_connection(("127.0.0.1", PORT), timeout=5) as s:
            ctx.wrap_socket(s).close()
        old_tls = True
    except (ssl.SSLError, OSError):
        old_tls = False
    check("TLS 1.1 refused", not old_tls)

    # ---- GPS: append-only
    check("GPS new -> 201", put(GPS_REL, gps(100))[0] == 201 and stored(GPS_REL) == gps(100))
    check("GPS same -> 200", put(GPS_REL, gps(100))[0] == 200)
    check("GPS grown -> 201", put(GPS_REL, gps(150))[0] == 201 and stored(GPS_REL) == gps(150))
    check("GPS older (prefix of stored) -> 200, kept",
          put(GPS_REL, gps(120))[0] == 200 and stored(GPS_REL) == gps(150))
    check("GPS not an extension -> 409, kept",
          put(GPS_REL, gps(160, t0=1767265200))[0] == 409 and stored(GPS_REL) == gps(150))
    check("GPS empty body -> 200 (Pi has more), kept",
          put(GPS_REL, b"")[0] == 200 and stored(GPS_REL) == gps(150))
    half = gps(152)[:len(gps(150)) + 7]            # open file ending mid-line ...
    check("GPS grown to a partial last line -> 201", put(GPS_REL, half)[0] == 201)
    check("GPS partial line completed -> 201",     # ... then completed: +2 points
          put(GPS_REL, gps(152))[0] == 201 and stored(GPS_REL) == gps(152))

    # ---- photos: write-once
    check("timelapse new -> 201", put(TL_REL, JPEG)[0] == 201)
    check("timelapse same -> 200", put(TL_REL, JPEG)[0] == 200)
    check("timelapse different -> 409, kept",
          put(TL_REL, JPEG + b"x")[0] == 409 and stored(TL_REL) == JPEG)
    check("event photo new -> 201", put(EV_REL, JPEG)[0] == 201)

    # ---- whitelist and traversal
    bad = [
        "../escape.gps",
        f"{DEV}/Recordings/{DAY}/GPS/../../../../escape.gps",
        f"{DEV}/Recordings/{DAY}/GPS/%2e%2e/G_1.gps",
        f"{DEV.lower()}/Recordings/{DAY}/GPS/G_1.gps",
        f"/{DEV}/Recordings/{DAY}/GPS/G_1.gps",
        f"{DEV}/Recordings/{DAY}/GPS/G_1.gpx",
        f"{DEV}/Recordings/{DAY}/VIDEO_01012026100000_1767261600000.mp4",
        f"{DEV}/Recordings/{DAY}/GPS/G_1.gps?x=1",
        f"{DEV}/Images/{DAY}/EVENT_1.jpeg",
        ".sync_state.json",
        "gpx/x.gpx",
    ]
    codes = [put(rel, b"data")[0] for rel in bad]
    check(f"{len(bad)} non-whitelisted paths -> 400", all(c == 400 for c in codes))
    outside = [f for f in files_under(TMP) if not f.startswith(("footage", "rcv", "dashcam.conf",
                                                                 "receiver.log"))]
    check("nothing written outside DEST", not outside)

    # ---- integrity and limits
    check("hash mismatch -> 400, nothing written",
          put(EV2_REL, JPEG, sha="0" * 64)[0] == 400 and stored(EV2_REL) is None)
    check("missing hash -> 400", request("PUT", "/upload/" + EV2_REL, None, tok=TOKEN)[0] == 400)
    check("too large -> 413",
          put(EV2_REL, b"", headers_only_length=2 * 1024 * 1024 + 1)[0] == 413)
    check("no .part files left", not [f for f in files_under(DEST) if f.endswith(".part")])

    # ---- batch summary
    time.sleep(4)                                  # RECEIVER_QUIET=1, then GPX rebuild
    log = open(LOG).read()
    m = re.findall(r"batch: .*", log)
    check("one batch line", len(m) == 1)
    line = m[0] if m else ""
    check("batch counts: GPS 1 new + 3 grown, 2 photos, 2 conflicts",
          "gps 1 new, 3 grown" in line and "photos 2;" in line and "conflict 2;" in line
          and "gpx rebuilt" in line)
    check("batch counts complete GPS lines only (+152 pts)", "+152 pts" in line)
    check("batch counts 1 trip, 2.4 km (one file grown to 152 points)", "1 trips 2.4 km" in line)
    check("batch counts rejected requests", re.search(r"rejected (\d+)", line)
          and int(re.search(r"rejected (\d+)", line).group(1)) == 3 + len(bad) + 2)        # 3 bad tokens, bad paths, 2 hash failures
    check("GPX built for the uploaded day",
          os.path.exists(os.path.join(DEST, "gpx", f"{DAY}.gpx")))
    check("log has no dates, paths or token",
          DAY not in log and DEV not in log and TOKEN not in log and "1767261600" not in log)
    check("log has no tracebacks", "Traceback" not in log)
finally:
    stop(p)

# ---- disk limit (simulated: require more free space than any disk has)
write_conf(RECEIVER_MIN_FREE_MB=str(10 ** 12))
p = start()
try:
    check("disk nearly full -> 507", put(EV2_REL, JPEG)[0] == 507)
finally:
    stop(p)

# ---- refuses to bind to anything but Tailscale or loopback
write_conf(RECEIVER_BIND="0.0.0.0", RECEIVER_MIN_FREE_MB="1024")
r = subprocess.run([sys.executable, RECEIVER], env=ENV, capture_output=True, text=True, timeout=10)
check("RECEIVER_BIND=0.0.0.0 refused", r.returncode != 0)

shutil.rmtree(TMP)
print(f"\n{'all passed' if not FAILS else f'{len(FAILS)} FAILED'}")
sys.exit(1 if FAILS else 0)
