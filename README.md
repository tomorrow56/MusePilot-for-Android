# MuseDive for Android

[日本語](README.ja.md)

Android port of [MuseDive for iPhone](https://github.com/notef-neighbor/musedive-iphone).

Connects your Android phone directly to your Muse agent over the Muse Gadget Noise XX WebSocket protocol. Unlike the iPhone version, **no ESP32 board or external Bluetooth HID hardware is required** — Android's native `AccessibilityService` handles UI tree reading, screenshots (Android 11+), taps, swipes, Japanese/English/emoji text input, and app launching directly on-device.

## Features

- **Muse Gadget Noise XX Protocol (`MuseBridge` / `MuseNoise`)**:
  - `Noise_XX_25519_AESGCM_SHA256` handshake + chunked protobuf transport over `wss://hatch.metaaivm.com/v1/noise`
  - Automatic VM discovery (`/fetch_vms`), token refresh (`/device_token/refresh`), and `/fs/upload` for full-resolution JPEG screenshots
  - Encrypted credential storage via `EncryptedSharedPreferences` + optional `cacheDir/muse-pairing.json` staging
- **Full MuseDive Command Set**:
  - `phone.screen`, `camera.capture`, `phone.tap`, `phone.type`, `phone.key`, `phone.swipe`, `phone.open`, `phone.home`, `phone.back`, `phone.run` (`ADVPILOT 1`), `device.health`, `device.guide`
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

1. Install the APK (`adb install app/build/outputs/apk/debug/app-debug.apk`).
2. Open **MuseDive → Setup**:
   - **01**: Enable **MuseDive Controller** in Android Accessibility Settings.
   - **02**: Allow notifications (Android 13+) for the foreground service.
   - **03**: Open **Muse Link** and pair directly on-device via BLE:
     1. Issue an SDK token (`mgst_...`) at [gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens).
     2. Paste the token into **BLE pairing (on-device)** and tap **Start BLE pairing** (grant Bluetooth permissions when prompted).
     3. In the Muse app, go to **Settings → Devices → Developer mode → Allow community devices → `+`** and select your Android device. Credentials are verified against `/fetch_vms` and saved directly into `EncryptedSharedPreferences`.
     4. *(Optional alternative)* You can still paste an existing `muse-pairing.json` or stage it via `adb` for debug builds:
        ```sh
        adb shell "run-as gg.neighbor.musedive sh -c 'cat > cache/muse-pairing.json'" < muse-pairing.json
        adb shell am force-stop gg.neighbor.musedive
        adb shell am start -n gg.neighbor.musedive/.MainActivity
        ```
3. Return to Home and tap **Prepare and wait**.

## Security Note

While **Waiting for instructions**, MuseDive accepts actions from your paired Muse agent. Open MuseDive and tap **Stop** to end control.

## License

Apache 2.0. Portions translated from [MuseDive for iPhone](https://github.com/notef-neighbor/musedive-iphone) and Meta's [Muse Gadget SDK](https://github.com/facebookincubator/muse-gadget-sdk).
