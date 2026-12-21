# MusePilot for Android — agent notes

## Local environment (this machine)

- **JDK 17**: `export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home`
  (brew `openjdk@17`; also required by `sdkmanager`/`gradlew`)
- **Android SDK**: `~/Library/Android/sdk` — platform-35 + build-tools 35.0.0 installed;
  `sdkmanager` at `~/Library/Android/sdk/cmdline-tools/latest/bin/sdkmanager`;
  `adb` at `~/Library/Android/sdk/platform-tools/adb`
- `local.properties` points `sdk.dir` at the SDK (gitignored)

```sh
./gradlew testDebugUnitTest   # unit tests (~20)
./gradlew assembleDebug       # → app/build/outputs/apk/debug/app-debug.apk
```

## exFAT volume quirks (important)

The checkout lives on an **exFAT** volume — macOS materializes an AppleDouble
`._*` sidecar for every file (xattr `com.apple.provenance`), which breaks git
pack indexes and Android resource merging. Workarounds already in place:

- `.git` metadata relocated to APFS: `~/dev-gitdirs/MuseDive_Android.git`
  (the repo's `.git` is a pointer file — keep it)
- Build outputs symlinked to APFS: `app/build`, `build`, `.gradle` →
  `~/Library/Caches/musedive-android-build/`
- `.gitignore` covers `._*` and the symlink targets

If `._*` files regenerate in `app/src` or elsewhere (they break aapt2 when they
land inside `res/` or `build/` dirs), clean them:

```sh
find . -name "._*" -delete
```

If git reports `non-monotonic index ... ._pack-*.idx`, delete `._*` under
`~/dev-gitdirs/MuseDive_Android.git/objects/pack/` — should not happen now that
the git dir is on APFS.

## Protocol references

See `HANDOVER.ja.md` §5 for the Muse protocol notes (Noise XX, community
pairing v5, side-chat session, reply filter gotchas) and
`app/src/test/java/.../MusePairingTest.kt` for the official test vectors —
pairing logic changes must keep `MusePairingTest` green.
