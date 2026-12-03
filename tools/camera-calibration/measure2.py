#!/usr/bin/env python3
"""Measure refined (sub-pixel + multi-frame) auto-calibration vs the user's points."""
import json
import time

import cv2
import numpy as np

import autocal as A

USER = np.array([[327.4, 116.7], [639.9, 118.0], [639.3, 430.4], [326.9, 429.5]])
try:
    CORR = json.load(open("correction.json"))
except FileNotFoundError:
    CORR = {}
PSTR = ",".join(f"{x:.1f},{y:.1f}" for x, y in USER)


def refine(gray, x, y, r=18):
    x0, x1 = max(0, int(x) - r), min(gray.shape[1], int(x) + r + 1)
    y0, y1 = max(0, int(y) - r), min(gray.shape[0], int(y) + r + 1)
    patch = gray[y0:y1, x0:x1].astype(np.float32)
    if patch.size == 0:
        return x, y
    border = np.concatenate([patch[0, :], patch[-1, :], patch[:, 0], patch[:, -1]])
    bg = float(np.median(border))
    w = np.clip(patch - bg, 0, None)
    s = w.sum()
    if s <= 0:
        return x, y
    ys, xs = np.mgrid[y0:y1, x0:x1]
    return float((w * xs).sum() / s), float((w * ys).sum() / s)


def markers(gray, square):
    for thr in (200, 190, 180, 170, 160, 150):
        _, m = cv2.threshold(gray, thr, 255, cv2.THRESH_BINARY)
        n, l, s, c = cv2.connectedComponentsWithStats(m, 8)
        blobs = []
        for i in range(1, n):
            a = int(s[i, cv2.CC_STAT_AREA])
            w = int(s[i, cv2.CC_STAT_WIDTH])
            h = int(s[i, cv2.CC_STAT_HEIGHT])
            if a < 80:
                continue
            fill = a / (w * h)
            ar = max(w, h) / min(w, h)
            if fill > 0.45 and ar < 1.7:
                blobs.append((a, float(c[i][0]), float(c[i][1])))
        if not blobs:
            continue
        picked = []
        ok = True
        for corner in square:
            best = None
            for a, x, y in blobs:
                d = ((x - corner[0]) ** 2 + (y - corner[1]) ** 2) ** 0.5
                if d < 34 and (best is None or d < best[0]):
                    best = (d, x, y)
            if best is None:
                ok = False
                break
            picked.append(refine(gray, best[1], best[2]))
        if ok:
            return picked
    return None


def square_avg():
    A.get("/api/show-autocal?off=1")
    time.sleep(2.0)
    for e in (60, 40, 80, 30):
        frames = []
        for _ in range(3):
            cand = A.capture(e)
            if cand is None:
                continue
            sq = A.detect_dark_square(cv2.cvtColor(cand, cv2.COLOR_BGR2GRAY))
            if sq is not None:
                frames.append(sq)
        if frames:
            return np.mean(np.array(frames), axis=0), e
    return None, None


raws = []
for t in range(6):
    square, e = square_avg()
    if square is None:
        print(t, "no square")
        continue
    A.get("/api/show-autocal?on=1&p=" + PSTR)
    time.sleep(2.0)
    ms = []
    for _ in range(3):
        on = A.capture(60)
        if on is None:
            continue
        m = A.find_markers_near(cv2.cvtColor(on, cv2.COLOR_BGR2GRAY), square)
        if m:
            ms.append(m)
    if not ms:
        print(t, "no markers")
        continue
    m = np.mean(np.array(ms), axis=0)
    H = cv2.getPerspectiveTransform(np.array(m, np.float32), USER.astype(np.float32))
    raw = cv2.perspectiveTransform(np.array([square], np.float32), H)[0]
    raws.append(raw)
    if "H" in CORR:
        p = cv2.perspectiveTransform(raw.reshape(1, -1, 2).astype(np.float32),
                                     np.array(CORR["H"], np.float64)).reshape(-1, 2)
    elif "t" in CORR:
        p = raw + np.array(CORR["t"])
    else:
        p = raw
    d = np.linalg.norm(p - USER, axis=1)
    print(f"trial {t} (exp {e}):", np.round(p, 1).tolist(), "diff", np.round(d, 1).tolist())

if raws:
    mean_raw = np.median(np.array(raws), axis=0)
    Hc = cv2.getPerspectiveTransform(mean_raw.astype(np.float32), USER.astype(np.float32))
    json.dump({"H": Hc.tolist()}, open("correction.json", "w"))
    print("saved homography correction from", len(raws), "trials")
