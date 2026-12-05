# Blank Screen

A minimal full-screen Android app for a projector. It opens on black and has no visible controls,
text, or menus. The remote's **Up** arrow cycles black → white → warm white; **Down** cycles in
reverse. Warm white is `#FFDBA8`.

## Build

Requires Android SDK platform 34, Build Tools 35.0.0, and JDK 11+:

```sh
./build.sh
```

The debug APK is written to `build/blank-screen.apk`. The first build creates a local debug
keystore; it is ignored by Git and should not be shared. To deploy over an already-authorized ADB
connection:

```sh
adb install -r build/blank-screen.apk
adb shell am start -n com.magcubic.blankscreen/.MainActivity
```
