#!/usr/bin/env python3
"""Fit a POSE-INDEPENDENT correction: the mat grid expressed in the printed square's
own normalized frame [0,1]^2.  Works after the projector is moved."""
import json
import os
import time
import urllib.request

import cv2
import numpy as np

import autocal as A

BASE = os.environ.get("PP_BASE_URL", "http://127.0.0.1:8765").rstrip("/")
UNIT = np.array([[0, 0], [1, 0], [1, 1], [0, 1]], np.float32)


def get(p):
    with urllib.request.urlopen(BASE + p, timeout=20) as r:
        return r.read()


def maybe(v):
    return json.loads(v) if isinstance(v, str) else v


state = json.loads(get("/api/state"))
css = np.array([[p["x"], p["y"]] for p in maybe(state.get("points"))], np.float32)
pstr = ",".join(f"{x:.1f},{y:.1f}" for x, y in css)

# square
square = None
A.get("/api/show-autocal?off=1")
time.sleep(2.5)
for e in (60, 80, 40, 100):
    frames = []
    for _ in range(3):
        c = A.capture(e)
        if c is None:
            continue
        s = A.detect_dark_square(cv2.cvtColor(c, cv2.COLOR_BGR2GRAY))
        if s is not None:
            frames.append(s)
    if frames:
        square = np.mean(np.array(frames), axis=0)
        print("square exp", e, len(frames), "frames")
        break
if square is None:
    raise SystemExit("no square")

# markers
A.get("/api/show-autocal?on=1&p=" + pstr)
time.sleep(2.2)
ms = []
for _ in range(3):
    on = A.capture(15)
    if on is None:
        continue
    r = A.find_markers_near(cv2.cvtColor(on, cv2.COLOR_BGR2GRAY), square)
    if r is not None:
        ms.append(r)
if not ms:
    raise SystemExit("no markers")
m = np.mean(np.array(ms), axis=0)

# user's grid (css) into camera, then into the square's normalized frame
H_css2cam = cv2.getPerspectiveTransform(css, m.astype(np.float32))
grid_cam = cv2.perspectiveTransform(css.reshape(1, -1, 2), H_css2cam).reshape(-1, 2)
H_sq = cv2.getPerspectiveTransform(square.astype(np.float32), UNIT)
grid_norm = cv2.perspectiveTransform(grid_cam.reshape(1, -1, 2), H_sq).reshape(-1, 2)
print("grid in square frame [0..1]:", np.round(grid_norm, 3).tolist())
json.dump({"grid_norm": grid_norm.tolist()}, open("correction.json", "w"), indent=1)
print("saved grid_norm correction")
