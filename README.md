# Phone Mic for Handy (Android)

Low-latency Android companion microphone for the [Handy Remote Phone Mic fork](https://github.com/imesha10/Handy) — zero Windows audio drivers required.

## Features

- **Material 3 Dynamic Color UI** (Android 12+, `minSdk 31`, `targetSdk 35`)
- **USB Priority + Automatic Wi-Fi Fallback:** Connects over USB (`127.0.0.1:55123` via `adb reverse`) automatically when plugged in, or discovers your PC over home Wi-Fi (`UDP 55124` → `TCP 55123`) with seamless live USB ↔ Wi-Fi failover.
- **48 kHz 16-bit Mono Low-Latency Capture:** Runs inside an Android 14+ compliant `microphone` Foreground Service with persistent notification controls (Mute/Resume, Disconnect).
- **Remote Handy Dictation Trigger:** Trigger dictation straight from your phone using **Tap-to-Toggle** or **Hold-to-Talk**.
- **Smart USB Setup Helper:** Automatically detects Developer Options, USB Debugging, and ADB authorization timeout state and jumps straight to the highlighted Android Settings row.
- **In-App Release Update Checker:** Checks GitHub Releases for newer signed APKs so updates install right over the existing app.

## Installation

1. Download the latest signed `.apk` from [Releases](https://github.com/imesha10/phone-mic-android/releases).
2. Install on any Android 12+ phone.
3. On your Windows PC, install [Handy (Remote Phone Mic Edition)](https://github.com/imesha10/Handy/releases) and select **`Remote Phone Mic`** in Handy's Microphone settings.
4. Open **Phone Mic for Handy** and tap **Connect**!

See [PROTOCOL.md](PROTOCOL.md) for the exact wire protocol specification.
