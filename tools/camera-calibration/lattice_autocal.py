#!/usr/bin/env python3
"""Refine calibration by matching the full printed 12x12 lattice to the projection.

The projected grid and printed mat grid are both visible in one camera frame. The
11 internal vertical and horizontal lines provide correspondences; the four visible
corner handles only transfer the measured camera-space correction back to CSS.
"""
import argparse
import json
import os
import time
import urllib.request

import cv2
import numpy as np

BASE = os.environ.get("PP_BASE_URL", "http://127.0.0.1:8765").rstrip("/")


def get(path):
    with urllib.request.urlopen(BASE + path, timeout=20) as response:
        return response.read()


def post(path, value):
    request = urllib.request.Request(
        BASE + path,
        data=json.dumps(value).encode(),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=20) as response:
        return response.read()


def maybe_json(value):
    return json.loads(value) if isinstance(value, str) else value


def fit_lattice(energy, low=14.5, high=17.5):
    """Find repeated grid-line locations from a 1-D edge-energy profile."""
    best = None
    for period in np.arange(low, high + 1e-6, 0.05):
        for phase in np.arange(0, period, 0.2):
            n0 = int(np.ceil((3 - phase) / period))
            n1 = int(np.floor((len(energy) - 4 - phase) / period))
            values = []
            for n in range(n0, n1 + 1):
                center = int(round(phase + n * period))
                values.append(float(np.max(energy[center - 1:center + 2])))
            if len(values) < 12:
                continue
            score = float(np.mean(values))
            if best is None or score > best[0]:
                best = (score, period, phase, n0, n1)
    if best is None:
        raise RuntimeError("could not find the mat-grid period")

    _, period, phase, n0, n1 = best
    centers = []
    for n in range(n0, n1 + 1):
        expected = phase + n * period
        ix = int(round(expected))
        lo, hi = max(0, ix - 3), min(len(energy), ix + 4)
        local = energy[lo:hi]
        peak = lo + int(np.argmax(local))

        # Refine the edge peak to sub-pixel precision with a parabola.
        delta = 0.0
        if 0 < peak < len(energy) - 1:
            left, middle, right = energy[peak - 1:peak + 2]
            denom = left - 2 * middle + right
            if abs(denom) > 1e-6:
                delta = float(np.clip(0.5 * (left - right) / denom, -0.5, 0.5))
        centers.append(float(peak + delta))
    return np.asarray(centers), float(period)


def choose_12in_lines(lines, left, right):
    """Select 13 consecutive physical lines spanning the projected box."""
    if len(lines) < 13:
        raise RuntimeError("fewer than 13 mat-grid lines detected")
    choices = []
    for start in range(len(lines) - 12):
        cost = abs(lines[start] - left) + abs(lines[start + 12] - right)
        choices.append((cost, start))
    _, start = min(choices)
    return lines[start:start + 13]


def projected_lines(image):
    """Locate all 13 projected lattice boundaries from their white line signal."""
    # Mat ink is chromatic and dim; the projector's white lines have a much higher
    # minimum channel value. This suppresses the printed lattice in the same frame.
    white = image.min(axis=2).astype(np.float32)
    x_profile = np.maximum(white[58:238, :] - 100, 0).sum(axis=0)
    y_profile = np.maximum(white[:, 145:355] - 100, 0).sum(axis=1)

    def nms(profile, start, end, count=13, separation=12):
        peaks = [i for i in range(start + 1, end - 1)
                 if profile[i] >= profile[i - 1] and profile[i] > profile[i + 1]]
        peaks.sort(key=lambda i: profile[i], reverse=True)
        selected = []
        for peak in peaks:
            if all(abs(peak - other) >= separation for other in selected):
                selected.append(peak)
            if len(selected) == count:
                break
        if len(selected) != count:
            raise RuntimeError(f"found {len(selected)} projected lines, expected 13")
        return sorted(selected)

    def refine(profile, centers):
        result = []
        for center in centers:
            lo, hi = max(0, center - 2), min(len(profile), center + 3)
            weights = np.maximum(profile[lo:hi] - np.min(profile[lo:hi]), 0)
            result.append(float(np.dot(np.arange(lo, hi), weights) / weights.sum())
                          if weights.sum() else float(center))
        return np.asarray(result)

    x = nms(x_profile, 135, 370)
    y = nms(y_profile, 48, 260)
    return refine(x_profile, x), refine(y_profile, y)


def get_image():
    frames = []
    for _ in range(3):
        raw = get("/api/snapshot?exposure=240&rotate=90")
        frame = cv2.imdecode(np.frombuffer(raw, np.uint8), cv2.IMREAD_COLOR)
        if frame is not None:
            frames.append(frame.astype(np.float32))
        time.sleep(0.15)
    if len(frames) < 2:
        raise RuntimeError("could not capture enough camera frames")
    return np.median(np.stack(frames), axis=0).astype(np.uint8)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apply", action="store_true", help="apply the line-fit correction")
    parser.add_argument("--image", help="use a saved camera image instead of capturing")
    args = parser.parse_args()

    state = json.loads(get("/api/state"))
    current = np.asarray([
        [p["x"], p["y"]] for p in maybe_json(state["points"])
    ], np.float32)
    image = cv2.imread(args.image) if args.image else get_image()
    if image is None:
        raise RuntimeError("could not decode the camera image")

    gray = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
    clahe = cv2.createCLAHE(clipLimit=3.0, tileGridSize=(8, 8)).apply(gray).astype(np.float32)
    # Printed lattice, measured outside the projected rectangle so white projected
    # lines cannot contaminate the mat-line estimates.
    gx = np.abs(cv2.Sobel(clahe[263:325, :], cv2.CV_32F, 1, 0, ksize=3)).mean(axis=0)
    gy_roi = np.concatenate([clahe[:325, :140], clahe[:325, 365:]], axis=1)
    gy = np.abs(cv2.Sobel(gy_roi, cv2.CV_32F, 0, 1, ksize=3)).mean(axis=1)
    gx = np.convolve(gx, np.ones(5) / 5, mode="same")
    gy = np.convolve(gy, np.ones(5) / 5, mode="same")
    all_x, period_x = fit_lattice(gx)
    all_y, period_y = fit_lattice(gy, high=17.0)
    proj_x, proj_y = projected_lines(image)
    mat_x = choose_12in_lines(all_x, proj_x[0], proj_x[-1])
    mat_y = choose_12in_lines(all_y, proj_y[0], proj_y[-1])

    # Fit the camera-space correction from all 11 interior lines, not just the
    # bounding corners. The outer handles only transfer that fit into CSS space.
    ax, bx = np.linalg.lstsq(np.c_[proj_x[1:-1], np.ones(11)], mat_x[1:-1], rcond=None)[0]
    ay, by = np.linalg.lstsq(np.c_[proj_y[1:-1], np.ones(11)], mat_y[1:-1], rcond=None)[0]
    err_x = mat_x[1:-1] - (ax * proj_x[1:-1] + bx)
    err_y = mat_y[1:-1] - (ay * proj_y[1:-1] + by)
    correction = np.asarray([[ax, 0, bx], [0, ay, by], [0, 0, 1]], np.float64)

    projected_corners = np.asarray([
        [proj_x[0], proj_y[0]], [proj_x[-1], proj_y[0]],
        [proj_x[-1], proj_y[-1]], [proj_x[0], proj_y[-1]],
    ], np.float32)
    css_to_camera = cv2.getPerspectiveTransform(current, projected_corners)
    target_camera = cv2.perspectiveTransform(
        projected_corners.reshape(1, -1, 2), correction
    ).reshape(-1, 2)
    new_points = cv2.perspectiveTransform(
        target_camera.astype(np.float32).reshape(1, -1, 2),
        np.linalg.inv(css_to_camera),
    ).reshape(-1, 2)

    print("projected corners (camera):", np.round(projected_corners, 2).tolist())
    print(f"mat lattice periods: x={period_x:.3f}px y={period_y:.3f}px")
    print("projected X lines:", np.round(proj_x, 2).tolist())
    print("mat X lines:      ", np.round(mat_x, 2).tolist())
    print("projected Y lines:", np.round(proj_y, 2).tolist())
    print("mat Y lines:      ", np.round(mat_y, 2).tolist())
    print(f"line-fit scales: x={ax:.5f} y={ay:.5f}; residual RMS "
          f"x={np.sqrt(np.mean(err_x**2)):.2f}px y={np.sqrt(np.mean(err_y**2)):.2f}px")
    print("current CSS:", np.round(current, 2).tolist())
    print("line-corrected CSS:", np.round(new_points, 2).tolist())
    print("delta CSS:", np.round(new_points - current, 2).tolist())

    # Visual diagnostic: cyan = projected lines; green = printed mat lattice.
    debug = image.copy()
    for x in proj_x:
        cv2.line(debug, (int(round(x)), 40), (int(round(x)), 325), (255, 255, 0), 1)
    for y in proj_y:
        cv2.line(debug, (0, int(round(y))), (479, int(round(y))), (255, 255, 0), 1)
    for x in mat_x:
        cv2.line(debug, (int(round(x)), 263), (int(round(x)), 325), (0, 255, 0), 1)
    for y in mat_y:
        cv2.line(debug, (0, int(round(y))), (139, int(round(y))), (0, 255, 0), 1)
        cv2.line(debug, (365, int(round(y))), (479, int(round(y))), (0, 255, 0), 1)
    cv2.imwrite("lattice_alignment_debug.png", debug)

    if not args.apply:
        print("dry run only; pass --apply to save the correction")
        return

    if np.max(np.linalg.norm(new_points - current, axis=1)) > 20:
        raise RuntimeError("line correction is unexpectedly large; refusing to apply")
    payload = {
        "points": [{"x": float(x), "y": float(y)} for x, y in new_points],
        "canvasSettings": maybe_json(state.get("canvasSettings", {})),
        "calibrationContext": maybe_json(state.get("calibrationContext", {})),
    }
    post("/api/set-calibration", payload)
    print("applied line-based calibration")


if __name__ == "__main__":
    main()
