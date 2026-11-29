# Dashcam Sync (Android)

Goal: replace the garage Pi with the phone. You park, tap the phone on an NFC sticker, the phone
pulls the new GPS tracks and photos from the camera, and a notification says when it's done. You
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

The sync logic (`CamSync.kt`) is a port of the GPS and photo parts of `sync.py`:
- finished GPS files and past day folders are remembered, so repeat syncs stay fast;
- growing GPS files are fetched again only when their size changes;
- only GET and HEAD requests are sent to the camera.

## Open questions

| Question | Where to see the answer |
|---|---|
| Does a tag tap work with the phone locked (screen on)? Depends on the phone, see below | Log: `NFC tap received (phone locked)` |
| After pairing once, does joining need a "Connect?" popup? | You see a popup on screen, or you don't |
| How long does joining take? | Notification: `Joined camera in N s` |
| Does the phone return to its normal Wi-Fi/mobile data afterwards? | Check the status bar |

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

Mock syncs go to `files/footage-mock/`, separate from real data.

```
```

## Use

1. Enter the camera Wi-Fi name and password, then tap **Save**.
2. With the car on, tap **Pair camera** and pick the camera from the system dialog. You only do
   this once.
3. Tap **Write NFC tag** and hold a blank NTAG213/215 sticker to the phone.
4. Phone settings: turn NFC on, and if your phone has the option, turn off **Require device unlock
   for NFC**.
5. Unlock the phone and tap the sticker. With the screen on and the phone locked, the tap works
   only on phones that offer that setting. On phones with a fingerprint sensor in the power button,
   unlocking is a single press. Many phones, for example some running Android 13, have no such setting and read tags only when
   unlocked.

**Test now** runs the same steps without the tag. Settings: the time limit per sync, and photos
on or off.
