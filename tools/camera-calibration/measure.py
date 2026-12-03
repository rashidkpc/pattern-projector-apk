#!/usr/bin/env python3
"""Measure repeatability of the auto-calibration points vs the manual ground truth."""
import time

import cv2
import numpy as np

import autocal as A

MANUAL = np.array([[328.0, 117.0], [640.4, 117.9], [639.2, 429.5], [327.0, 429.7]])


def detect(on, off):
    diff = cv2.absdiff(on, off).max(axis=2).astype(np.float32)
    bg = cv2.GaussianBlur(diff, (0, 0), 15)
    d = np.clip(diff - bg, 0, 255).astype(np.uint8)
    _, th = cv2.threshold(d, 40, 255, cv2.THRESH_BINARY)
    th = cv2.morphologyEx(th, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5)))
    th = cv2.morphologyEx(th, cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (9, 9)))
    n, l, s, c = cv2.connectedComponentsWithStats(th, 8)
    blobs = []
    for i in range(1, n):
        a = int(s[i, cv2.CC_STAT_AREA])
        w = int(s[i, cv2.CC_STAT_WIDTH])
        h = int(s[i, cv2.CC_STAT_HEIGHT])
        if a < 40:
            continue
        fill = a / (w * h)
        ar = max(w, h) / min(w, h)
        if fill > 0.4 and ar < 1.8:
            blobs.append((a, float(c[i][0]), float(c[i][1])))
    blobs.sort(reverse=True)
    if len(blobs) < 4:
        return None
    pts = [(x, y) for _, x, y in blobs[:4]]
    pts.sort(key=lambda p: p[1])
    top = sorted(pts[:2], key=lambda p: p[0])
    bot = sorted(pts[2:], key=lambda p: p[0])
    return [top[0], top[1], bot[1], bot[0]]


results = []
for it in range(5):
    A.get("/api/show-autocal?on=1")
    time.sleep(1.0)
    on = A.capture(15)
    A.get("/api/show-autocal?off=1")
    time.sleep(1.0)
    off = A.capture(15)
    hi = A.capture(60)
    markers = detect(on, off)
    square = A.detect_dark_square(cv2.cvtColor(hi, cv2.COLOR_BGR2GRAY))
    if markers is None or square is None:
        print(f"it{it}: markers={markers} square={square}")
        continue
    H = cv2.getPerspectiveTransform(np.array(markers, np.float32),
                                    np.array(A.CSS_MARKERS, np.float32))
    p = cv2.perspectiveTransform(np.array([square], np.float32), H)[0]
    results.append(p)
    print(f"it{it}:", np.round(p, 1).tolist(),
          "diff", np.round(np.linalg.norm(p - MANUAL, axis=1), 1).tolist())

if results:
    R = np.array(results)
    print("mean:", np.round(R.mean(0), 1).tolist())
    print("std :", np.round(R.std(0), 1).tolist())
    print("mean diff to manual:", np.round(np.linalg.norm(R.mean(0) - MANUAL, axis=1), 1).tolist())
