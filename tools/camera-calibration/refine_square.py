#!/usr/bin/env python3
"""Refine the dark square's corners by fitting its four edges (Canny + lines)."""
import sys

import cv2
import numpy as np

import autocal as A


def line_intersect(p1, d1, p2, d2):
    den = d1[0] * d2[1] - d1[1] * d2[0]
    if abs(den) < 1e-6:
        return None
    t = ((p2[0] - p1[0]) * d2[1] - (p2[1] - p1[1]) * d2[0]) / den
    return (p1[0] + t * d1[0], p1[1] + t * d1[1])


def refine(img, coarse):
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    edges = cv2.Canny(gray, 80, 180)
    ys, xs = np.nonzero(edges)
    pts = np.column_stack([xs, ys]).astype(np.float64)
    lines = []
    for i in range(4):
        p1 = np.array(coarse[i], np.float64)
        p2 = np.array(coarse[(i + 1) % 4], np.float64)
        d = p2 - p1
        L = np.linalg.norm(d)
        if L == 0:
            return coarse
        d = d / L
        n = np.array([-d[1], d[0]])
        rel = pts - p1
        t = rel @ d
        dist = np.abs(rel @ n)
        sel = pts[(dist < 8) & (t > 0.15 * L) & (t < 0.85 * L)]
        if len(sel) < 10:
            return coarse
        vx, vy, x0, y0 = cv2.fitLine(sel.astype(np.float32), cv2.DIST_L2, 0, 0.01, 0.01).ravel()
        lines.append(((float(x0), float(y0)), (float(vx), float(vy))))
    corners = []
    for i in range(4):
        p1, d1 = lines[i]
        p2, d2 = lines[(i + 1) % 4]
        ip = line_intersect(p1, d1, p2, d2)
        if ip is None:
            return coarse
        corners.append(ip)
    return [[float(x), float(y)] for x, y in corners]


if __name__ == "__main__":
    src = sys.argv[1] if len(sys.argv) > 1 else "grid_off_60.jpg"
    img = cv2.imread(src)
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    coarse = A.detect_dark_square(gray)
    print("coarse:", None if coarse is None else [[round(x, 1), round(y, 1)] for x, y in coarse])
    if coarse:
        ref = refine(img, coarse)
        print("refined:", [[round(x, 1), round(y, 1)] for x, y in ref])
        def wh(p):
            return (round(np.linalg.norm(np.array(p[1]) - p[0]), 1),
                    round(np.linalg.norm(np.array(p[3]) - p[0]), 1))
        print("coarse w/h:", wh(coarse), " refined w/h:", wh(ref))
        vis = img.copy()
        cv2.polylines(vis, [np.array(coarse, np.int32)], True, (0, 0, 255), 2)
        cv2.polylines(vis, [np.array(ref, np.int32)], True, (0, 255, 0), 2)
        cv2.imwrite("square_refined.png", vis)
