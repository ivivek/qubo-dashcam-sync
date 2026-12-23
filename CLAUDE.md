# CLAUDE.md

Qubo GPS dashcam sync without the Qubo app. Two setups, both maintained:
- **Raspberry Pi garage watcher** (`car_watch.py` + `sync.py`): the primary, most frictionless
  setup, fully automatic whenever the Pi can reach the parked car. It must keep working even when
  it isn't the one in daily use. Don't remove it or let shared changes break it.
- **Android app** (`android/`): sync on an NFC tap, for users whose Wi-Fi/Pi can't reach the parked
  car.

See README.md for usage and DESIGN.md for everything
known about the camera (ports, SD card layout, GPS format, timing).

## Privacy: hard rules

- **Never read raw dashcam data**: no GPS coordinates, image or video frames, `.gps`/`.gpx`
  contents, or the binary state files.
  - Applies to `footage/`, `explore-*/`, and any synced copy on the Pi, laptop or phone
    (`Android/data/io.github.ivivek.dashcamsync/files/footage/`).
  - Read only aggregate or sanitized output: counts, sizes, file names, status lines.
  - These folders are already in the global Read/Edit deny list. Don't get around that with
    `cat`/`head`/`python -c` either.
- **Tools that touch GPS or video must print only counts and status.** This includes `sync.py`,
  `analyze.py` and `sanitize.py`.
  - When a semantics question needs the data, write a script that prints aggregates only
    (correlations, increments, ranges of differences), never values.
  - The user runs it and pastes the output.
- **Nothing personal goes into the repo.** Before every commit, `git grep --cached` for:
  - the camera MAC/SSID (use `<MAC>` / `AA:BB:CC:DD:EE:FF`);
  - the Pi hostname, home IPs (`192.168.0.x`), usernames and emails;
  - the user's own devices (phone model, Android version): write generic results instead;
  - real recording timestamps and timezone. Use made-up examples, e.g. `01-Jan-2026 10:00`.

  Host-specific details live in `CLAUDE.local.md` (git-ignored).
- Secrets (`dashcam.conf`: Wi-Fi password, Telegram token, chat id) never go in the repo or the
  chat. `dashcam.conf.example` keeps `CAM_PASSWORD=` empty.

## Camera: safety

- The file server on `192.168.1.1:8080` has no auth and **allows PUT/DELETE**. Only ever use
  GET/HEAD (plus OPTIONS/PROPFIND in probe scripts). Never write or delete on the camera.
- Claude can't reach the camera. The laptop/Pi loses internet while on the camera Wi-Fi, and the
  camera is only on with the car's ignition. Test against the **mock camera** `tools/mockcam.py` instead:
  - a local `http.server` that serves the "Index of" HTML format (see DESIGN.md §1.4);
  - Range/HEAD support;
  - synthetic files only: fake MP4 boxes `ftyp`+`mdat`(+`moov`), `.gps` with made-up coordinates
    (one file grows while the mock runs), fake timelapse/event JPEGs;
  - run it on a high port (e.g. 18091) and pass `127.0.0.1:18091` as the camera address.

## Code conventions

- Python 3.11 (Raspberry Pi OS), **standard library only**. The Pi has no venv.
- `car_watch.py` runs as root under systemd (`dashcam-watch.service`) and calls `sync.py` as a
  subprocess.
  - Logs: one line per sync pass or clip pass. Full output goes to `state/last_sync.log` /
    `state/last_clips.log`.
  - Telegram: messages go through the persistent queue (`queue_message`/`event`).
    - `event("action", …)` is always sent.
    - Debug events are suppressed when `NOTIFY_LEVEL=summary`.
    - Messages carry their own clock time, since they may arrive late.
- `sync.py` is incremental. `.sync_state.json` tracks closed GPS files and finished day folders.
  - GPS-only mode never lists video or photo folders. Keep repeat passes ~2 s.
  - The newest clip is still being recorded: never treat it as complete.
- `clips.py`: the wanted-clips list and the Telegram `clip` command parser. `sync.py --clips FILE`
  downloads by clip start time (`VIDEO_<local>_<epoch-ms>.mp4`).
- Runtime files: `state/` (watcher) and `DEST` (`footage/`). Both are git-ignored.

### Android app (`android/`)

- Kotlin, Android 10+ (`minSdk 29`).
  - Screens (`MainActivity`, `Ui.kt`, `CameraTools`) use Jetpack Compose + Material 3.
  - The sync path (`CamSync`, `SyncService`, `TapActivity`, `Common.kt`) uses **platform APIs only**.
    Keep it that way.
  - JUnit is used only for the JVM tests.
- Build with `bash android/build.sh build|install|test`.
- Flow: NFC tag or Sync now → `TapActivity` (a small "Connecting to dashcam…" dialog with Cancel;
  stays open until the Wi-Fi join finishes, because Android only handles an app's Wi-Fi request
  while the app is in the foreground. It's visible on purpose: an invisible activity blocks taps on
  the screen below) →
  `SyncService` (foreground service) → camera network via `WifiNetworkSpecifier`, with traffic sent
  over that network only → `CamSync` → release the network → notification.
- `CamSync.kt` is the sync logic: a port of `sync.py`'s GPS and photo parts, with the same folder
  tree and `.sync_state.json` keys.
  - Keep it free of `android.*` imports so it runs in JVM tests.
  - Behaviour changes to the GPS logic should match `sync.py`.
- Tests: `python3 tools/mockcam.py 18091 &` and `python3 tools/devreceiver.py 18443 &`, then
  `MOCK_URL=http://127.0.0.1:18091 RECEIVER_PAIRING=$PWD/receiver-dev/pairing.env bash android/build.sh test`.
  Receiver alone: `python3 tools/test_receiver.py`. Trip counting (`trips.py`): `python3 tools/test_trips.py`.
  The mock's growing GPS file breaks `CamSyncTest`'s km check after a few minutes: restart the mock first.
- Upload to the Pi (`Uploader.kt` platform-free like `CamSync`, `UploadJob` = JobScheduler): mock
  data (`footage-mock/`) only to `127.0.0.1`, real data only to Tailscale over the VPN. On the
  phone: `adb reverse tcp:18443 tcp:18443`, then `bash tools/devpair.sh`; `--es upload '""'` on
  `TapActivity` turns uploads off. Leave the phone with mock and uploads off after testing.
  Real Pi: `bash tools/pair-phone.sh <pi> [new-token]` (the user runs it; the token is never printed).
  Upload to the real Pi over Tailscale is confirmed on one phone.
- Tailscale's VPN isn't bypassable and blocks the camera network for apps it covers, so
  `TailscalePause` pauses it during a sync (DESIGN.md §2.5.7). Testing it turns the user's Tailscale
  off for up to a minute: say so first. Crash test: `adb shell am crash <pkg>` (the app reopens and
  resumes it); `adb shell cmd jobscheduler run -f <pkg> 103` runs the watchdog. Confirmed in a real-car sync
  with Tailscale on.
- On the phone, debug builds only:
  - `adb reverse tcp:18091 tcp:18091`;
  - `adb shell am start -n io.github.ivivek.dashcamsync/.TapActivity --es mock 127.0.0.1:18091`
    switches to the mock camera (`--es mock '""'` switches back), and starting `TapActivity`
    without the extra syncs;
  - `--es check 1` (or Settings → Debug: camera check) runs a GPS sync plus the camera-vs-phone
    check (`CamCheck.kt`); its report is `files/camcheck.txt` (times and counts, readable via `run-as`);
  - mock syncs fake a 5 s join (so the dialog and Cancel can be tested); `MOCK_DELAY=1` on
    `mockcam.py` slows every response, like a weak link;
  - `adb reverse` drops when the phone reconnects. If mock syncs say "camera is still starting",
    re-run it;
  - mock data goes to `footage-mock/` and must never mix with real data (GPX files are built
    from every GPS file of a day).
- UI state that the service writes (`SyncStatus`, last result in `Prefs`) is polled by the screens
  every 500 ms. No shared Compose state in the sync path.
- Screenshots via `adb exec-out screencap` are OK for Home and Settings, but not for the Setup screen:
  it shows the camera SSID, which contains the MAC.
- Logs (`AppLog`, the notifications) show counts and status only: never the camera MAC/BSSID,
  coordinates or file contents.
- The app log can be read with `adb shell run-as io.github.ivivek.dashcamsync cat files/log.txt`.
  Its data folder can be listed via adb (names and sizes only), but never read the files in it.

## Workflow

- **Shared pieces** (`tools/mockcam.py`, the `footage/` layout, `.sync_state.json` keys, DESIGN.md
  camera facts) serve both setups. After changing them, run `sync.py` against the mock (GPS,
  `--images`, a repeat pass, `--clips`) to confirm the Pi path still works.

- **Commit or push only when asked.** Commit as the repo's local identity, which is already set.
- **Deploy to the Pi:** rsync the repo (excluding `.gitignore` entries and `.git`), then restart
  the service. Exact commands are in `CLAUDE.local.md`.
- **Commands for the user:** short single lines, or a script plus `bash script.sh`. No heredocs.
- **Status:** the Pi-on-Ethernet setup is tested. The Wi-Fi-only Pi, a second Wi-Fi adapter, real
  drive timing and clip fetching from the real camera are not tested yet.
  - Android, tested on one phone with the real camera:
    - tap → join → sync works, and repeat taps fetch only the new files;
    - after pairing there's no "Connect?" popup.
  - Not tested on the real camera yet: photo syncs across several taps, Cancel, ignition off
    mid-sync, and whether the phone returns to its normal network.
  - The NFC tap needs the phone unlocked on phones without a lock-screen NFC setting.
  - Keep README's "Tested setups" honest.
