package com.magcubic.patternprojector;

import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * On-device, camera-driven auto-calibration. Saved/user points are deliberately not
 * read: find the printed box first, measure a temporary screen-camera mapping, derive
 * fresh target points from the box/lattice, then refine those points over several rounds.
 */
public class AutoCalibrator {
    private static final String TAG = "AutoCal";

    // Full-lattice fit from the mat's 12x12 printed grid, expressed in the detected
    // alignment square's normalized frame. Fitted from all 11 interior lines per axis,
    // not copied from the historical manual correction.json.
    private static final double[][] GRID_NORM = {
            {0.01010, 0.01187}, {0.98871, 0.01185},
            {0.98888, 0.98721}, {0.00998, 0.98721}
    };
    private static final double[][] UNIT = {{0, 0}, {1, 0}, {1, 1}, {0, 1}};

    // Independent bootstrap pattern. Never seed calibration from persisted/user points.
    // The marker page has the same 960x540 CSS viewport as the app.
    private static final double[][] BOOTSTRAP_MARKERS = {
            {260, 80}, {700, 80}, {700, 460}, {260, 460}
    };
    private static final int REFINEMENT_ROUNDS = 4;
    private static final int FRAME_SAMPLES = 5;

    private final MainActivity act;

    public AutoCalibrator(MainActivity act) {
        this.act = act;
    }

    public void start() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    ok = runCal();
                } catch (Exception e) {
                    Log.e(TAG, "auto-cal failed", e);
                }
                act.autoCalDone(ok);
            }
        }).start();
    }

    private static class Frame {
        byte[] y;
        int w, h;
    }

    private boolean runCal() throws Exception {
        // Stage 1: ignore the saved projection completely and find the physical target.
        // Project a white page so the printed black square is lit by the projector
        // itself (works with the room lights off).
        act.loadAutocal("white=1");
        sleep(2500);
        double[][] square = null;
        int[] exposures = {30, 60, 40, 90, 20, 120, 160, 200};
        for (int e : exposures) {
            List<double[][]> quads = new ArrayList<>();
            for (int k = 0; k < FRAME_SAMPLES; k++) {
                Frame f = capture(e);
                if (f != null) {
                    double[][] q = detectSquare(f);
                    if (q != null) quads.add(q);
                }
            }
            if (!quads.isEmpty()) {
                square = averageQuads(quads);
                Log.i(TAG, "square at exposure " + e + " (" + quads.size() + " frames)");
                break;
            }
        }
        if (square == null) {
            Log.w(TAG, "square not found");
            return false;
        }

        Log.i(TAG, "square " + fmt(square));
        double[] hSq = homography(square, UNIT);
        if (hSq == null) {
            Log.w(TAG, "square homography failed");
            return false;
        }
        double[] hSqInv = invert3(hSq);
        double[][] gridCam = new double[4][];
        for (int i = 0; i < 4; i++) {
            gridCam[i] = apply(hSqInv, GRID_NORM[i]);
        }
        Log.i(TAG, "gridCam " + fmt(gridCam));

        // Stage 2: project known markers at fixed screen positions. Their camera
        // observations establish screen<->camera mapping without consulting old points.
        double[][] bootstrap = captureGlobalMarkers(BOOTSTRAP_MARKERS);
        if (bootstrap == null) {
            Log.w(TAG, "bootstrap markers not found");
            return false;
        }
        double[] hBootstrap = homography(bootstrap, BOOTSTRAP_MARKERS);
        if (hBootstrap == null) {
            Log.w(TAG, "bootstrap homography failed");
            return false;
        }
        double[][] current = new double[4][];
        double[] cameraToCss = hBootstrap;
        for (int i = 0; i < 4; i++) {
            current[i] = apply(hBootstrap, gridCam[i]);
        }
        Log.i(TAG, "bootstrap markers " + fmt(bootstrap));
        Log.i(TAG, "bootstrap points " + fmt(current));

        // Stage 3: refine over several rounds around the camera-derived target. This phase starts
        // from the box + fixed-marker solution, never from the user's saved calibration.
        for (int r = 0; r < REFINEMENT_ROUNDS; r++) {
            // Place markers just outside the newly computed target corners (on the mat,
            // not on the printed design).
            double[][] markerCss = outward(current, 30);
            // Predict where the markers should land in the camera, so a stray bright
            // blob (e.g. a grid line) cannot be mistaken for a marker.
            double[] hCss = homography(current, square);
            double[][] expected = new double[4][];
            for (int i = 0; i < 4; i++) expected[i] = apply(hCss, markerCss[i]);

            double[][] markers = null;
            int[] markerExposures = {60, 90, 120};
            for (int attempt = 0; attempt < markerExposures.length && markers == null; attempt++) {
                act.loadAutocal("on=1&p=" + join(markerCss));
                sleep(3200);
                List<double[][]> frames = new ArrayList<>();
                for (int k = 0; k < FRAME_SAMPLES; k++) {
                    Frame f = capture(markerExposures[attempt]);
                    if (f != null) {
                        double[][] m = detectMarkersAt(f, expected);
                        if (m != null) frames.add(m);
                    }
                }
                if (!frames.isEmpty()) markers = averageQuads(frames);
            }
            if (markers == null) {
                Log.w(TAG, "markers not found");
                return false;
            }
            Log.i(TAG, "markers " + fmt(markers));
            double[] h = homography(markers, markerCss);
            if (h == null) {
                Log.w(TAG, "refinement homography failed");
                return false;
            }
            cameraToCss = h;
            for (int i = 0; i < 4; i++) {
                current[i] = apply(h, gridCam[i]);
            }
            Log.i(TAG, "round " + r + " " + fmt(current));
        }

        // Final camera-only check against the mat's visible interior lattice. Apply
        // the corner result, capture the rendered grid, and refine from all 11 inner
        // lines in each direction (not just the four corners).
        current = refineWithLattice(current, cameraToCss);
        act.applyCalibration(pointsJson(current));
        return true;
    }

    private double[][] captureGlobalMarkers(double[][] markerCss) {
        int[] exposures = {60, 90, 120};
        for (int exposure : exposures) {
            act.loadAutocal("on=1&p=" + join(markerCss));
            sleep(3200);
            List<double[][]> frames = new ArrayList<>();
            for (int k = 0; k < FRAME_SAMPLES; k++) {
                Frame f = capture(exposure);
                if (f != null) {
                    double[][] markers = detectMarkersGlobal(f);
                    if (markers != null) frames.add(markers);
                }
            }
            if (!frames.isEmpty()) return averageQuads(frames);
        }
        return null;
    }

    private double[][] refineWithLattice(double[][] initial, double[] cameraToCss) {
        double[][] current = copyQuad(initial);
        for (int pass = 0; pass < 2; pass++) {
            act.applyCalibration(pointsJson(current));
            sleep(3200);
            Frame frame = captureAverage(240, FRAME_SAMPLES);
            if (frame == null) {
                Log.w(TAG, "lattice capture failed; keeping corner fit");
                break;
            }
            double[][] refined = fitLatticeCorrection(frame, current, cameraToCss);
            if (refined == null) {
                Log.w(TAG, "lattice fit unavailable; keeping current fit");
                break;
            }
            double maxDelta = 0;
            for (int i = 0; i < 4; i++) {
                maxDelta = Math.max(maxDelta,
                        Math.hypot(refined[i][0] - current[i][0], refined[i][1] - current[i][1]));
            }
            Log.i(TAG, "lattice pass " + pass + " delta="
                    + String.format(java.util.Locale.US, "%.2f", maxDelta)
                    + " points=" + fmt(refined));
            current = refined;
            if (maxDelta < 0.25) break;
        }
        return current;
    }

    private Frame captureAverage(int exposure, int samples) {
        int[] sum = null;
        int w = 0, h = 0, count = 0;
        for (int i = 0; i < samples; i++) {
            Frame frame = capture(exposure);
            if (frame == null) continue;
            if (sum == null) {
                w = frame.w;
                h = frame.h;
                sum = new int[w * h];
            }
            if (frame.w != w || frame.h != h) continue;
            for (int p = 0; p < sum.length; p++) sum[p] += frame.y[p] & 0xff;
            count++;
        }
        if (count < 2 || sum == null) return null;
        Frame avg = new Frame();
        avg.w = w;
        avg.h = h;
        avg.y = new byte[sum.length];
        for (int p = 0; p < sum.length; p++) avg.y[p] = (byte) (sum[p] / count);
        return avg;
    }

    private double[][] fitLatticeCorrection(Frame frame, double[][] cssPoints, double[] cameraToCss) {
        int w = frame.w, h = frame.h;
        double[] cssToCamera = invert3(cameraToCss);
        double[][] cameraCorners = new double[4][];
        for (int i = 0; i < 4; i++) cameraCorners[i] = apply(cssToCamera, cssPoints[i]);

        double left = (cameraCorners[0][0] + cameraCorners[3][0]) / 2.0;
        double right = (cameraCorners[1][0] + cameraCorners[2][0]) / 2.0;
        double top = (cameraCorners[0][1] + cameraCorners[1][1]) / 2.0;
        double bottom = (cameraCorners[2][1] + cameraCorners[3][1]) / 2.0;
        if (right <= left || bottom <= top) return null;

        int gridY0 = clamp((int) Math.round(bottom + 14), 2, h - 4);
        int gridY1 = clamp((int) Math.round(bottom + 86), gridY0 + 20, Math.min(325, h - 3));
        int sideL = clamp((int) Math.floor(left - 12), 2, w - 3);
        int sideR = clamp((int) Math.ceil(right + 12), sideL + 10, w - 3);
        int gridYMax = clamp((int) Math.round(bottom + 86), 30, Math.min(325, h - 3));

        double[] physicalXEnergy = new double[w];
        for (int x = 2; x < w - 2; x++) {
            double sum = 0;
            for (int y = gridY0; y < gridY1; y++) {
                int row = y * w;
                sum += Math.abs((frame.y[row + x + 1] & 0xff) - (frame.y[row + x - 1] & 0xff));
            }
            physicalXEnergy[x] = sum / Math.max(1, gridY1 - gridY0);
        }
        smooth(physicalXEnergy, 2);

        double[] physicalYEnergy = new double[gridYMax];
        int sideCount = sideL + (w - sideR);
        for (int y = 2; y < gridYMax - 2; y++) {
            double sum = 0;
            for (int x = 0; x < sideL; x++) {
                sum += Math.abs((frame.y[(y + 1) * w + x] & 0xff)
                        - (frame.y[(y - 1) * w + x] & 0xff));
            }
            for (int x = sideR; x < w; x++) {
                sum += Math.abs((frame.y[(y + 1) * w + x] & 0xff)
                        - (frame.y[(y - 1) * w + x] & 0xff));
            }
            physicalYEnergy[y] = sum / Math.max(1, sideCount);
        }
        smooth(physicalYEnergy, 2);

        double[][] matX = latticeLines(physicalXEnergy, left, right, 14.0, 18.0);
        double[][] matY = latticeLines(physicalYEnergy, top, bottom, 14.0, 18.0);
        if (matX == null || matY == null) return null;

        // Transform the canonical 12x12 pattern to CSS, then back into the camera
        // frame. This predicts each projected interior line independently of saved points.
        double[] unitToCss = homography(UNIT, cssPoints);
        if (unitToCss == null) return null;
        double[] projectedX = new double[13], projectedY = new double[13];
        projectedX[0] = left;
        projectedX[12] = right;
        projectedY[0] = top;
        projectedY[12] = bottom;

        double[] brightX = new double[w];
        int[][] rowBands = {
                {clamp((int) top + 7, 0, h), clamp((int) top + 62, 0, h)},
                {clamp((int) top + 112, 0, h), clamp((int) top + 145, 0, h)},
                {clamp((int) bottom - 24, 0, h), clamp((int) bottom - 6, 0, h)}
        };
        for (int x = 0; x < w; x++) {
            double sum = 0;
            for (int[] band : rowBands) {
                for (int y = band[0]; y < band[1]; y++) {
                    int value = frame.y[y * w + x] & 0xff;
                    if (value > 105) sum += value - 105;
                }
            }
            brightX[x] = sum;
        }

        double[] brightY = new double[h];
        int[][] colBands = {
                {clamp((int) left + 6, 0, w), clamp((int) left + 26, 0, w)},
                {clamp((int) left + 34, 0, w), clamp((int) left + 54, 0, w)},
                {clamp((int) right - 54, 0, w), clamp((int) right - 34, 0, w)},
                {clamp((int) right - 26, 0, w), clamp((int) right - 6, 0, w)}
        };
        for (int y = 0; y < h; y++) {
            double sum = 0;
            for (int[] band : colBands) {
                for (int x = band[0]; x < band[1]; x++) {
                    int value = frame.y[y * w + x] & 0xff;
                    if (value > 105) sum += value - 105;
                }
            }
            brightY[y] = sum;
        }

        for (int i = 1; i < 12; i++) {
            double[] cssV = apply(unitToCss, new double[]{i / 12.0, 0.5});
            double[] camV = apply(cssToCamera, cssV);
            projectedX[i] = localPeak(brightX, camV[0], 8);

            double[] cssH = apply(unitToCss, new double[]{0.5, i / 12.0});
            double[] camH = apply(cssToCamera, cssH);
            projectedY[i] = localPeak(brightY, camH[1], 8);
        }

        double[] fitX = fitAffine(projectedX, matX);
        double[] fitY = fitAffine(projectedY, matY);
        if (fitX == null || fitY == null) return null;
        double scaleX = fitX[0], scaleY = fitY[0];
        double rmsX = fitX[2], rmsY = fitY[2];
        if (scaleX < 0.90 || scaleX > 1.10 || scaleY < 0.90 || scaleY > 1.10
                || rmsX > 3.0 || rmsY > 3.0) {
            Log.w(TAG, "reject lattice fit scale=" + scaleX + "," + scaleY
                    + " rms=" + rmsX + "," + rmsY);
            return null;
        }

        double[][] refined = new double[4][];
        for (int i = 0; i < 4; i++) {
            double[] targetCamera = {
                    scaleX * cameraCorners[i][0] + fitX[1],
                    scaleY * cameraCorners[i][1] + fitY[1]
            };
            refined[i] = apply(cameraToCss, targetCamera);
        }
        Log.i(TAG, "lattice scales=" + String.format(java.util.Locale.US, "%.5f,%.5f", scaleX, scaleY)
                + " rms=" + String.format(java.util.Locale.US, "%.2f,%.2f", rmsX, rmsY)
                + " matX=" + fmt1(matX[0]) + " projectedX=" + fmt1(projectedX));
        return refined;
    }

    /** Find a periodic camera-grid lattice, then choose its 13 boundaries spanning the box. */
    private static double[][] latticeLines(double[] energy, double left, double right,
                                           double minPeriod, double maxPeriod) {
        double bestScore = -1;
        double bestPeriod = 0, bestPhase = 0;
        for (double period = minPeriod; period <= maxPeriod; period += 0.05) {
            for (double phase = 0; phase < period; phase += 0.25) {
                int n0 = (int) Math.ceil((2 - phase) / period);
                int n1 = (int) Math.floor((energy.length - 3 - phase) / period);
                double sum = 0;
                int count = 0;
                for (int n = n0; n <= n1; n++) {
                    int c = (int) Math.round(phase + n * period);
                    sum += Math.max(energy[c - 1], Math.max(energy[c], energy[c + 1]));
                    count++;
                }
                if (count >= 12 && sum / count > bestScore) {
                    bestScore = sum / count;
                    bestPeriod = period;
                    bestPhase = phase;
                }
            }
        }
        if (bestPeriod == 0) return null;
        double[] all = new double[energy.length / (int) Math.floor(bestPeriod) + 2];
        int count = 0;
        int n0 = (int) Math.ceil((2 - bestPhase) / bestPeriod);
        int n1 = (int) Math.floor((energy.length - 3 - bestPhase) / bestPeriod);
        for (int n = n0; n <= n1; n++) {
            int expected = (int) Math.round(bestPhase + n * bestPeriod);
            int peak = expected;
            for (int x = Math.max(1, expected - 2); x <= Math.min(energy.length - 2, expected + 2); x++) {
                if (energy[x] > energy[peak]) peak = x;
            }
            double delta = 0;
            double denom = energy[peak - 1] - 2 * energy[peak] + energy[peak + 1];
            if (Math.abs(denom) > 1e-6) {
                delta = Math.max(-0.5, Math.min(0.5,
                        0.5 * (energy[peak - 1] - energy[peak + 1]) / denom));
            }
            all[count++] = peak + delta;
        }
        if (count < 13) return null;
        int start = 0;
        double bestCost = Double.POSITIVE_INFINITY;
        for (int i = 0; i <= count - 13; i++) {
            double cost = Math.abs(all[i] - left) + Math.abs(all[i + 12] - right);
            if (cost < bestCost) { bestCost = cost; start = i; }
        }
        double[][] result = new double[2][];
        result[0] = new double[13];
        for (int i = 0; i < 13; i++) result[0][i] = all[start + i];
        result[1] = new double[]{bestPeriod, bestScore};
        return result;
    }

    /** Least-squares target = scale*projected + offset, over the 11 interior lines. */
    private static double[] fitAffine(double[] projected, double[][] physical) {
        if (projected.length != 13 || physical == null || physical.length == 0
                || physical[0].length != 13) return null;
        double sx = 0, sy = 0, sxx = 0, sxy = 0;
        for (int i = 1; i < 12; i++) {
            double x = projected[i], y = physical[0][i];
            sx += x; sy += y; sxx += x * x; sxy += x * y;
        }
        double n = 11, denom = n * sxx - sx * sx;
        if (Math.abs(denom) < 1e-9) return null;
        double scale = (n * sxy - sx * sy) / denom;
        double offset = (sy - scale * sx) / n;
        double err2 = 0;
        for (int i = 1; i < 12; i++) {
            double e = physical[0][i] - (scale * projected[i] + offset);
            err2 += e * e;
        }
        return new double[]{scale, offset, Math.sqrt(err2 / n)};
    }

    private static double localPeak(double[] profile, double expected, int radius) {
        int center = (int) Math.round(expected);
        int lo = Math.max(1, center - radius), hi = Math.min(profile.length - 2, center + radius);
        int peak = lo;
        for (int x = lo + 1; x <= hi; x++) if (profile[x] > profile[peak]) peak = x;
        double denom = profile[peak - 1] - 2 * profile[peak] + profile[peak + 1];
        double delta = 0;
        if (Math.abs(denom) > 1e-6) delta = Math.max(-0.5, Math.min(0.5,
                0.5 * (profile[peak - 1] - profile[peak + 1]) / denom));
        return peak + delta;
    }

    private static void smooth(double[] values, int radius) {
        double[] copy = values.clone();
        for (int i = radius; i < values.length - radius; i++) {
            double sum = 0;
            for (int j = -radius; j <= radius; j++) sum += copy[i + j];
            values[i] = sum / (2 * radius + 1);
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double[][] copyQuad(double[][] points) {
        double[][] copy = new double[points.length][];
        for (int i = 0; i < points.length; i++) copy[i] = points[i].clone();
        return copy;
    }

    private static String fmt1(double[] values) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(java.util.Locale.US, "%.1f", values[i]));
        }
        return sb.append(']').toString();
    }

    // ---- capture -------------------------------------------------------

    private Frame capture(int exposure) {
        // Capture raw (no native rotation): libvcapture's rotate_nv21() reads out of
        // bounds on the bottom rows and can SIGSEGV under rapid captures. Rotate the
        // Y plane here using the same 90 deg CCW layout; out-of-range bottom rows are
        // left black (the square and markers are all in the top of the frame).
        byte[] nv = CameraBridge.captureNv21(exposure, 0);
        if (nv == null) return null;
        int sw = CameraBridge.lastWidth();
        int sh = CameraBridge.lastHeight();
        if (sw <= 0 || sh <= 0 || nv.length < sw * sh) return null;
        int nw = sh, nh = sw;
        Frame f = new Frame();
        f.w = nw;
        f.h = nh;
        f.y = new byte[nw * nh];
        for (int y = 0; y < nh; y++) {
            int sx = (sh - 1) - y;
            if (sx < 0) continue;
            int dst = y * nw;
            for (int x = 0; x < nw; x++) {
                f.y[dst + x] = nv[x * sw + sx];
            }
        }
        return f;
    }

    // ---- square detection (downsample + components + edge refine) ------

    private double[][] detectSquare(Frame f) {
        int ds = 4;
        int dw = f.w / ds, dh = f.h / ds;
        int[] small = new int[dw * dh];
        for (int y = 0; y < dh; y++) {
            for (int x = 0; x < dw; x++) {
                int sum = 0;
                for (int yy = 0; yy < ds; yy++) {
                    int row = (y * ds + yy) * f.w + x * ds;
                    for (int xx = 0; xx < ds; xx++) {
                        sum += f.y[row + xx] & 0xff;
                    }
                }
                small[y * dw + x] = sum / (ds * ds);
            }
        }
        int[] label = new int[dw * dh];
        int[] stack = new int[dw * dh];
        int minArea = (int) (0.03 * dw * dh), maxArea = (int) (0.20 * dw * dh);
        int bestScore = -1;
        int bx0 = 0, by0 = 0, bx1 = 0, by1 = 0;

        // Try several thresholds: a projected white page makes the square very dark
        // against a bright mat, while in ambient light the contrast is lower.
        int[] thresholds = {50, 70, 90, 110, 130, 150};
        for (int thr : thresholds) {
            Arrays.fill(label, -1);
            for (int i = 0; i < small.length; i++) {
                if (small[i] >= thr || label[i] >= 0) continue;
                int sp = 0;
                stack[sp++] = i;
                label[i] = i;
                int area = 0, x0 = dw, y0 = dh, x1 = 0, y1 = 0;
                while (sp > 0) {
                    int p = stack[--sp];
                    int x = p % dw, y = p / dw;
                    area++;
                    if (x < x0) x0 = x;
                    if (x > x1) x1 = x;
                    if (y < y0) y0 = y;
                    if (y > y1) y1 = y;
                    if (x > 0 && small[p - 1] < thr && label[p - 1] < 0) { label[p - 1] = i; stack[sp++] = p - 1; }
                    if (x < dw - 1 && small[p + 1] < thr && label[p + 1] < 0) { label[p + 1] = i; stack[sp++] = p + 1; }
                    if (y > 0 && small[p - dw] < thr && label[p - dw] < 0) { label[p - dw] = i; stack[sp++] = p - dw; }
                    if (y < dh - 1 && small[p + dw] < thr && label[p + dw] < 0) { label[p + dw] = i; stack[sp++] = p + dw; }
                }
                if (area < minArea || area > maxArea) continue;
                if (x0 <= 1 || y0 <= 1 || x1 >= dw - 2 || y1 >= dh - 2) continue;
                int ww = x1 - x0 + 1, hh = y1 - y0 + 1;
                double ar = Math.max(ww, hh) / (double) Math.min(ww, hh);
                if (ar > 1.3) continue;   // printed square is square; rejects desks/shadows
                double cx = (x0 + x1) / 2.0 / dw, cy = (y0 + y1) / 2.0 / dh;
                int score = (int) (area * (1.0 - 0.5 * (Math.abs(cx - 0.5) + Math.abs(cy - 0.5))));
                if (score > bestScore) {
                    bestScore = score;
                    bx0 = x0; by0 = y0; bx1 = x1; by1 = y1;
                }
            }
        }
        if (bestScore < 0) return null;

        double[][] q = {
                {bx0 * ds, by0 * ds},
                {(bx1 + 1) * ds, by0 * ds},
                {(bx1 + 1) * ds, (by1 + 1) * ds},
                {bx0 * ds, (by1 + 1) * ds}
        };
        return refineSquare(f, q);
    }

    private double[][] refineSquare(Frame f, double[][] q) {
        double[][] lines = new double[4][4];
        for (int i = 0; i < 4; i++) {
            double[] p1 = q[i], p2 = q[(i + 1) % 4];
            double dx = p2[0] - p1[0], dy = p2[1] - p1[1];
            double len = Math.hypot(dx, dy);
            if (len < 1) return q;
            dx /= len; dy /= len;
            double nx = -dy, ny = dx;
            double sx = 0, sy = 0, sxx = 0, sxy = 0, syy = 0;
            int n = 0;
            for (double t = len * 0.15; t < len * 0.85; t += 2) {
                double bx = p1[0] + dx * t, by = p1[1] + dy * t;
                double bestG = 0, bestU = 0;
                for (double u = -8; u <= 8; u += 0.5) {
                    int x = (int) Math.round(bx + nx * u), y = (int) Math.round(by + ny * u);
                    if (x < 1 || y < 1 || x >= f.w - 1 || y >= f.h - 1) continue;
                    int gx = (f.y[y * f.w + x + 1] & 0xff) - (f.y[y * f.w + x - 1] & 0xff);
                    int gy = (f.y[(y + 1) * f.w + x] & 0xff) - (f.y[(y - 1) * f.w + x] & 0xff);
                    double g = Math.abs(gx) + Math.abs(gy);
                    if (g > bestG) { bestG = g; bestU = u; }
                }
                if (bestG > 15) {
                    double ex = bx + nx * bestU, ey = by + ny * bestU;
                    n++; sx += ex; sy += ey; sxx += ex * ex; sxy += ex * ey; syy += ey * ey;
                }
            }
            if (n < 10) return q;
            double mx = sx / n, my = sy / n;
            double cxx = sxx / n - mx * mx, cxy = sxy / n - mx * my, cyy = syy / n - my * my;
            double theta = 0.5 * Math.atan2(2 * cxy, cxx - cyy);
            lines[i] = new double[]{mx, my, Math.cos(theta), Math.sin(theta)};
        }
        double[][] inter = new double[4][];
        for (int i = 0; i < 4; i++) {
            double[] ip = intersect(lines[i], lines[(i + 1) % 4]);
            if (ip == null) return q;
            inter[i] = ip;
        }
        // side i ∩ side i+1 gives corner i+1 -> TR,BR,BL,TL
        return new double[][]{inter[3], inter[0], inter[1], inter[2]};
    }

    /** Bright blobs nearest to the predicted marker positions. */
    private double[][] detectMarkersAt(Frame f, double[][] expected) {
        int w = f.w, h = f.h;
        boolean[] bright = new boolean[w * h];
        for (int i = 0; i < bright.length; i++) bright[i] = (f.y[i] & 0xff) > 180;
        int[] label = new int[w * h];
        Arrays.fill(label, -1);
        int[] stack = new int[w * h];
        int cap = 2000;
        double[][] cent = new double[cap][2];
        int nb = 0;
        for (int i = 0; i < bright.length; i++) {
            if (!bright[i] || label[i] >= 0) continue;
            int sp = 0;
            stack[sp++] = i;
            label[i] = i;
            int a = 0, x0 = w, y0 = h, x1 = 0, y1 = 0;
            long sx = 0, sy = 0;
            while (sp > 0) {
                int p = stack[--sp];
                int x = p % w, y = p / w;
                a++; sx += x; sy += y;
                if (x < x0) x0 = x; if (x > x1) x1 = x;
                if (y < y0) y0 = y; if (y > y1) y1 = y;
                if (x > 0 && bright[p - 1] && label[p - 1] < 0) { label[p - 1] = i; stack[sp++] = p - 1; }
                if (x < w - 1 && bright[p + 1] && label[p + 1] < 0) { label[p + 1] = i; stack[sp++] = p + 1; }
                if (y > 0 && bright[p - w] && label[p - w] < 0) { label[p - w] = i; stack[sp++] = p - w; }
                if (y < h - 1 && bright[p + w] && label[p + w] < 0) { label[p + w] = i; stack[sp++] = p + w; }
            }
            if (a < 80 || a > 2000) continue;
            int bw = x1 - x0 + 1, bh = y1 - y0 + 1;
            double fill = a / (double) (bw * bh);
            double ar = Math.max(bw, bh) / (double) Math.min(bw, bh);
            if (fill < 0.3 || ar > 2.5) continue;
            if (nb < cap) {
                cent[nb][0] = sx / (double) a;
                cent[nb][1] = sy / (double) a;
                nb++;
            }
        }
        if (nb < 4) return null;
        double[][] out = new double[4][];
        for (int c = 0; c < 4; c++) {
            int best = -1;
            double bd = 15; // px tolerance around the predicted position
            for (int b = 0; b < nb; b++) {
                double d = Math.hypot(cent[b][0] - expected[c][0], cent[b][1] - expected[c][1]);
                if (d < bd) { bd = d; best = b; }
            }
            if (best < 0) return null;
            out[c] = refineCentroid(f, cent[best][0], cent[best][1], 12);
        }
        return out;
    }

    private static double[][] averageQuads(List<double[][]> quads) {
        double[][] out = new double[4][];
        for (int i = 0; i < 4; i++) {
            double[] xs = new double[quads.size()];
            double[] ys = new double[quads.size()];
            for (int j = 0; j < quads.size(); j++) {
                xs[j] = quads.get(j)[i][0];
                ys[j] = quads.get(j)[i][1];
            }
            Arrays.sort(xs);
            Arrays.sort(ys);
            int mid = quads.size() / 2;
            double x = (quads.size() % 2 == 0) ? (xs[mid - 1] + xs[mid]) / 2 : xs[mid];
            double y = (quads.size() % 2 == 0) ? (ys[mid - 1] + ys[mid]) / 2 : ys[mid];
            out[i] = new double[]{x, y};
        }
        return out;
    }

    private static double[][] outward(double[][] pts, double off) {
        double cx = 0, cy = 0;
        for (double[] p : pts) { cx += p[0]; cy += p[1]; }
        cx /= 4; cy /= 4;
        double[][] out = new double[4][];
        for (int i = 0; i < 4; i++) {
            double dx = pts[i][0] - cx, dy = pts[i][1] - cy;
            double n = Math.hypot(dx, dy);
            if (n < 1) n = 1;
            out[i] = new double[]{pts[i][0] + dx / n * off, pts[i][1] + dy / n * off};
        }
        return out;
    }

    /** Global bright-blob detector for markers placed on the mat. */
    private double[][] detectMarkersGlobal(Frame f) {
        int w = f.w, h = f.h;
        boolean[] bright = new boolean[w * h];
        for (int i = 0; i < bright.length; i++) bright[i] = (f.y[i] & 0xff) > 180;
        int[] label = new int[w * h];
        Arrays.fill(label, -1);
        int[] stack = new int[w * h];
        int cap = 4000;
        double[][] cent = new double[cap][2];
        int[] area = new int[cap];
        int nb = 0;
        for (int i = 0; i < bright.length; i++) {
            if (!bright[i] || label[i] >= 0) continue;
            int sp = 0;
            stack[sp++] = i;
            label[i] = i;
            int a = 0, x0 = w, y0 = h, x1 = 0, y1 = 0;
            long sx = 0, sy = 0;
            while (sp > 0) {
                int p = stack[--sp];
                int x = p % w, y = p / w;
                a++; sx += x; sy += y;
                if (x < x0) x0 = x; if (x > x1) x1 = x;
                if (y < y0) y0 = y; if (y > y1) y1 = y;
                if (x > 0 && bright[p - 1] && label[p - 1] < 0) { label[p - 1] = i; stack[sp++] = p - 1; }
                if (x < w - 1 && bright[p + 1] && label[p + 1] < 0) { label[p + 1] = i; stack[sp++] = p + 1; }
                if (y > 0 && bright[p - w] && label[p - w] < 0) { label[p - w] = i; stack[sp++] = p - w; }
                if (y < h - 1 && bright[p + w] && label[p + w] < 0) { label[p + w] = i; stack[sp++] = p + w; }
            }
            if (a < 150 || a > 1500) continue;
            if (y0 > 315) continue;              // ignore the poster/ruler area
            int bw = x1 - x0 + 1, bh = y1 - y0 + 1;
            double fill = a / (double) (bw * bh);
            double ar = Math.max(bw, bh) / (double) Math.min(bw, bh);
            if (fill < 0.3 || ar > 2.5) continue;
            if (nb < cap) {
                cent[nb][0] = sx / (double) a;
                cent[nb][1] = sy / (double) a;
                area[nb] = a;
                nb++;
            }
        }
        if (nb < 4) return null;
        // take the 4 largest
        int[] order = new int[nb];
        for (int i = 0; i < nb; i++) order[i] = i;
        for (int i = 0; i < 4; i++) {
            int best = i;
            for (int j = i + 1; j < nb; j++) if (area[order[j]] > area[order[best]]) best = j;
            int t = order[i]; order[i] = order[best]; order[best] = t;
        }
        double[][] pts = new double[4][];
        for (int i = 0; i < 4; i++) {
            int b = order[i];
            pts[i] = refineCentroid(f, cent[b][0], cent[b][1], 12);
        }
        // order TL,TR,BR,BL by position
        Arrays.sort(pts, (p, q) -> Double.compare(p[1], q[1]));
        double[][] top = {pts[0], pts[1]};
        double[][] bot = {pts[2], pts[3]};
        if (top[0][0] > top[1][0]) { double[] t = top[0]; top[0] = top[1]; top[1] = t; }
        if (bot[0][0] > bot[1][0]) { double[] t = bot[0]; bot[0] = bot[1]; bot[1] = t; }
        return new double[][]{top[0], top[1], bot[1], bot[0]};
    }

    // ---- markers (threshold + components near square corners) ----------

    private double[][] detectMarkers(Frame f, double[][] square) {
        int w = f.w, h = f.h;
        boolean[] bright = new boolean[w * h];
        for (int i = 0; i < bright.length; i++) bright[i] = (f.y[i] & 0xff) > 180;
        int[] label = new int[w * h];
        Arrays.fill(label, -1);
        int[] stack = new int[w * h];
        int maxBlobs = 4000;
        double[][] cent = new double[maxBlobs][2];
        int[] area = new int[maxBlobs];
        int nb = 0;

        for (int i = 0; i < bright.length; i++) {
            if (!bright[i] || label[i] >= 0) continue;
            int sp = 0;
            stack[sp++] = i;
            label[i] = i;
            int a = 0, x0 = w, y0 = h, x1 = 0, y1 = 0;
            long sumx = 0, sumy = 0;
            while (sp > 0) {
                int p = stack[--sp];
                int x = p % w, y = p / w;
                a++; sumx += x; sumy += y;
                if (x < x0) x0 = x; if (x > x1) x1 = x;
                if (y < y0) y0 = y; if (y > y1) y1 = y;
                if (x > 0 && bright[p - 1] && label[p - 1] < 0) { label[p - 1] = i; stack[sp++] = p - 1; }
                if (x < w - 1 && bright[p + 1] && label[p + 1] < 0) { label[p + 1] = i; stack[sp++] = p + 1; }
                if (y > 0 && bright[p - w] && label[p - w] < 0) { label[p - w] = i; stack[sp++] = p - w; }
                if (y < h - 1 && bright[p + w] && label[p + w] < 0) { label[p + w] = i; stack[sp++] = p + w; }
            }
            if (a < 80 || a > 2000) continue;
            int bw = x1 - x0 + 1, bh = y1 - y0 + 1;
            double fill = a / (double) (bw * bh);
            double ar = Math.max(bw, bh) / (double) Math.min(bw, bh);
            if (fill < 0.3 || ar > 2.5) continue;
            if (nb < maxBlobs) {
                cent[nb][0] = sumx / (double) a;
                cent[nb][1] = sumy / (double) a;
                area[nb] = a;
                nb++;
            }
        }
        if (nb < 4) return null;

        double[][] out = new double[4][];
        for (int c = 0; c < 4; c++) {
            int best = -1;
            double bd = 1e9;
            for (int b = 0; b < nb; b++) {
                double d = Math.hypot(cent[b][0] - square[c][0], cent[b][1] - square[c][1]);
                if (d < 34 && d < bd) { bd = d; best = b; }
            }
            if (best < 0) return null;
            out[c] = refineCentroid(f, cent[best][0], cent[best][1], 12);
        }
        return out;
    }

    private double[] refineCentroid(Frame f, double cx, double cy, int r) {
        int x0 = Math.max(0, (int) cx - r), x1 = Math.min(f.w, (int) cx + r + 1);
        int y0 = Math.max(0, (int) cy - r), y1 = Math.min(f.h, (int) cy + r + 1);
        if (x1 <= x0 || y1 <= y0) return new double[]{cx, cy};
        int[] border = new int[(x1 - x0) * 2 + (y1 - y0) * 2];
        int bi = 0;
        for (int x = x0; x < x1; x++) {
            border[bi++] = f.y[y0 * f.w + x] & 0xff;
            border[bi++] = f.y[(y1 - 1) * f.w + x] & 0xff;
        }
        for (int y = y0; y < y1; y++) {
            border[bi++] = f.y[y * f.w + x0] & 0xff;
            border[bi++] = f.y[y * f.w + x1 - 1] & 0xff;
        }
        Arrays.sort(border);
        double bg = border[border.length / 2];
        double sw = 0, sx = 0, sy = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                double wgt = (f.y[y * f.w + x] & 0xff) - bg;
                if (wgt > 0) { sw += wgt; sx += wgt * x; sy += wgt * y; }
            }
        }
        if (sw <= 0) return new double[]{cx, cy};
        return new double[]{sx / sw, sy / sw};
    }

    // ---- math ----------------------------------------------------------

    private static double[] apply(double[] m, double[] p) {
        double w = p[0] * m[6] + p[1] * m[7] + m[8];
        if (Math.abs(w) < 1e-12) w = 1e-12;
        return new double[]{
                (p[0] * m[0] + p[1] * m[1] + m[2]) / w,
                (p[0] * m[3] + p[1] * m[4] + m[5]) / w};
    }

    private static double[] intersect(double[] l1, double[] l2) {
        double den = l1[2] * l2[3] - l1[3] * l2[2];
        if (Math.abs(den) < 1e-9) return null;
        double t = ((l2[0] - l1[0]) * l2[3] - (l2[1] - l1[1]) * l2[2]) / den;
        return new double[]{l1[0] + t * l1[2], l1[1] + t * l1[3]};
    }

    private static double[] homography(double[][] src, double[][] dst) {
        double[][] a = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double x = src[i][0], y = src[i][1], u = dst[i][0], v = dst[i][1];
            a[i][0] = x; a[i][1] = y; a[i][2] = 1;
            a[i][6] = -x * u; a[i][7] = -y * u; a[i][8] = u;
            a[i + 4][3] = x; a[i + 4][4] = y; a[i + 4][5] = 1;
            a[i + 4][6] = -x * v; a[i + 4][7] = -y * v; a[i + 4][8] = v;
        }
        for (int col = 0; col < 8; col++) {
            int piv = col;
            for (int r = col + 1; r < 8; r++) {
                if (Math.abs(a[r][col]) > Math.abs(a[piv][col])) piv = r;
            }
            double[] t = a[col]; a[col] = a[piv]; a[piv] = t;
            double d = a[col][col];
            if (Math.abs(d) < 1e-12) return null;
            for (int c = col; c <= 8; c++) a[col][c] /= d;
            for (int r = 0; r < 8; r++) {
                if (r == col) continue;
                double f = a[r][col];
                if (f == 0) continue;
                for (int c = col; c <= 8; c++) a[r][c] -= f * a[col][c];
            }
        }
        double[] m = new double[9];
        for (int i = 0; i < 8; i++) m[i] = a[i][8];
        m[8] = 1;
        return m;
    }

    private static double[] invert3(double[] m) {
        double a = m[0], b = m[1], c = m[2], d = m[3], e = m[4], f = m[5], g = m[6], h = m[7], i = m[8];
        double A = e * i - f * h, B = -(d * i - f * g), C = d * h - e * g;
        double D = -(b * i - c * h), E = a * i - c * g, F = -(a * h - b * g);
        double G = b * f - c * e, H = -(a * f - c * d), I = a * e - b * d;
        double det = a * A + b * B + c * C;
        if (Math.abs(det) < 1e-12) return new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        double id = 1.0 / det;
        return new double[]{A * id, D * id, G * id, B * id, E * id, H * id, C * id, F * id, I * id};
    }

    private static String pointsJson(double[][] p) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 4; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"x\":").append(p[i][0]).append(",\"y\":").append(p[i][1]).append('}');
        }
        return sb.append(']').toString();
    }

    private static String join(double[][] p) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(java.util.Locale.US, "%.1f,%.1f", p[i][0], p[i][1]));
        }
        return sb.toString();
    }

    private static String fmt(double[][] p) {
        StringBuilder sb = new StringBuilder();
        for (double[] d : p) sb.append(String.format(java.util.Locale.US, "(%.1f,%.1f) ", d[0], d[1]));
        return sb.toString();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
