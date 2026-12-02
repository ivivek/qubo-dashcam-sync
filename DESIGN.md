# Dashcam Sync — Design

Goal: **frictionless sync of dashcam data without the Qubo app, so the data is always available.**
Priority 1: GPS / map data. Priority 1.5: timelapse photos. Priority 2: video clips (on request).

Two setups share the same camera knowledge (§1) and the same on-disk layout:

| Setup | For whom | Friction |
|---|---|---|
| **Raspberry Pi garage watcher** (§1.12): `car_watch.py` + `sync.py` | Primary: anyone whose Pi (or a Wi-Fi adapter on it) can reach where the car parks | None: fully automatic. Also the only setup with video clips (Telegram `clip`). |
| **Android app** (§2): sync on an NFC tap | Users whose home Wi-Fi/Pi can't reach the parked car | One tap per drive, ignition on |

Both are maintained. The Pi setup must keep working even while it isn't the one in daily use.

Status (2026-12): Pi watcher tested on Ethernet with the real camera (GPS, photos; clips limited by
a weak garage link). Android app tested on one phone with the real camera (join, incremental sync,
no prompt after pairing).

---

## 1. The camera (everything we know)

### 1.1 Device

| Item | Value |
|---|---|
| Product | Qubo (Hero Electronix) dashcam, GPS variant — exact model unconfirmed (likely *Dashcam Pro GPS* HCA02 or *Dashcam GPS N*) |
| Wi-Fi SSID | `DashCam GPS_<MAC>` (SSID = prefix + MAC). The GPS N manual documents default SSID `Qubo_DashCAM_XXXXXXX` — ours differs |
| Wi-Fi password | Manual default `12345678` (app asks to change at setup). Ours: _not recorded here_ |
| Wi-Fi radio | 2.4 GHz 802.11 b/g/n (GPS N spec) |
| MAC | `AA:BB:CC:DD:EE:FF` style (also used as the device folder name `AA_BB_CC_DD_EE_FF`) |
| Internet on its AP | None (camera is an isolated AP) |
| Internal battery | Li-ion (240 mAh on GPS N); keeps clock for ~3 days standby — not for recording |

### 1.2 Network

| Item | Value |
|---|---|
| Camera IP | `192.168.1.1` (is the DHCP server and default gateway) |
| Client IP received | `192.168.1.11/24` (laptop) |
| Ping RTT | ~10–40 ms |
| Other hosts | none seen (ARP) |
| Clients | **Probably one at a time**: when the phone joined, the Pi (already connected) lost the camera 4 s later. Avoid running the Pi watcher and the app at once. |
| Join time | Pi (static IP, good signal): ~4 s. Phone (`WifiNetworkSpecifier`): ~5–13 s. With the camera already on, the file server answers immediately. |

### 1.3 Open ports (full TCP scan)

| Port | Service | Notes |
|---|---|---|
| **8080** | HTTP + WebDAV file server | **No authentication.** Serves the SD card. The sync path. |
| 554 | RTSP | `OPTIONS` → 200 on *any* path (`Public: DESCRIBE, OPTIONS, PAUSE, PLAY, SETUP, TEARDOWN, SET_PARAMETER, GET_PARAMETER`). `DESCRIBE` → **400 Bad Request** on `/`, `/live`, `/stream0`, `/stream1`, `/ch0`, `/live/ch00_0`, `/h264`. Live-view URL not found yet. |
| 8081 | Unknown | Resets every HTTP request and the JSON/raw probes we tried. Probably the Qubo app's proprietary control channel (settings, GPS mode, live view). |
| — | Closed/silent | 21 (FTP), 23 (Telnet), 3333 (Novatek notify), 7878 (Ambarella JSON) |
| — | Not matched | Novatek `?custom=1&cmd=…`, MStar `cgi-bin/Config.cgi`, HiSilicon `cgi-bin/hisnet/*` APIs all absent → not a stock Novatek/MStar/HiSilicon/Ambarella firmware API |
| UDP | Not scanned | (needs sudo) |

### 1.4 HTTP / WebDAV server (port 8080)

- `OPTIONS /` → `Allow: GET, POST, HEAD, CONNECT, PUT, DELETE, OPTIONS, PROPFIND, MKCOL`, `DAV: 1`.
  - ⚠ **PUT/DELETE are allowed without auth** — anyone on the camera Wi-Fi can modify or wipe the card. Change the Wi-Fi password from the default.
- `PROPFIND` (Depth 1) → `207 Multi-Status` (works; XML listing available as an alternative to HTML).
- `GET <dir>/` → HTML "Index of" page:
  ```html
  <tr><td><a href="/HERO_IOTG/…/name">name</a></td><td>&nbsp;01-Jan-2026 10:00</td><td>&nbsp;&nbsp;4.2M</td></tr>
  ```
  - hrefs are absolute paths; folders end in `/`; first row is `/..` (parent).
  - Sort links `?nd`, `?dd`, `?sd` (name/date/size).
  - Size column is human-rounded (`344`, `2.1k`, `4.2M`) → use `HEAD` `Content-Length` for exact size.
  - Modified-time column is shifted by the **local UTC offset** (local time treated as UTC, then offset again) — don't trust it; use timestamps in file names.
- File `GET`: `Accept-Ranges: bytes`; `Range` requests return **206** (resume works). `HEAD` returns `Content-Length`.
- Measured throughput (laptop, while camera recording): **0.12–0.5 MB/s**. Small files return in <0.1 s; directory pages ~0.05 s.

### 1.5 SD card layout

```
/HERO_IOTG/
└── <MAC_with_underscores>/                 # device MAC
    ├── rootTableMain.bin   rootTableBk.bin  # 768 B binary (index), Main + BacKup copy
    ├── heartbeat.txt                         # 8 B binary
    ├── Images/
    │   ├── rideStart.txt                     # 88 B binary
    │   └── <dd-Mon-yyyy>/
    │       ├── <dd-Mon-yyyy>_EVENT.bin  BK_<dd-Mon-yyyy>_EVENT.bin   # 344 B binary
    │       └── EVENT_<ddmmyyyyHHMMSS>.jpeg   # 640x480 JPEG
    ├── Recordings/
    │   ├── <dd-Mon-yyyy>/                    # e.g. 01-Jan-2026
    │   │   ├── VIDEO_<ddmmyyyyHHMMSS>_<epoch-ms>.mp4
    │   │   ├── <dd-Mon-yyyy>_DB.bin  BK_<dd-Mon-yyyy>_DB.bin  # clip index, grows 112 B per clip
    │   │   ├── folderTableMain.bin  folderTableBk.bin         # 512 B binary
    │   │   └── GPS/
    │   │       ├── G_<epoch-ms>.gps          # GPS track (text, see 1.7)
    │   │       └── activeGps.txt             # 80 B binary (GPS state/pointer?)
    │   └── Emergency00/                      # empty so far (event-locked clips?)
    └── Timelapse/
        └── <dd-Mon-yyyy>/DRIVE_MODE/1/
            └── timelapse_<epoch-ms>.jpeg     # 640x480, ~22 KB, one every ~12.3 s
```

- Binary `.bin`/`.txt` state files are undecoded (not needed so far). `Main`/`BK_` pairs are primary + backup copies.
- After ~1 h powered (parked): 46 videos, 211 images, 12 GPS/state files.

#### File reference — known

| File / folder | What it holds |
|---|---|
| `Recordings/<date>/VIDEO_<localtime>_<epoch-ms>.mp4` | 60 s clip, HEVC 1920×1080 @ 30 fps + AAC, 3.4–6.6 MB. The newest clip is still being written (no `moov`, unplayable). |
| `Recordings/<date>/GPS/G_<epoch-ms>.gps` | GPS text track, one line every 1–4 s: time, lat, lon, heading, speed km/h, trip km, per-file km, altitude (see 1.7). New file every ~5 min of driving. |
| `Timelapse/<date>/DRIVE_MODE/1/timelapse_<epoch-ms>.jpeg` | 640×480 photo (~22 KB) every ~12.3 s while the camera is powered. |
| `Images/<date>/EVENT_<localtime>.jpeg` | 640×480 event photo. Trigger unknown (G-sensor? button?). |
| `Emergency00/` | Empty so far. Presumably locked emergency clips. |

#### File reference — unknown (binary, not decoded)

| File | Size / behaviour | Best guess |
|---|---|---|
| `rootTableMain.bin`, `rootTableBk.bin` | 768 B | Top-level card index |
| `heartbeat.txt` | 8 B binary | Liveness marker or timestamp |
| `Images/rideStart.txt` | 88 B binary | Current trip start time/position |
| `Images/<date>/<date>_EVENT.bin`, `BK_<date>_EVENT.bin` | 344 B | That day's event-photo index |
| `Recordings/<date>/<date>_DB.bin`, `BK_<date>_DB.bin` | +112 B per clip | That day's clip index (one 112 B entry per video) |
| `Recordings/<date>/folderTableMain.bin`, `folderTableBk.bin` | 512 B | Day folder index |
| `Recordings/<date>/GPS/gps.bin`, `gpsBk.bin` | binary | GPS index/buffer |
| `Recordings/<date>/GPS/activeGps.txt` | 80 B binary | Pointer to the GPS file being written |

None of these are needed for sync. `sync.py --state` downloads them if we ever want to decode them.
Other unknowns: port 8081 (resets every request; probably the app's control channel) and the RTSP
live-view path on 554 (every guess → 400).

### 1.6 Timestamps

- `ddmmyyyyHHMMSS` in names = **local time** (camera clock timezone).
- `<epoch-ms>` in names = **real Unix epoch in ms (UTC)**; e.g. `VIDEO_01012026100000_1767261600000` ↔ 2026-01-01 10:00:00 (camera timezone = UTC in this example). Prefer epoch for sorting/joins.
- `.gps` file name epoch == `T` of its first point.

### 1.7 GPS data

- Stored **only** in `Recordings/<date>/GPS/G_<epoch-ms>.gps` — **not** embedded in the MP4 (no GPS boxes/markers found; exiftool `-ee` found nothing).
- Text, one point per line, tab-separated, 8 fields (values masked):
  ```
  T-<epoch ms>  LT-<N|S><deg>  LG-<E|W><deg>  D-<n>  S-<n>  DS-<n>  pDS-<n>  Alt-<n>
  ```

  | Field | Meaning | Evidence (2026-11-16, 5216 real points, aggregates only) |
  |---|---|---|
  | `T` | point time, epoch ms (UTC) | unique, increasing within file |
  | `LT` / `LG` | latitude / longitude, hemisphere letter + decimal degrees | — |
  | `D` | **heading, degrees** ✅ | median 0.3° from bearing computed from coordinates |
  | `S` | **speed, km/h (integer)** ✅ | r=0.944 vs computed speed, ratio 1.00 while moving; 0 when stopped |
  | `DS` | **trip distance, km** ✅ — continues across the ~5-min files of one drive | increments match step distance r=1.000 (×0.001 → km); continued at 30/30 file boundaries |
  | `pDS` | **distance within the current file, km** ✅ — resets to 0 in each new file | increments r=1.000 (km); reset at 30/30 file boundaries |
  | `Alt` | altitude (m), presumably | float, never negative |
- **Sampling:** one point every 1–4 s (median 2 s).
- **File rotation:** a drive is split into **~5-minute files** (median 5.0 min; 30/40 files start ≤10 s after the previous one ends); new file after longer breaks (trip start). Max file span seen: 221 min.
- **Files grow** while open (re-download by size works); closed files don't change.
- Each `GPS/` folder also has `gps.bin` / `gpsBk.bin` (binary, likely index of the `.gps` files).
- Indoors/parked: no fix → no points (first observation: 2 points then nothing).
- Qubo app has a **"GPS Mode" enable/disable** toggle (GPS N manual) — must be ON.
- Volume: ~120 B per point → ~200 kB per driving hour.

### 1.8 Video & images

| | Value |
|---|---|
| Clip length | 60 s (loop recording) |
| Codec | **HEVC/H.265** 1920×1080 @ 30 fps + AAC audio |
| Size | Parked: 3.4–6.6 MB per clip, ~4.4 MB median (~580 kbps). **Driving: ~43 MB per clip** (~5.7 Mbps, measured on a real driving clip) → roughly **2.5 GB per driving hour** |
| MP4 layout | `ftyp` (24 B, brands `isom`/`mp42`) → `free` (136 B) → `mdat` @160 → `moov` **at end** |
| In-progress clip | newest `VIDEO_*` has no `moov` yet → unplayable/partial; always skip it |
| Images | 640×480 JPEG: timelapse every ~12.3 s while powered; `EVENT_*` on events |

**Timelapse photos** (`Timelapse/<date>/DRIVE_MODE/1/timelapse_<epoch-ms>.jpeg`):
- Created **automatically** whenever the camera is powered/recording — no app or user action (91 files ~20 min after power-on, 211 later while parked).
- Interval **~12.3 s** (most gaps exactly 12.3 s; occasional skips of 24.6 / 36.9 s).
- 640×480 JPEG, ~22 KB each → **~290 photos ≈ 6.5 MB per hour** (vs ~260 MB/h of video).
- Name carries real UTC epoch-ms → can be matched to GPS points by time.
- No setting found to disable them (not mentioned in the manual pages checked). The `DRIVE_MODE` folder suggests the Qubo app uses them as trip thumbnails / slideshow; parking mode (hardwiring kit) separately takes one photo per 30 s.

### 1.9 Power & trips (from Qubo documentation)

- Camera powers on with ignition; **stays active ~1 minute after ignition off** (Pro GPS support page).
- Ignition off < 5 min → same trip; > 5 min → new trip.
- Parking mode (30 s snapshots + jolt recording) needs the separate hardwiring kit.
- Auto shutdown on high cabin temperature; restarts with engine.
- Boot time until Wi-Fi AP is visible: **unknown** (measure).

### 1.10 Open questions about the camera

1. ~~GPS sampling rate, file rotation, field meanings~~ — answered (§1.7). Trip boundaries: likely where `DS` resets; confirm against the camera's 5-min ignition rule.
2. Boot time to Wi-Fi AP after ignition on.
3. Does it flush the last GPS points before the 1-minute shutdown?
4. Port 8081 protocol and RTSP live-view path (only needed for live view / changing settings).
5. Meaning of the binary state files (`activeGps.txt`, `rideStart.txt`, `*_DB.bin`, `*_EVENT.bin`).
6. Exact model number.

### 1.11 Tools in this repo

| File | Purpose |
|---|---|
| `probe.sh` | Find camera IP, port-scan, try known dashcam APIs |
| `explore.py` | Crawl SD card, test 8081/RTSP, grab samples (raw — contains private data) |
| `sanitize.py` | Turn an `explore-*` folder into a privacy-safe structural report |
| `sync.py` | Mirror camera → `./footage/` (GPS/state by default, `--images`, `--video`), resumable, live progress, builds `footage/gpx/<date>.gpx` |
| `analyze.py` | Privacy-safe summary of `./footage` (counts, formats, intervals — never coordinates/frames) |
| `car_watch.py` | Raspberry Pi garage watcher: detects camera SSID, joins it (NetworkManager), runs `sync.py` repeatedly until the camera disappears, sends a Telegram summary (points, km, photos, storage) |
| `dashcam.conf.example`, `dashcam-watch.service`, `install-pi.sh` | Config template, systemd unit, installer for the watcher |

### 1.12 Garage sync on Raspberry Pi (implemented, primary setup)

The most frictionless setup: nothing to do per drive. Use it whenever the Pi can get a usable link to
the parked car (better than about −75 dBm; see README). Otherwise use the Android app (§2).

- Pi scans for the camera SSID every 15 s. Session = camera visible → camera gone (arrival: until ~1 min after ignition off; departure: until the car leaves range).
- Camera NM profile: `never-default`, no DNS, no autoconnect → home routing untouched. With one Wi-Fi adapter the Pi leaves home Wi-Fi during the session and reconnects after; a 2nd USB adapter avoids that and can sit nearer the car.
- `sync.py --images` repeated every 20 s while reachable, so the final GPS points before shutdown are captured.
- Telegram message per session (queued and retried if offline); no message when nothing new; GPX attachment opt-in only.
- Limit: only syncs when the car is at home; video usually won't fit the window.

---

## 2. Android app (implemented): for when the Pi can't reach the car

### 2.1 Flow

1. Before switching off the ignition, the user unlocks the phone and taps it on an NFC sticker in
   the car. **Sync now** in the app does the same.
2. `TapActivity` shows a small "Connecting to dashcam…" dialog with Cancel. Android only handles an
   app's Wi-Fi request while the app is in the foreground, so the dialog stays until the join
   finishes. (An invisible activity was tried first: it blocked taps on the screen below.)
3. If Wi-Fi is off, the dialog opens the Wi-Fi settings page instead: apps can't switch Wi-Fi on.
   Coming back with Wi-Fi on starts the sync.
   - The Wi-Fi quick panel isn't used: on some phones it renders without its switch.
4. `SyncService` (foreground service, type `connectedDevice`):
   - joins the camera with `WifiNetworkSpecifier` (SSID + BSSID + passphrase) and sends its traffic
     over that network only, so mobile data stays the phone's internet;
   - waits for the file server (up to 45 s);
   - runs `CamSync`, then releases the network.
5. Result notification: "OK to switch off" ✅, partly synced ⚠️ (time limit), cancelled ⏹ or
   failed ❌, with a plain-words reason.

### 2.2 One-time setup (in-app wizard)

1. Camera Wi-Fi name and password.
2. **Companion-device pairing** with the camera AP (`CompanionDeviceManager`, `WifiDeviceFilter`).
   After pairing, Android approves later joins to that BSSID **without a "Connect?" prompt**
   (confirmed on a real phone).
3. Write the NFC sticker: NDEF URI `dashcamsync://sync` + Android Application Record. It holds no
   secrets.
4. Phone checks: NFC on, notifications allowed, battery-optimisation exemption.
   - Many phones read NFC tags only when unlocked (no lock-screen NFC setting). Then the routine is
     fingerprint unlock + tap.

### 2.3 Sync (`CamSync.kt`)

- A port of `sync.py`'s GPS and photo logic, platform-free so JVM tests run it against
  `tools/mockcam.py`.
- GPS first, newest trip first, then the newest photos, within a time limit (default 60 s,
  30–300 s). The rest waits for the next tap.
- Same state as `sync.py` (`closed`, `done_dirs`), plus `photo_done_dirs` (past photo days fully
  downloaded are not listed again). Growing GPS files are re-fetched only when their size changes.
- Cancel cuts the request in flight. Files already downloaded are kept.
- GET/HEAD only.

### 2.4 Storage

- `Android/data/io.github.ivivek.dashcamsync/files/footage/`: the same tree as the Pi's `footage/`,
  plus `gpx/<day>.gpx`. Deleted when the app is uninstalled.
- Debug builds against the mock camera write to `footage-mock/`, so fake GPS never mixes into real
  GPX.

### 2.5 Later

- **Getting data off the phone:** `adb pull` from the laptop cron, a push to the Pi or laptop on
  home Wi-Fi, or Syncthing.
- Home-screen widget or Quick Settings tile (works without NFC).
- Clip requests in the app (longer time limit, "keep ignition on").
- Trips view: distance, timelapse strip, open the GPX in a map app.
- Bluetooth-connect trigger (no tap), if background Wi-Fi joins turn out to be allowed.
- Release build and APK for other Qubo users.

---

## 3. Test-drive checklist (unblocks GPS parser & trip logic)

1. In the Qubo app confirm **GPS Mode = ON**.
2. Time from ignition on → `DashCam GPS_…` visible in phone Wi-Fi list.
3. Drive 5+ min under open sky, stop with ignition off > 5 min, drive again a few minutes.
4. With ignition on: `python3 sync.py | tee -a sync.log`; then `python3 analyze.py` (privacy-safe output).
5. After parking, note how long the camera stays on (LED).
