#!/usr/bin/env python3
"""Host-assisted auto-calibration prototype (robust marker step)."""
import json
import os
import sys
import time
import urllib.request

import cv2
import numpy as np

BASE = os.environ.get("PP_BASE_URL", "http://127.0.0.1:8765").rstrip("/")


def get(path, timeout=30):
    with urllib.request.urlopen(BASE + path, timeout=timeout) as r:
        return r.read()


def post(path, data, ctype="application/json", timeout=30):
    req = urllib.request.Request(BASE + path, data=data,
                                 headers={"Content-Type": ctype}, method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def fetch_state():
    try:
        return json.loads(get("/api/state"))
    except Exception:
        return {}


def maybe_json(v):
    if isinstance(v, str):
        try:
            return json.loads(v)
        except Exception:
            return v
    return v


def capture(exposure):
    return cv2.imdecode(np.frombuffer(get(f"/api/snapshot?exposure={exposure}"), np.uint8),
                        cv2.IMREAD_COLOR)


def order_quad(pts):
    pts = list(pts)
    pts.sort(key=lambda p: p[1])
    top = sorted(pts[:2], key=lambda p: p[0])
    bot = sorted(pts[2:], key=lambda p: p[0])
    return [top[0], top[1], bot[1], bot[0]]


def outward(points, off=35.0):
    pts = [(float(x), float(y)) for x, y in points]
    cx = sum(p[0] for p in pts) / len(pts)
    cy = sum(p[1] for p in pts) / len(pts)
    out = []
    for x, y in pts:
        dx, dy = x - cx, y - cy
        n = (dx * dx + dy * dy) ** 0.5 or 1.0
        out.append((x + dx / n * off, y + dy / n * off))
    return out


def detect_dark_square(gray):
    h, w = gray.shape[:2]
    best = None
    for thr in (40, 55, 70, 85, 100):
        _, dark = cv2.threshold(gray, thr, 255, cv2.THRESH_BINARY_INV)
        k = cv2.getStructuringElement(cv2.MORPH_RECT, (25, 25))
        dark = cv2.morphologyEx(dark, cv2.MORPH_CLOSE, k)
        dark = cv2.morphologyEx(dark, cv2.MORPH_OPEN,
                                cv2.getStructuringElement(cv2.MORPH_RECT, (15, 15)))
        cnts, _ = cv2.findContours(dark, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        for c in cnts:
            area = cv2.contourArea(c)
            if area < 0.03 * w * h or area > 0.20 * w * h:
                continue
            bx, by, bw, bh = cv2.boundingRect(c)
            if bx <= 4 or by <= 4 or bx + bw >= w - 4 or by + bh >= h - 4:
                continue
            peri = cv2.arcLength(c, True)
            approx = cv2.approxPolyDP(c, 0.02 * peri, True)
            if len(approx) != 4:
                continue
            (cx, cy), (rw, rh), _ = cv2.minAreaRect(c)
            if rw <= 0 or rh <= 0:
                continue
            ar = max(rw, rh) / min(rw, rh)
            if not (0.55 < ar < 1.8):
                continue
            score = area * (1.0 - 0.5 * (abs(cx - w / 2) / w + abs(cy - h / 2) / h))
            if best is None or score > best[0]:
                best = (score, approx)
    if best is None:
        return None
    ordered = order_quad(best[1].reshape(-1, 2).tolist())
    pts = np.array(ordered, np.float32).reshape(-1, 1, 2)
    cv2.cornerSubPix(gray, pts, (7, 7), (-1, -1),
                     (cv2.TERM_CRITERIA_EPS + cv2.TERM_CRITERIA_MAX_ITER, 30, 0.01))
    return pts.reshape(-1, 2).tolist()


def find_markers_on(gray):
    """Direct detection: markers are much brighter than the mat at low exposure."""
    for thr in (200, 190, 180, 170, 160):
        _, m = cv2.threshold(gray, thr, 255, cv2.THRESH_BINARY)
        n, l, s, c = cv2.connectedComponentsWithStats(m, 8)
        blobs = []
        for i in range(1, n):
            a = int(s[i, cv2.CC_STAT_AREA])
            w = int(s[i, cv2.CC_STAT_WIDTH])
            h = int(s[i, cv2.CC_STAT_HEIGHT])
            if a < 100:
                continue
            fill = a / (w * h)
            ar = max(w, h) / min(w, h)
            if fill > 0.5 and ar < 1.6:
                blobs.append((a, float(c[i][0]), float(c[i][1])))
        blobs.sort(reverse=True)
        if len(blobs) >= 4:
            return order_quad([(x, y) for _, x, y in blobs[:4]])
    return None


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


def find_markers_near(gray, square, radius=34):
    """Pick the marker blob nearest each square corner and refine its centroid."""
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
            if fill > 0.3 and ar < 2.5:
                blobs.append((a, float(c[i][0]), float(c[i][1])))
        if not blobs:
            continue
        picked = []
        ok = True
        for corner in square:
            best = None
            for a, x, y in blobs:
                d = ((x - corner[0]) ** 2 + (y - corner[1]) ** 2) ** 0.5
                if d < radius and (best is None or d < best[0]):
                    best = (d, x, y)
            if best is None:
                ok = False
                break
            picked.append(refine(gray, best[1], best[2]))
        if ok:
            return picked
    return None


def find_markers(d):
    for thr in (80, 60, 40, 25, 15):
        _, th = cv2.threshold(d, thr, 255, cv2.THRESH_BINARY)
        th = cv2.morphologyEx(th, cv2.MORPH_OPEN,
                              cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5)))
        th = cv2.morphologyEx(th, cv2.MORPH_CLOSE,
                              cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (9, 9)))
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
        if len(blobs) >= 4:
            return order_quad([(x, y) for _, x, y in blobs[:4]])
    return None


def main():
    state = fetch_state()
    manual = maybe_json(state.get("points"))
    cs = dict(maybe_json(state.get("canvasSettings")) or {})

    base = None
    if isinstance(manual, list) and len(manual) == 4 and all(
            isinstance(p, dict) and "x" in p and "y" in p for p in manual):
        base = [(float(p["x"]), float(p["y"])) for p in manual]
    if not base:
        base = [(320.0, 180.0), (640.0, 180.0), (640.0, 360.0), (320.0, 360.0)]

    # Markers are drawn at the current calibration corners and detected directly.
    marker_css = base
    pstr = ",".join(f"{x:.1f},{y:.1f}" for x, y in marker_css)

    # 1) Detect the square on the black page first.
    get("/api/show-autocal?off=1")
    time.sleep(2.5)
    off_hi = None
    square = None
    for e_hi in (60, 80, 40, 100, 30, 50):
        cand = capture(e_hi)
        if cand is None:
            continue
        sq = detect_dark_square(cv2.cvtColor(cand, cv2.COLOR_BGR2GRAY))
        if sq is not None:
            frames = [sq]
            for _ in range(2):
                c2 = capture(e_hi)
                if c2 is not None:
                    s2 = detect_dark_square(cv2.cvtColor(c2, cv2.COLOR_BGR2GRAY))
                    if s2 is not None:
                        frames.append(s2)
            off_hi = cand
            square = np.mean(np.array(frames), axis=0).tolist()
            print(f"square found at exposure {e_hi} ({len(frames)} frames)")
            break
    if off_hi is None or square is None:
        print("FAILED: square")
        return 1
    cv2.imwrite("autocal_markers_off_hi.jpg", off_hi)

    # 2) Markers: search near each square corner (avoids spurious bright blobs).
    markers = None
    on_img = None
    for attempt in range(3):
        get("/api/show-autocal?on=1&p=" + pstr)
        time.sleep(2.0)
        on_img = capture(60)
        if on_img is not None:
            markers = find_markers_near(cv2.cvtColor(on_img, cv2.COLOR_BGR2GRAY), square)
        print(f"attempt {attempt}: markers={markers}")
        if markers is not None:
            break
    if markers is None or on_img is None:
        print("FAILED: markers")
        return 1
    cv2.imwrite("autocal_markers_on.jpg", on_img)

    vis = off_hi.copy()
    for p in markers:
        cv2.circle(vis, (int(p[0]), int(p[1])), 6, (0, 255, 0), 2)
    cv2.polylines(vis, [np.array(square, np.int32)], True, (0, 0, 255), 2)
    cv2.imwrite("autocal_annot.png", vis)

    H = cv2.getPerspectiveTransform(np.array(markers, np.float32),
                                    np.array(marker_css, np.float32))
    pts = cv2.perspectiveTransform(np.array([square], np.float32), H)[0]
    raw_points = [{"x": float(p[0]), "y": float(p[1])} for p in pts]
    print("raw auto points:", raw_points)

    auto_points = [dict(p) for p in raw_points]
    try:
        corr = json.load(open("correction.json"))
    except Exception:
        corr = None
    if corr and ("H" in corr or {"R", "s", "t"}.issubset(corr)):
        A = np.array([[p["x"], p["y"]] for p in raw_points], np.float64)
        if "H" in corr:
            Hc = np.array(corr["H"], np.float64)
            C = cv2.perspectiveTransform(A.astype(np.float32).reshape(1, -1, 2), Hc).reshape(-1, 2)
        else:
            R = np.array(corr["R"], np.float64)
            s = float(corr["s"])
            t = np.array(corr["t"], np.float64)
            C = (s * R @ A.T).T + t
        auto_points = [{"x": float(p[0]), "y": float(p[1])} for p in C]
        print("corrected points:", auto_points)
    elif corr:
        print("ignoring correction.json: unsupported/obsolete format")

    if manual:
        diffs = [round(((p["x"] - m["x"]) ** 2 + (p["y"] - m["y"]) ** 2) ** 0.5, 1)
                 for p, m in zip(auto_points, manual)]
        print("diff to app points (px):", diffs)

    cs.update({"width": "12", "height": "12", "unitOfMeasure": "in"})
    ctx = {"windowInnerWidth": 960, "windowInnerHeight": 540, "windowScreenTop": 0,
           "windowScreenLeft": 0, "devicePixelRatio": 2, "clientScreenTop": None,
           "clientScreenLeft": None, "fullScreen": False}
    json.dump({"auto_points": auto_points, "raw_points": raw_points,
               "css_markers": marker_css, "square": square, "markers": markers},
              open("last_auto.json", "w"), indent=1)
    payload = {"points": auto_points, "canvasSettings": cs, "calibrationContext": ctx}
    print("applying calibration…")
    post("/api/set-calibration", json.dumps(payload).encode())
    time.sleep(1.8)
    after = capture(80)
    if after is not None:
        cv2.imwrite("autocal_after.jpg", after)
    print("done")
    return 0


if __name__ == "__main__":
    sys.exit(main())
