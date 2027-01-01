# Development, Packaging & Testing (Android-only)

Requires JDK 21, Android SDK 34 (Build Tools 37.0.0), NDK 27.0.12077973, and CMake 3.22.1.
The native `tailremote_jni` library compiles `tailrtc/` plus the bundled minimal Mbed TLS.

## Build

```bash
cd android
./gradlew :app:assembleDebug
```

Output: `android/app/build/outputs/apk/debug/app-debug.apk`.

For a signed release build, place `keystore.properties` in `android/` with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`, then run `./gradlew :app:assembleRelease`.

## Web viewer tests

The embedded viewer assets under `web/` are copied to `android/app/src/main/assets/viewer/`. Run the Node-based unit tests from the repository root:

```bash
node --test tests/*.test.mjs
```

## Manual device check

1. Install the debug APK on two Android devices on the same LAN (or Tailscale network).
2. On the host device, tap "开始共享屏幕" and grant MediaProjection; optionally enable the Accessibility service for remote touch.
3. Read the URL and 6-character access code shown on the host screen.
4. On the viewer device, open the URL in Chrome, enter the access code, and verify: video renders at the reported resolution, tap/drag/wheel gestures work, and the host's "停止共享" stops the session.