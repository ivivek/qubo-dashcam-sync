#!/usr/bin/env python3
"""Mock dashcam file server for tests: synthetic files only, no real data.

    python3 tools/mockcam.py 18091           # then use 127.0.0.1:18091 as the camera address

Serves the camera's "Index of" HTML format with GET/HEAD/Range like the real
camera on :8080. Contents (relative to start time):
  yesterday: 20 one-minute clips starting 10 min before now-24h
  today:     the last 30 min of clips; the newest is "still recording" (no moov)
  GPS: 3 closed ~5-min files yesterday, 2 today; the newest grows while the mock runs
       (made-up coordinates near 1N 1E, one point every 2 s)
  photos: timelapse every 12.3 s for the clip spans, one EVENT photo (fake JPEG bytes)
MOCK_NOW=epoch (env): fixed "now", so a restarted mock serves the same files.
MOCK_CUT=N (env): drop the connection after N bytes of each video, like a weak link.
MOCK_DELAY=secs (env): wait this long before each response, like a slow camera link.
MOCK_GAPS=1 (env): also a troubled day 2 days back, for the app's camera check: drive A
  10:00-10:10 ends in an unfinished clip (power cut) with a jolt (EVENT photo + a locked clip in
  Recordings/Emergency00/); 10:10-10:25 no video but photos and GPS go on (camera on, not
  recording; one GPS file runs through the gap); drive B 10:25-10:40; 10:40-11:00 nothing
  (camera off); drive C 11:00-11:04 without GPS.
MOCK_HOST=addr (env): bind address (default 127.0.0.1; with `adb reverse tcp:PORT tcp:PORT`
  a phone reaches it as 127.0.0.1:PORT).
"""
import http.server
import os
import struct
import sys
import time

NOW = float(os.environ.get("MOCK_NOW", time.time()))   # fixed NOW = same files after restart
CUT = int(os.environ.get("MOCK_CUT", 0))
DELAY = float(os.environ.get("MOCK_DELAY", 0))
DEV = "/HERO_IOTG/AA_BB_CC_DD_EE_FF/"
FILES = {}          # path -> bytes


def mp4(n, complete=True):
    body = struct.pack(">I4s", 16, b"ftyp") + b"isom\0\0\0\0"
    body += struct.pack(">I4s", 8 + n, b"mdat") + b"\0" * n
    if complete:
        body += struct.pack(">I4s", 16, b"moov") + b"\0" * 8
    return body


def add_clips(start, count, recording_last=False):
    for k in range(count):
        t = start + 60 * k
        lt = time.localtime(t)
        name = f"VIDEO_{time.strftime('%d%m%Y%H%M%S', lt)}_{int(t * 1000)}.mp4"
        last = recording_last and k == count - 1
        FILES[f"{DEV}Recordings/{time.strftime('%d-%b-%Y', lt)}/{name}"] = mp4(400_000, not last)


def gps_lines(t0, n):
    """n fake points every 2 s from t0 (s). Coordinates are made up (1N 1E), not real."""
    return "".join(f"T-{int((t0 + 2 * k) * 1000)}\tLT-N{1 + k * 1e-4:.6f}\tLG-E{1 + k * 1e-4:.6f}"
                   f"\tD-90\tS-30\tDS-{k * 0.016:.3f}\tpDS-{k * 0.016:.3f}\tAlt-10\n"
                   for k in range(n)).encode()


def add_gps(start, count):
    for k in range(count):
        t = start + 300 * k
        day = time.strftime('%d-%b-%Y', time.localtime(t))
        FILES[f"{DEV}Recordings/{day}/GPS/G_{int(t * 1000)}.gps"] = gps_lines(t, 150)


def add_photos(start, secs):
    for k in range(int(secs / 12.3)):
        t = start + 12.3 * k
        day = time.strftime('%d-%b-%Y', time.localtime(t))
        FILES[f"{DEV}Timelapse/{day}/DRIVE_MODE/1/timelapse_{int(t * 1000)}.jpeg"] = \
            b"\xff\xd8MOCK" + b"\0" * 22_000 + b"\xff\xd9"


add_clips(NOW - 86400 - 600, 20)
add_clips(NOW - 1800, 30, recording_last=True)
add_gps(NOW - 86400 - 600, 3)
add_gps(NOW - 1800, 2)
GROW_T0 = NOW - 1500                                   # newest of the add_gps() files above
GROWING = f"{DEV}Recordings/{time.strftime('%d-%b-%Y', time.localtime(GROW_T0))}/GPS/G_{int(GROW_T0 * 1000)}.gps"
add_photos(NOW - 86400 - 600, 1200)
add_photos(NOW - 1800, 1800)
FILES[f"{DEV}Images/{time.strftime('%d-%b-%Y', time.localtime(NOW - 900))}/"
      f"EVENT_{time.strftime('%d%m%Y%H%M%S', time.localtime(NOW - 900))}.jpeg"] = b"\xff\xd8EVENT\xff\xd9"
if os.environ.get("MOCK_GAPS"):
    _lt = time.localtime(NOW - 2 * 86400)
    G0 = time.mktime((_lt.tm_year, _lt.tm_mon, _lt.tm_mday, 10, 0, 0, 0, 0, -1))   # 10:00 local
    GDAY = time.strftime('%d-%b-%Y', time.localtime(G0))
    add_clips(G0, 10, recording_last=True)            # A: last clip without moov = power cut
    add_clips(G0 + 25 * 60, 15)                       # B
    add_clips(G0 + 60 * 60, 4)                        # C: no GPS file
    FILES[f"{DEV}Recordings/{GDAY}/GPS/G_{int(G0 * 1000)}.gps"] = gps_lines(G0, 750)       # 10:00-10:25
    FILES[f"{DEV}Recordings/{GDAY}/GPS/G_{int((G0 + 1500) * 1000)}.gps"] = gps_lines(G0 + 1500, 450)
    add_photos(G0, 40 * 60)                           # photos on through the 10:10-10:25 gap
    add_photos(G0 + 60 * 60, 4 * 60)
    _jolt = G0 + 8 * 60 + 30
    FILES[f"{DEV}Recordings/Emergency00/VIDEO_{time.strftime('%d%m%Y%H%M%S', time.localtime(_jolt))}_"
          f"{int(_jolt * 1000)}.mp4"] = mp4(1000)
    FILES[f"{DEV}Images/{GDAY}/EVENT_{time.strftime('%d%m%Y%H%M%S', time.localtime(_jolt))}.jpeg"] = \
        b"\xff\xd8EVENT\xff\xd9"
FILES[f"{DEV}heartbeat.txt"] = b"\0" * 8
STARTED = time.time()


def grow():
    """The newest GPS file gains a point every 2 s while the mock runs (like an open file)."""
    FILES[GROWING] = gps_lines(GROW_T0, 150 + int((time.time() - STARTED) / 2))


def human(path):
    n = len(FILES.get(path, b""))
    return "-" if path.endswith("/") else f"{n / 1e6:.1f}M" if n >= 1e6 else f"{n / 1e3:.1f}k" if n >= 1e3 else str(n)


def listing(path):
    kids = set()
    for p in FILES:
        if p.startswith(path) and p != path:
            rest = p[len(path):]
            kids.add(path + rest.split("/")[0] + ("/" if "/" in rest else ""))
    if not kids:
        return None
    rows = [f'<tr><td><a href="{path}..">..</a></td><td>&nbsp;-</td><td>&nbsp;-</td></tr>']
    rows += [f'<tr><td><a href="{k}">{k.rstrip("/").rsplit("/", 1)[-1]}</a></td>'
             f'<td>&nbsp;01-Jan-2026 10:00</td><td>&nbsp;&nbsp;{human(k)}</td></tr>' for k in sorted(kids)]
    return ("<html><body><table>" + "".join(rows) + "</table></body></html>").encode()


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *a):
        sys.stderr.write(f"{self.command} {self.path}\n")

    def _send(self, head):
        grow()
        if DELAY:
            time.sleep(DELAY)
        if self.path.endswith("/"):
            body = listing(self.path)
            if body is None:
                return self.send_error(404)
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            return None if head else self.wfile.write(body)
        if self.path not in FILES:
            return self.send_error(404)
        data = FILES[self.path]
        rng = self.headers.get("Range")
        if rng:
            start = int(rng.split("=")[1].split("-")[0])
            if start >= len(data):
                return self.send_error(416)
            self.send_response(206)
            data = data[start:]
        else:
            self.send_response(200)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if not head:
            if CUT and self.path.endswith(".mp4") and len(data) > CUT:
                self.wfile.write(data[:CUT])        # weak link: connection drops mid-file
                self.close_connection = True
                return
            self.wfile.write(data)

    def do_GET(self):
        self._send(False)

    def do_HEAD(self):
        self._send(True)


if __name__ == "__main__":
    http.server.ThreadingHTTPServer((os.environ.get("MOCK_HOST", "127.0.0.1"), int(sys.argv[1])),
                                    Handler).serve_forever()
