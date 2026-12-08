# qubo-dashcam-sync

Sync a **Qubo GPS dashcam** without the phone app. Two ways:

| | **Raspberry Pi in the garage** (recommended: the most frictionless, if it can reach the car) | **Android app, sync on NFC tap** (when the Pi can't reach the car) |
|---|---|---|
| How | The Pi watches for the camera's Wi-Fi, joins whenever the car is home with the ignition on, downloads what's new, and sends Telegram notifications | Park, unlock the phone, tap it on an NFC sticker. It joins the camera, downloads what's new, and shows a notification |
| Effort per trip | None, fully automatic | One tap, ignition still on, wait for ✅ (~10–60 s) |
| Syncs | GPS, photos, video clips on request | GPS, photos |
| Needs | A Pi with a good Wi-Fi link to where the car parks | Android 10+ with NFC, a cheap NTAG213/215 sticker |

**Which to use:**
- **Pi close to the car:** the garage Pi gives the best results. It needs no action, has the
  longest sync windows, and is the only option for video clips.
- **Pi too far from the car:** for example, walls or floors in between, so joins fail or downloads
  crawl (worse than about −75 dBm in the logs). Use the [Android app](android/README.md). The phone
  sits next to the camera, so the link is always strong.
- **Not both at once:** the camera seems to allow one client at a time, so a phone sync can knock
  the Pi off (and the other way round).

The Pi syncs:

- **GPS tracks**: always. Turned into one GPX file per day.
- **Timelapse and event photos**: optional (`--images`).
- **Video clips on request**: message the bot `clip 08:42 deer crossing`, and the matching clips
  are fetched the next time the car is home ([details](#video-clips-on-request-telegram-clip)).

```
car arrives / leaves  ->  Pi sees "DashCam GPS_<MAC>" Wi-Fi  ->  join  ->  sync passes every 20 s
                      ->  camera gone (ignition off / out of range)  ->  disconnect  ->  Telegram summary
```

> **Tested setups**
> - ✅ **Pi on Ethernet, `wlan0` used only for the camera**: tested and running.
> - ⚠️ **Pi on Wi-Fi only** (the same adapter is used for home internet and the camera): implemented
>   (the Pi leaves home Wi-Fi for the session and reconnects afterwards) but **not tested yet**.
> - ⚠️ **Android app**: tested on one phone with the real camera. Tap → join → sync works, repeat
>   taps fetch only new files, and after pairing there's no "Connect?" prompt. Longer photo
>   backlogs, Cancel and ignition-off mid-sync aren't tested on the real camera yet. On phones without
>   a lock-screen NFC setting, the tap needs the phone unlocked.

## How it works

- The camera is an isolated Wi-Fi access point at `192.168.1.1`. Port `8080` serves the SD card over
  plain HTTP/WebDAV with no auth. Full findings are in [DESIGN.md](DESIGN.md).
- `sync.py` downloads incrementally:
  - GPS files (`G_<epoch-ms>.gps`, one per ~5 min of driving) plus per-day GPX tracks;
  - optionally photos (`--images`) and video (`--video`);
  - finished files and folders are remembered in `.sync_state.json`, so a repeat pass takes ~2 s;
  - interrupted downloads resume.
- `car_watch.py` is the Pi service:
  - scans for the camera every 5 s and joins it with a NetworkManager profile (static IP, never the
    default route);
  - re-runs `sync.py` while the camera is reachable;
  - queues Telegram messages and sends them once internet is available.
  - logs the link quality:
    - signal % and channel when the camera is detected;
    - live dBm and bitrate on every pass;
    - a 📶 line in the summary.

    Rough guide: better than −65 dBm is good, −65 to −75 dBm is borderline, and worse than
    −75 dBm is too weak for video.

Rough data per driving hour: GPS ~200 kB, photos ~6.5 MB, video ~260 MB. The camera serves about
0.1–0.5 MB/s, so GPS and photos fit in the garage window. Video does not (see DESIGN.md §2.9).

## Files

| File | Purpose |
|---|---|
| `car_watch.py` | Pi watcher service (detect, join, sync, notify) |
| `sync.py` | Downloader: `python3 sync.py [IP[:port]] [--images] [--video] [--state] [--gpx-only]` |
| `install-pi.sh` | Installs the systemd service on the Pi (`receiver` installs the upload receiver) |
| `receiver.py` | Pi upload receiver for the phone app, over Tailscale (`dashcam-receiver.service`) |
| `trips.py` | Trip and km counts for summaries (same rules as the app's `Trips.kt`) |
| `pull-from-pi.sh` | Copies new data from the Pi to another machine (rsync; cron-friendly): `bash pull-from-pi.sh user@pi-host` |
| `dashcam.conf.example` | Config template (copied to `dashcam.conf`, which git ignores) |
| `dashcam-watch.service` | systemd unit template |
| `analyze.py` / `sanitize.py` | Privacy-safe summaries: counts and structure only, no coordinates or frames |
| `tools/gpscheck.py` / `tools/cardcheck.sh` | Missing GPS: was it the camera or the sync? Counts and times only |
| `tools/mockcam.py` | Mock camera with synthetic files, for testing without the car |
| `android/` | Android app: sync on NFC tap ([android/README.md](android/README.md)) |
| `probe.sh` / `explore.py` | One-off tools used to discover the camera's IP, ports and SD card layout |
| `DESIGN.md` | Camera facts, GPS file format, Android app design |

## Raspberry Pi setup

Needs Raspberry Pi OS with NetworkManager (`nmcli`), Python 3 (standard library only), a Wi-Fi
adapter that can reach the car, and a Telegram bot (token from @BotFather plus your chat id).

1. Copy the code to the Pi (from your laptop):
   `rsync -av --exclude-from=.gitignore --exclude=.git ./ pi@<pi-host>:dev/dashcam/`
2. On the Pi, run `sudo bash ~/dev/dashcam/install-pi.sh`. The first run creates `dashcam.conf`.
3. Edit `~/dev/dashcam/dashcam.conf` and set at least:
   - `CAM_SSID` and `CAM_PASSWORD` for the camera Wi-Fi;
   - `TELEGRAM_TOKEN` and `TELEGRAM_CHAT_ID`;
   - `DEST`, the folder for synced data;
   - `CAM_IFACE`, the Wi-Fi adapter to use for the camera.
4. Test Telegram: `sudo python3 ~/dev/dashcam/car_watch.py --test-telegram` (prints `True`).
   `--simulate` sends the full sequence of notifications with made-up numbers.
5. Run `sudo bash ~/dev/dashcam/install-pi.sh` again. This installs and starts `dashcam-watch`.
6. Watch it: `journalctl -u dashcam-watch -f`

To try a single scan by hand, stop the service and run `sudo python3 ~/dev/dashcam/car_watch.py --once`.

### Config options

| Setting | Default | Notes |
|---|---|---|
| `SYNC_ARGS` | *(empty)* | Empty = GPS only. Add `--images` for photos. `--video` is rarely practical. |
| `NOTIFY_LEVEL` | `debug` | `debug` sends every event: 🟢 start, 📡 detected, 🔗 joined, ✅/❌ transfer, 🔌 disconnected and the 🚗 summary. `summary` sends only the summary. |
| `CAM_STATIC_IP` | `192.168.1.200` | Skips DHCP, which is faster and avoids join failures. |
| `SCAN_INTERVAL` / `RESYNC_INTERVAL` / `COOLDOWN` | 5 / 20 / 180 s | |
| `TELEGRAM_SEND_GPX` | `0` | `1` also uploads the GPX track to Telegram, so your location leaves the Pi. |

### Video clips on request (Telegram `clip`)

Video isn't synced automatically: it doesn't fit in the garage window. To keep a specific moment (a
traffic violation, wildlife on the road, …), message the bot:

| You send | Meaning |
|---|---|
| `clip` | The moment you sent it |
| `clip 08:42` / `clip 08:42:30` | Today (yesterday if that time is still ahead) |
| `clip yesterday 18:10` / `clip 15-Nov 18:10` | Another day |
| `clip 08:42 5m` | 5 minutes centred on 08:42 (default ±1 min, max `30m`) |
| `clip 08:42 deer crossing` | Text after the time is a label |
| `clips` / `clip cancel 3` | List requests / drop #3 |

1. The Pi replies straight away with the time it understood. Requests go into
   `state/wanted_clips.json`.
2. When the car is next home, the Pi sends **🎬 Clip #3 due: keep the ignition ON ~N min**, with
   the time estimated from the real clip sizes and your measured camera speed. The
   requested clips are fetched before the GPS sync, and only clips whose start time falls in the
   window are downloaded. A driving clip is **~40 MB per minute** (parked footage is ~4.4 MB), so a
   default 3-clip request is ~120 MB: several minutes even on a good link. GPS syncs first,
   because it takes seconds.
3. You then get one of:
   - **✅ ready**, with the folder, plus "OK to switch off" once nothing is left;
   - **⚠️ not available**, if the car was off then or the camera has already overwritten that time;
   - **⏳**, if the session ended early. It continues next time.
4. Clips are saved in two places:
   - in the mirrored `Recordings/<date>/` folder;
   - as hard links (no extra space) in `DEST/clips/<id>_<day>_<time>_<label>/`, with an `info.txt`.

   `pull-from-pi.sh` copies them to your laptop with the rest of the data.

Only commands from `TELEGRAM_CHAT_ID` are accepted. The reminders rely on the Pi being online during
the session (Ethernet, or a second Wi-Fi adapter).

### Wi-Fi-only Pi (untested)

If `CAM_IFACE` is the adapter the Pi uses for internet:

- When the camera appears, the watcher saves the name of the home connection, joins the camera,
  and reconnects home after the session (retrying, then falling back to NetworkManager autoconnect).
- A crash or `systemctl restart` during a session also restores home Wi-Fi.
- While connected to the camera, the Pi is **offline**: SSH over Wi-Fi drops, and Telegram messages
  arrive in a burst afterwards.
- A second USB Wi-Fi adapter used only for the camera (`CAM_IFACE=wlan1`) avoids this.

Please report results if you run this setup.

### Phone uploads to the Pi (receiver)

`receiver.py` lets the Android app upload what it synced into the Pi's `DEST`, so phone data
gets the same GPX files, Telegram line and laptop pull. It only listens on the Pi's
[Tailscale](https://tailscale.com) address, so the phone and Pi must be on the same tailnet. The
app side: Settings → Upload to Pi ([android/README.md](android/README.md)).

1. Install Tailscale on the Pi and the phone, and log both in to the same account.
2. On the Pi: `sudo bash ~/dev/dashcam/install-pi.sh receiver`. It creates a TLS certificate and
   token, installs `dashcam-receiver` (runs as your user, not root), and prints the URL, token and
   certificate fingerprint to enter in the app. Keep the token private.
3. Set `DEST_OWNER=<you>:<you>` in `dashcam.conf` if the watcher also runs, so folders it creates
   stay writable by the receiver.

`sudo bash install-pi.sh receiver new-token` replaces the token (re-pair the app). With a debug build
connected over adb, `bash tools/pair-phone.sh user@pi-host [new-token]` pairs the app without typing
(it reads the values on the Pi over ssh and never prints the token). Logs:
`journalctl -u dashcam-receiver -f`. Security design: DESIGN.md §2.5. Local test:
`python3 tools/test_receiver.py`.

## Output

Synced data goes under `DEST`:
- the camera's folder tree, mirrored;
- `gpx/<dd-Mon-yyyy>.gpx` with one track per day;
- `.sync_state.json`.

The watcher keeps its runtime state (Telegram queue, last sync log) in `state/`.

## Privacy and security

- **The camera's file server has no authentication and allows PUT/DELETE.** Anyone on its Wi-Fi
  can wipe the card, so change the camera's Wi-Fi password from the factory default. These tools only
  read (GET/HEAD, plus OPTIONS/PROPFIND in the probe scripts) and never write or delete.
- Synced footage, GPS tracks, logs and `dashcam.conf` (which holds secrets) are excluded by
  `.gitignore`. Never commit them.
