# Phone Mic for Handy (Android)

Low-latency Android companion microphone for the [Handy Remote Phone Mic fork](https://github.com/imesha10/Handy) — zero Windows audio drivers required.

## Features

- **Material 3 Dynamic Color UI** (Android 12+, `minSdk 31`, `targetSdk 35`)
- **USB Priority + Automatic Wi-Fi Fallback:** Connects over USB (`127.0.0.1:55123` via `adb reverse`) automatically when plugged in, or discovers your PC over home Wi-Fi (`UDP 55124` → `TCP 55123`) with seamless live USB ↔ Wi-Fi failover.
- **Paired and Encrypted:** Pair the phone and PC once by comparing a 6-digit code. After that everything between them is encrypted, over Wi-Fi and USB, and each refuses any device it isn't paired with.
- **Sends Audio Only While You Dictate:** Whether you start from the phone or the PC. In between, the phone remembers the last 1.5 seconds so your first words aren't cut off, and sends none of it.
- **48 kHz 16-bit Mono Low-Latency Capture:** Runs inside an Android 14+ compliant `microphone` Foreground Service with persistent notification controls (Mute/Resume, Disconnect).
- **Remote Handy Dictation Trigger:** Trigger dictation straight from your phone using **Tap-to-Toggle** or **Hold-to-Talk**.
- **Smart USB Setup Helper:** Automatically detects Developer Options, USB Debugging, and ADB authorization timeout state and jumps straight to the highlighted Android Settings row.
- **In-App Release Update Checker:** Checks GitHub Releases for newer signed APKs so updates install right over the existing app.

## Installation

1. Download the latest signed `.apk` from [Releases](https://github.com/imesha10/phone-mic-android/releases).
2. Install on any Android 12+ phone.
3. On your Windows PC, install [Handy (Remote Phone Mic Edition)](https://github.com/imesha10/Handy/releases) and select **`Remote Phone Mic`** in Handy's Microphone settings.
4. In Handy's settings, under **General → Sound**, click **Pair a phone**.
5. Open **Phone Mic for Handy** and tap **Pair with Handy**. Both screens show the same 6-digit code: choose **Codes match** on each.

From then on they connect by themselves, over USB or Wi-Fi.

## Updating from 1.8.1 or earlier

Version 1.9.0 needs a Handy version that supports pairing, and the other way round. Update both apps, then pair them. Until both are updated they won't connect, and they tell you which one is behind. The PIN is gone; pairing replaces it.

See [PROTOCOL.md](PROTOCOL.md) for the exact wire protocol specification. The same file is in the Handy repository, and `.github/workflows/tests.yml` tests this app against Handy's real connection code.
