# Pattern Projector Android Offline App

This source builds a self-contained Android APK that bundles the static Pattern Projector site
and serves it locally. It includes a one-button, camera-driven calibration flow for a 12×12 mat.

## Build

Requirements: Android SDK platform 34, Build Tools 35.0.0, JDK 11+, and the ARMv7 native capture
library in `native/armeabi-v7a/` (included). Set `ANDROID_HOME` if the SDK is not at
`$HOME/android-sdk`, then run:

```sh
./build.sh pattern-projector.apk
```

The signed APK is written under `build/`. The script creates a local debug keystore on first use;
that keystore is intentionally ignored by Git and should not be shared. This is a debug build, not
a release-signing setup.

The web app is bundled in `assets/www/`. The camera bridge uses the included ARMv7 `libvcapture.so`
and talks to the device's V4L2 camera at `/dev/video0`.

## Automatic calibration

The **Auto-calibrate** button:

1. Ignores saved calibration points, projects white, and detects the mat's printed black alignment
   box with the camera.
2. Measures a screen-to-camera mapping from projected reference marks, then derives fresh points
   from the detected box and fitted 12×12 lattice target.
3. Uses five camera samples per measurement, runs four marker-refinement rounds, and performs up to
   two final interior-lattice correction passes.

Saved calibration is mirrored by the native app and persists across app restarts and APK updates.
The local HTTP server uses a fixed port so its WebView storage origin remains stable. It also exposes
LAN upload/camera endpoints on that port; use only on a trusted local network and do not forward the
port to the public internet.
