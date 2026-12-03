#!/usr/bin/env python3
"""Prototype: find the projected calibration grid (bright) in a camera frame."""
import cv2
import numpy as np
import sys

src = sys.argv[1] if len(sys.argv) > 1 else "d_100.jpg"
out = sys.argv[2] if len(sys.argv) > 2 else "grid.png"
img = cv2.imread(src)
gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
h, w = gray.shape[:2]
vis = img.copy()

# Corner handles: the app draws small circles at the four grid corners.
blur = cv2.GaussianBlur(gray, (5, 5), 0)
circles = cv2.HoughCircles(blur, cv2.HOUGH_GRADIENT, dp=1.2, minDist=60,
                           param1=120, param2=22, minRadius=4, maxRadius=18)
if circles is not None:
    cs = np.uint16(np.around(circles))[0]
    print("circles detected:")
    for (x, y, r) in cs:
        cv2.circle(vis, (int(x), int(y)), int(r), (0, 255, 0), 2)
        cv2.putText(vis, f"{int(x)},{int(y)}", (int(x) + 8, int(y)),
                    cv2.FONT_HERSHEY_SIMPLEX, 0.45, (0, 255, 0), 1)
        print(f"  ({x},{y}) r={r}")
else:
    print("no circles")

# Outer grid quad from bright pixels
_, bright = cv2.threshold(gray, 190, 255, cv2.THRESH_BINARY)
bright = cv2.morphologyEx(bright, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))
cnts, _ = cv2.findContours(bright, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
cnts = sorted(cnts, key=cv2.contourArea, reverse=True)
for i, c in enumerate(cnts[:6]):
    area = cv2.contourArea(c)
    peri = cv2.arcLength(c, True)
    approx = cv2.approxPolyDP(c, 0.02 * peri, True)
    pts = approx.reshape(-1, 2).tolist() if len(approx) <= 10 else None
    print(f"bright contour {i}: area={area:.0f} approx={len(approx)} pts={pts}")
    if len(approx) == 4 and area > 0.05 * w * h:
        cv2.polylines(vis, [approx], True, (0, 0, 255), 2)
        for p in approx.reshape(-1, 2):
            cv2.circle(vis, tuple(int(v) for v in p), 4, (255, 0, 0), -1)
        print("GRID QUAD corners:", approx.reshape(-1, 2).tolist())
        break

cv2.imwrite(out, vis)
print("saved", out)
