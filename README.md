# MusePilot for Android

[日本語](README.ja.md)

Android port of [MuseDive for iPhone](https://github.com/notef-neighbor/musedive-iphone).

Connects your Android phone directly to your Muse agent over the Muse Gadget Noise XX WebSocket protocol. Unlike the iPhone version, **no ESP32 board or external Bluetooth HID hardware is required** — Android's native `AccessibilityService` handles UI tree reading, screenshots (Android 11+), taps, swipes, Japanese/English/emoji text input, and app launching directly on-device.

> **Verified on real hardware (Pixel 8a / Android 16):** on-device BLE Community Pairing v5, direct Noise XX connection to Muse production VM, and remote screen control.

## Features

- **Muse Gadget Noise XX Protocol (`MuseBridge` / `MuseNoise`)**:
  - `Noise_XX_25519_AESGCM_SHA256` handshake + chunked protobuf transport over `wss://hatch.metaaivm.com/v1/noise`
  - Automatic VM discovery (`/fetch_vms`), token refresh (`/device_token/refresh`), and `/fs/upload` for full-resolution JPEG screenshots
  - Encrypted credential storage via `EncryptedSharedPreferences` + optional `cacheDir/muse-pairing.json` staging
- **Full MusePilot Command Set**:
  - `phone.screen`, `camera.capture`, `phone.tap`, `phone.type`, `phone.key`, `phone.swipe`, `phone.open`, `phone.home`, `phone.back`, `phone.run` (`ADVPILOT 1`), `device.health`, `device.guide`
- **Voice Talk, Floating Overlay & Animated Pointer**:
  - Draggable floating Muse button (`TYPE_ACCESSIBILITY_OVERLAY`, no extra overlay permission required) — tap from any app to speak to Muse (`/chat/stream` + `/chat/subscribe`), hear spoken replies via `TextToSpeech`, and see a top voice-waveform / status banner
  - Animated orange Muse pointer & tap ripple that glides to tap/swipe targets (automatically hidden during screenshots)
  - Voice chat is posted to a dedicated Muse side chat (created automatically on first use) instead of the main chat, keeping all MusePilot conversation in one thread
- **Instrument-Style Jetpack Compose UI**:
  - Light & Dark themes matching `musedive-iphone/docs/DESIGN.md`
  - English & Japanese localization (`values` / `values-ja`)
  - Setup checklist, Muse Link JSON importer, Diagnostics, Click Test, and local `ADVPILOT 1` Plan Test

## Build & Test

```sh
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Setup on Android

1. **Install the APK**:
   - Download `app-debug.apk` directly on Android from [GitHub Releases (`latest-debug`)](https://github.com/tomorrow56/MusePilot-for-Android/releases/tag/latest-debug) and open it to install, **or**
   - Install from a PC via `adb install app/build/outputs/apk/debug/app-debug.apk`.
2. Open **MusePilot → Setup**:
   - **01 (Accessibility Service)**: Enable **MusePilot Controller** in Android Accessibility Settings.
     - **Android 13–16 Restricted Settings note (when installed from Chrome / outside Google Play)**:
       1. First tap **Settings → Accessibility → MusePilot Controller** once so Android shows the *"Restricted setting / App was denied access"* dialog.
       2. Then open **Settings → Apps → All apps → MusePilot** (App Info) and enable **Allow restricted settings** (at the bottom of App Info on Android 15/16, or under the top-right `⋮` menu on Android 13/14).
       3. Return to **Settings → Accessibility → MusePilot Controller** and turn it on.
       4. *(Alternative via PC)* `adb shell appops set gg.neighbor.musedive ACCESS_RESTRICTED_SETTINGS allow` (or installing via `adb install` avoids Restricted Settings altogether).
   - **02 (Notifications)**: Allow notifications (Android 13+) for the foreground service.
   - **03 (Muse Link)**: Pair directly via BLE:
     1. Issue an SDK token (`mgst_...`) at [gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens). *(Tokens are shown only once at creation; save it in a note or password manager, or issue a new one if lost.)*
     2. Paste the token into **BLE pairing (on-device)** and tap **Start BLE pairing** (grant Bluetooth permissions when prompted). Confirm the status shows `Advertising as MuseGadgetXXXXXX`.
     3. Because a phone's Bluetooth chip cannot scan its own BLE advertisement, open the **Muse app on a second device** (another phone/tablet), go to **Settings → Devices → Developer mode → Allow community devices → `+`**, and select `MuseGadgetXXXXXX`. Credentials are verified against `/fetch_vms` and saved directly to `EncryptedSharedPreferences` on the Android device (the second device is only needed for this one-time pairing).
     4. *(Optional alternative)* You can still paste an existing `muse-pairing.json` or stage it via `adb` for debug builds:
        ```sh
        adb shell "run-as gg.neighbor.musedive sh -c 'cat > cache/muse-pairing.json'" < muse-pairing.json
        adb shell am force-stop gg.neighbor.musedive
        adb shell am start -n gg.neighbor.musedive/.MainActivity
        ```
   - **04 (Microphone)**: Allow `RECORD_AUDIO` so you can tap the floating Muse button (or the face on Home) to give voice instructions directly from any app.
3. Return to Home and tap **Prepare and wait**. Once it shows **Waiting for instructions**, tap the floating Muse button on any screen (or ask Muse from the Muse app) to speak instructions — Muse will show its status banner, glide the orange Muse pointer to operate apps, and speak its reply aloud.

## Security Note

While **Waiting for instructions**, MusePilot accepts actions from your paired Muse agent. Open MusePilot and tap **Stop** to end control.

## License

Apache 2.0. Portions translated from [MuseDive for iPhone](https://github.com/notef-neighbor/musedive-iphone) and Meta's [Muse Gadget SDK](https://github.com/facebookincubator/muse-gadget-sdk).
