package com.magcubic.patternprojector;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;

import java.io.ByteArrayOutputStream;

/**
 * Captures a still frame from the projector's UVC camera (V4L2 /dev/video0)
 * via JNI and encodes it as JPEG. The Android camera service is disabled on
 * this device, so we talk to the V4L2 device directly.
 */
public final class CameraBridge {
    private static boolean loaded = false;

    static {
        try {
            System.loadLibrary("vcapture");
            loaded = true;
        } catch (Throwable t) {
            loaded = false;
        }
    }

    private CameraBridge() {
    }

    public static boolean isAvailable() {
        return loaded;
    }

    /**
     * exposure < 0 keeps auto exposure; otherwise sets manual exposure value.
     * rotate is degrees counter-clockwise (0/90/180/270).
     */
    public static native byte[] captureNv21(int exposure, int rotate);

    public static native int lastWidth();

    public static native int lastHeight();

    public static synchronized byte[] captureJpeg(int quality, int exposure, int rotate) {
        if (!loaded) {
            return null;
        }
        // Capture raw and rotate here: the native rotate_nv21() reads out of bounds on
        // the bottom rows and can SIGSEGV. Same 90 deg CCW layout; out-of-range rows
        // are left black (the calibration square/markers are in the upper part).
        byte[] nv21 = captureNv21(exposure, 0);
        if (nv21 == null) {
            return null;
        }
        int sw = lastWidth();
        int sh = lastHeight();
        if (sw <= 0 || sh <= 0 || nv21.length < (long) sw * sh * 3 / 2) {
            return null;
        }
        int rot = ((rotate % 360) + 360) % 360;
        byte[] frame = nv21;
        int w = sw, h = sh;
        if (rot != 0) {
            int nw = (rot == 90 || rot == 270) ? sh : sw;
            int nh = (rot == 90 || rot == 270) ? sw : sh;
            byte[] dst = new byte[nw * nh * 3 / 2];
            for (int y = 0; y < nh; y++) {
                for (int x = 0; x < nw; x++) {
                    int sx, sy;
                    if (rot == 90) { sx = h - 1 - y; sy = x; }
                    else if (rot == 180) { sx = w - 1 - x; sy = h - 1 - y; }
                    else { sx = y; sy = w - 1 - x; }
                    if (sx >= 0 && sx < w && sy >= 0 && sy < h) {
                        dst[y * nw + x] = frame[sy * w + sx];
                    }
                }
            }
            int uw = w / 2, uh = h / 2;
            int nuw = (rot == 90 || rot == 270) ? uh : uw;
            int nuh = (rot == 90 || rot == 270) ? uw : uh;
            int srcUv = w * h;
            int dstUv = nw * nh;
            for (int y = 0; y < nuh; y++) {
                for (int x = 0; x < nuw; x++) {
                    int sx, sy;
                    if (rot == 90) { sx = uh - 1 - y; sy = x; }
                    else if (rot == 180) { sx = uw - 1 - x; sy = uh - 1 - y; }
                    else { sx = y; sy = uw - 1 - x; }
                    int di = dstUv + (y * nuw + x) * 2;
                    if (sx >= 0 && sx < uw && sy >= 0 && sy < uh) {
                        int si = srcUv + (sy * uw + sx) * 2;
                        dst[di] = frame[si];
                        dst[di + 1] = frame[si + 1];
                    } else {
                        dst[di] = (byte) 128;
                        dst[di + 1] = (byte) 128;
                    }
                }
            }
            frame = dst;
            w = nw;
            h = nh;
        }
        try {
            YuvImage img = new YuvImage(frame, ImageFormat.NV21, w, h, null);
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 16);
            img.compressToJpeg(new Rect(0, 0, w, h), quality, out);
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }
}
