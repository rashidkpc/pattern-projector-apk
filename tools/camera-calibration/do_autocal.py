#!/usr/bin/env python3
"""Multi-round, pose-independent auto-calibration."""
import json
import os
import time
import urllib.request

import cv2
import numpy as np

import autocal as A

BASE = os.environ.get("PP_BASE_URL", "http://127.0.0.1:8765").rstrip("/")
UNIT = np.array([[0, 0], [1, 0], [1, 1], [0, 1]], np.float32)
ROUNDS = 3


def get(p):
    with urllib.request.urlopen(BASE + p, timeout=20) as r:
        return r.read()


def post(p, data):
    req = urllib.request.Request(BASE + p, data=data,
                                 headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=20) as r:
        return r.read()


def maybe(v):
    return json.loads(v) if isinstance(v, str) else v


def find_markers_global(gray):
    for thr in (200, 190, 180, 170, 160):
        _, m = cv2.threshold(gray, thr, 255, cv2.THRESH_BINARY)
        n, l, s, c = cv2.connectedComponentsWithStats(m, 8)
        blobs = []
        for i in range(1, n):
            a = int(s[i, cv2.CC_STAT_AREA])
            w = int(s[i, cv2.CC_STAT_WIDTH])
            h = int(s[i, cv2.CC_STAT_HEIGHT])
            y = float(c[i][1])
            if a < 150 or a > 1500 or y > 315:
                continue
            fill = a / (w * h)
            ar = max(w, h) / min(w, h)
            if fill > 0.3 and ar < 2.5:
                blobs.append((a, float(c[i][0]), float(c[i][1])))
        blobs.sort(reverse=True)
        if len(blobs) >= 4:
            pts = [(x, y) for _, x, y in blobs[:4]]
            pts.sort(key=lambda p: p[1])
            top = sorted(pts[:2], key=lambda p: p[0])
            bot = sorted(pts[2:], key=lambda p: p[0])
            return [top[0], top[1], bot[1], bot[0]]
    return None


state = json.loads(get("/api/state"))
css = np.array([[p["x"], p["y"]] for p in maybe(state.get("points"))], np.float32)
cs = maybe(state.get("canvasSettings")) or {}
# Use the normalized target fitted from the actual printed 12x12 lattice. The older
# correction.json came from a manual calibration and put corners outside the box.
grid_norm = np.array(json.load(open("grid_lattice.json"))["grid_norm"], np.float32)

# Detect the square once (mat/device static during calibration).
A.get("/api/show-autocal?off=1")
time.sleep(2.5)
square = None
for e in (60, 80, 40, 100):
    frames = []
    for _ in range(3):
        cand = A.capture(e)
        if cand is None:
            continue
        s = A.detect_dark_square(cv2.cvtColor(cand, cv2.COLOR_BGR2GRAY))
        if s is not None:
            frames.append(s)
    if frames:
        square = np.mean(np.array(frames), axis=0)
        print(f"square: exp {e}, {len(frames)} frames")
        break
if square is None:
    raise SystemExit("no square")

H_sq = cv2.getPerspectiveTransform(np.array(square, np.float32), UNIT)
grid_cam = cv2.perspectiveTransform(grid_norm.reshape(1, -1, 2),
                                    np.linalg.inv(H_sq)).reshape(-1, 2)

current = css.copy()
for r in range(ROUNDS):
    pstr = ",".join(f"{x:.1f},{y:.1f}" for x, y in current)
    ms = []
    for attempt in range(3):
        A.get("/api/show-autocal?on=1&p=" + pstr)
        time.sleep(3.2)
        ms = []
        for _ in range(3):
            on = A.capture(60)
            if on is None:
                continue
            g = cv2.cvtColor(on, cv2.COLOR_BGR2GRAY)
            m = A.find_markers_near(g, square)
            if m is None:
                m = find_markers_global(g)
            if m is not None:
                ms.append(m)
        if ms:
            break
    if not ms:
        print(f"round {r}: no markers")
        break
    m = np.mean(np.array(ms), axis=0)
    H = cv2.getPerspectiveTransform(np.array(m, np.float32), current)
    new = cv2.perspectiveTransform(grid_cam.reshape(1, -1, 2), H).reshape(-1, 2)
    print(f"round {r}:", np.round(new, 1).tolist())
    current = new

ctx = {"windowInnerWidth": 960, "windowInnerHeight": 540, "windowScreenTop": 0,
       "windowScreenLeft": 0, "devicePixelRatio": 2, "clientScreenTop": None,
       "clientScreenLeft": None, "fullScreen": False}
cs.update({"width": "12", "height": "12", "unitOfMeasure": "in"})
post("/api/set-calibration", json.dumps({
    "points": [{"x": float(x), "y": float(y)} for x, y in current],
    "canvasSettings": cs, "calibrationContext": ctx}).encode())
time.sleep(2)
print("applied:", np.round(current, 1).tolist())
