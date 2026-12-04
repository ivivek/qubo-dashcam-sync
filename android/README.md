# Dashcam Sync (Android)

For users whose home Wi-Fi or Pi can't reach the parked car. If a Pi can reach it, the garage Pi
watcher (see the main README) is more frictionless: it needs no action at all.

You park, tap the phone on an NFC sticker, the phone pulls the new GPS tracks and photos from the
camera, and a notification says when it's done. You
don't need to open the app.

A tap does the following:
1. Joins the camera Wi-Fi. Only this app uses that connection; mobile data stays the phone's
   internet.
2. Downloads what's new: GPS tracks first, then the newest photos, within a time limit (default
   60 s). Whatever doesn't fit waits for the next tap.
3. Builds a GPX file per day.
4. Leaves the camera Wi-Fi.
5. Shows a notification, e.g. `✅ Synced · GPS +3 files (+420 pts) · 85 photos · 1.9 MB · 24 s`.

Data goes to `Android/data/io.github.ivivek.dashcamsync/files/footage/`, which mirrors the camera's
folder tree and has a `gpx/` folder (the same layout as the Pi's `footage/`). Uninstalling the app
deletes it.

## Screens

- **Home:**
  - status chips: camera paired, NFC on;
  - while syncing: live progress (`GPS 3 of 5`, `Photos 40 of 120`) and **Cancel**;
  - otherwise: the last result, colour-coded;
  - **Sync now**;
  - with uploads on: the last upload result and **Upload now**;
  - a reminder of the after-drive routine;
  - what's stored on the phone.
- **Setup** (first run): camera Wi-Fi → pair → write the NFC sticker → phone settings (NFC,
  notifications, background sync), each with a ✓.
- **Settings:** time limit per sync (30–300 s), photos on/off, setup, **Upload to Pi**, diagnostics log.
- **Upload to Pi:** the Pi address, token and certificate fingerprint printed by
  `sudo bash install-pi.sh receiver`, **Test connection**, and "upload photos on mobile data"
  (off by default).
- **Notifications:**
  - a silent progress notification with **Cancel**;
  - one alerting result: *"Dashcam synced · OK to switch off"*, *"partly synced"* or *"failed"*,
    with a plain-words reason.

The screens use Jetpack Compose + Material 3 (colours follow the wallpaper on Android 12+; dark
mode supported). The sync path uses platform APIs only.

The sync logic (`CamSync.kt`) is a port of the GPS and photo parts of `sync.py`:
- finished GPS files and past day folders are remembered, so repeat syncs stay fast;
- growing GPS files are fetched again only when their size changes;
- only GET and HEAD requests are sent to the camera.

## Upload to the Pi

After every sync (and on **Upload now**) a background job sends new and grown GPS files, then
photos newest first, to `receiver.py` on the Pi over Tailscale (DESIGN.md §2.5):
- only to a Tailscale address (`100.64.0.0/10` or `*.ts.net`), and only while the phone's VPN is up;
  otherwise it waits and retries with backoff, never falling back;
- HTTPS pinned to the Pi certificate's fingerprint, plus the token;
- GPS on any network; photos only on Wi-Fi/unmetered unless allowed on mobile data;
- `uploaded.json` in the data folder remembers what the Pi acknowledged, so repeats send only
  what's new. A rejected token or changed certificate stops uploads until the settings are fixed.

**Tailscale and the camera:** Tailscale's VPN blocks the app's traffic on the camera Wi-Fi while it
covers the app, so a sync pauses Tailscale and turns it back on right after (Settings → "Pause
Tailscale during sync", on by default; DESIGN.md §2.5.7). While paused, a notification has a
**Resume Tailscale** button. If the app crashes mid-sync, Tailscale comes back when the app is
opened, or by itself within about 10 minutes.

## Status

- Confirmed on one phone with the real camera:
  - tap → join → sync works, and repeat taps fetch only the new files;
  - after pairing once, there's no "Connect?" prompt.
- If Wi-Fi is off, a tap opens the Wi-Fi settings page. Apps can't switch Wi-Fi on themselves. Turn
  it on and go back, and the sync starts. The settings page is used instead of the Wi-Fi quick
  panel, because on some phones the panel shows no switch.
- Cancel works in the Connecting dialog and on Home. Tested with the mock camera, including mid-
  download; not yet with the real camera.
- Not tested on the real camera yet:
  - a long photo backlog synced over several taps;
  - switching the ignition off mid-sync;
  - whether the phone returns to its normal network afterwards.
- Pausing Tailscale during a sync: confirmed in a real sync with the camera (paused, synced,
  resumed, uploaded), plus crash and notification-button tests without the car.
- Upload to the Pi: confirmed on one phone over Tailscale to a real Pi. It waited while the VPN was
  off, then sent a GPS file and ~580 photos (~21 MB); files the Pi already had were answered "already
  stored", and a repeat found nothing pending. Also tested with the mock camera and a local receiver.
- A tap with the phone locked (screen on) works only on phones with a lock-screen NFC setting
  (log: `sync requested (nfc, phone locked)`).

## Build and install

```
bash build.sh build      # -> app/build/outputs/apk/debug/app-debug.apk
bash build.sh install    # phone connected over adb
```

Requires Android 10 or later.

### Testing without the car (mock camera, debug builds)

```
python3 tools/mockcam.py 18091 &                                  # synthetic files only
MOCK_URL=http://127.0.0.1:18091 bash android/build.sh test        # engine tests on the laptop
adb reverse tcp:18091 tcp:18091                                   # phone's 127.0.0.1:18091 -> laptop
adb shell am start -n io.github.ivivek.dashcamsync/.TapActivity --es mock 127.0.0.1:18091   # use the mock
adb shell am start -n io.github.ivivek.dashcamsync/.TapActivity                              # sync (like a tap)
adb shell am start -n io.github.ivivek.dashcamsync/.TapActivity --es mock ""                 # back to the real camera
```

Uploads against a local receiver (throwaway certificate and token, in `receiver-dev/`):

```
python3 tools/devreceiver.py 18443 &
RECEIVER_PAIRING=$PWD/receiver-dev/pairing.env bash android/build.sh test   # uploader tests
adb reverse tcp:18443 tcp:18443
bash tools/devpair.sh             # pairs the phone with it (debug build, mock camera mode only)
adb shell am start -n io.github.ivivek.dashcamsync/.TapActivity --es upload ""   # uploads off
```

In mock-camera mode the app uploads only `footage-mock/` and only to `127.0.0.1`; with the real
camera, only real data and only over Tailscale. The two never mix.

Mock syncs fake a 5 s camera join. `MOCK_DELAY=1 python3 tools/mockcam.py 18091` makes every
response slow, like a weak link, which gives you time to try Cancel. Mock syncs go to `files/footage-mock/`, separate from real data. Switching between the mock and
the real camera clears the last result shown on the home screen.

## Use

1. The setup screen opens on first launch. Enter the camera Wi-Fi name and password.
2. With the car on, tap **Pair camera** and pick the camera from the system dialog. You only do
   this once.
3. Tap **Write sticker** and hold a blank NTAG213/215 sticker to the phone.
4. Phone settings: the setup screen checks NFC, notifications and background sync. If your phone
   has **Require device unlock for NFC**, turn it off.
5. Unlock the phone and tap the sticker. With the screen on and the phone locked, the tap works
   only on phones that offer that setting. On phones with a fingerprint sensor in the power button,
   unlocking is a single press. Many phones, for example some running Android 13, have no such setting and read tags only when
   unlocked.

**Sync now** on the home screen runs the same steps without the sticker.
