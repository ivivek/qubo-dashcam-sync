# Dashcam Sync (Android): spike

Goal: replace the garage Pi with the phone. You park, tap the phone on an NFC sticker, the phone
pulls the new GPS tracks and photos from the camera, and a notification says when it's done. You
don't need to open or unlock anything.

**This version is a feasibility test only.** A tap joins the camera Wi-Fi, lists the card's root
folder, leaves the Wi-Fi, and shows the result. It downloads nothing yet.

## What it checks

| Question | Where to see the answer |
|---|---|
| Does a tag tap work with the phone locked (screen on)? Depends on the phone, see below | Log: `NFC tap received (phone locked)` |
| After pairing once, does joining need a "Connect?" popup? | You see a popup on screen, or you don't |
| How long does joining take? Does the camera answer while mobile data is on? | Notification: `✅ Camera OK: joined in N s …` |
| Does the phone return to its normal Wi-Fi/mobile data afterwards? | Check the status bar |

## Build and install

```
bash build.sh build      # -> app/build/outputs/apk/debug/app-debug.apk
bash build.sh install    # phone connected over adb
```

Requires Android 10 or later.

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

**Test now** runs the same steps without the tag.
