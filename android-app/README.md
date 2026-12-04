# Pattern Projector Android Offline App

This source builds a self-contained Android APK that bundles the static Pattern Projector site
and serves it locally. It includes a one-button, camera-driven calibration flow for a 12×12 mat.

## Build

To refresh the Android app's bundled website after changing the web source, run this from any
directory:

```sh
./android-app/update-web-assets.sh
```

It runs the static Next.js export and syncs it into `assets/www/` (omitting the unused 17 MB
`demo.gif`). This requires the web dependencies (`npm ci`) and `rsync`.

Requirements for the APK build: Android SDK platform 34, Build Tools 35.0.0, and JDK 11+. Set
`ANDROID_HOME` if the SDK is not at `$HOME/android-sdk`, then run from the repository root:

```sh
./android-app/build.sh
```

The signed APK is written under `build/`. When an Android NDK is available (set `ANDROID_NDK_HOME` or
`ANDROID_NDK_ROOT`, or install it under `$ANDROID_HOME/ndk/`), the script compiles
`native/vcapture_jni.c` into the ARMv7 camera library as part of the build. Without an NDK it uses the
checked-in ARMv7 library in `native/armeabi-v7a/`. The script creates a local debug keystore on first
use; that keystore is intentionally ignored by Git and should not be shared. This is a debug build,
not a release-signing setup.

The web app is bundled in `assets/www/`, so the APK build does not need Node.js or network access. The
camera bridge talks directly to the device's V4L2 camera at `/dev/video0` (the Android camera service
is disabled on the target projector).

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

The app's LAN endpoints have no authentication; use them only on a trusted local network. The host
experiments in `../tools/camera-calibration/` are optional; the normal auto-calibration flow runs
on-device.

When a LAN upload replaces an already-loaded file, the app keeps the current projection transform
(including translation and rotation). First uploads still use the normal initial centering.
