#!/usr/bin/env python3
"""Prototype: detect the mat's central (12x12) dark square in a camera frame."""
import cv2
import numpy as np
import sys

src = sys.argv[1] if len(sys.argv) > 1 else "d_100.jpg"
out = sys.argv[2] if len(sys.argv) > 2 else "annot.png"

img = cv2.imread(src)
if img is None:
    raise SystemExit(f"cannot read {src}")
h, w = img.shape[:2]
gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
print(f"image {w}x{h}")

vis = img.copy()

# --- Method: dark square (printed dark region) ---
# Try a few thresholds; keep the best rectangular candidate near the centre.
best = None
for thr in (40, 55, 70, 85, 100):
    _, dark = cv2.threshold(gray, thr, 255, cv2.THRESH_BINARY_INV)
    # fill the thin projected white grid lines crossing the square
    k = cv2.getStructuringElement(cv2.MORPH_RECT, (25, 25))
    dark = cv2.morphologyEx(dark, cv2.MORPH_CLOSE, k)
    dark = cv2.morphologyEx(dark, cv2.MORPH_OPEN,
                            cv2.getStructuringElement(cv2.MORPH_RECT, (15, 15)))
    cnts, _ = cv2.findContours(dark, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    for c in cnts:
        area = cv2.contourArea(c)
        if area < 0.03 * w * h:
            continue
        peri = cv2.arcLength(c, True)
        approx = cv2.approxPolyDP(c, 0.02 * peri, True)
        if len(approx) != 4:
            continue
        rect = cv2.minAreaRect(c)
        (cx, cy), (rw, rh), ang = rect
        if rw <= 0 or rh <= 0:
            continue
        ar = max(rw, rh) / min(rw, rh)
        if not (0.55 < ar < 1.8):
            continue
        # prefer larger, near the centre
        cx_n = abs(cx - w / 2) / w
        cy_n = abs(cy - h / 2) / h
        score = area * (1.0 - 0.5 * (cx_n + cy_n))
        if best is None or score > best[0]:
            best = (score, approx, rect, thr, area)
    print(f"thr={thr}: candidates so far ->", "none" if best is None else f"area={best[4]:.0f} thr={best[3]}")

if best is not None:
    _, approx, rect, thr, area = best
    pts = approx.reshape(-1, 2)
    cv2.polylines(vis, [approx], True, (0, 0, 255), 2)
    for p in pts:
        cv2.circle(vis, tuple(int(v) for v in p), 5, (0, 255, 0), -1)
    cv2.putText(vis, f"dark square thr={thr} a={area:.0f}", (10, 25),
                cv2.FONT_HERSHEY_SIMPLEX, 0.6, (0, 0, 255), 2)
    print("DARK SQUARE corners (TL,TR,BR,BL):", pts.tolist())
    print("rect:", rect)
else:
    cv2.putText(vis, "no dark square found", (10, 25),
                cv2.FONT_HERSHEY_SIMPLEX, 0.7, (0, 0, 255), 2)
    print("no dark square found")

# --- Also show the bright projected grid (for screen->camera fiducials) ---
_, bright = cv2.threshold(gray, 205, 255, cv2.THRESH_BINARY)
lines = cv2.HoughLinesP(bright, 1, np.pi / 180, threshold=45,
                        minLineLength=50, maxLineGap=6)
if lines is not None:
    for l in lines[:80]:
        x1, y1, x2, y2 = l[0]
        cv2.line(vis, (x1, y1), (x2, y2), (255, 0, 0), 1)
    print(f"bright hough lines: {len(lines)}")

cv2.imwrite(out, vis)
print("saved", out)
