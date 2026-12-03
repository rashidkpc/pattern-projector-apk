# Native camera sources

- `vcapture_jni.c` is compiled by `../build.sh` when an Android NDK is available. It implements the
  V4L2/JNI bridge used by the APK. The checked-in ARMv7 shared library is a fallback for SDK-only
  builds.
- `vcapture.c` is a standalone V4L2 still-capture diagnostic utility. It is not linked into the APK.
  Build it with `./build-vcapture.sh`, then push the resulting `../build/vcapture` executable to the
  device with ADB. It accesses `/dev/video0` directly, so it is specific to Android/Linux devices
  that expose the camera through V4L2.
