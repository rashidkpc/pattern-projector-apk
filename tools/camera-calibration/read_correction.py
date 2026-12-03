#!/usr/bin/env python3
"""After the user manually corrects the grid, compare their points to my auto result."""
import json
import os
import urllib.request

import numpy as np

BASE = os.environ.get("PP_BASE_URL", "http://127.0.0.1:8765").rstrip("/")


def get(path):
    with urllib.request.urlopen(BASE + path, timeout=30) as r:
        return r.read()


def maybe(v):
    if isinstance(v, str):
        try:
            return json.loads(v)
        except Exception:
            return v
    return v


state = json.loads(get("/api/state"))
corrected = maybe(state.get("points"))
auto = json.load(open("last_auto.json"))

ap = np.array([[p["x"], p["y"]] for p in auto["auto_points"]])
cp = np.array([[p["x"], p["y"]] for p in corrected]) if corrected else None

print("auto:     ", np.round(ap, 1).tolist())
if cp is None or len(cp) != 4:
    print("no corrected points found")
    raise SystemExit(1)
print("corrected:", np.round(cp, 1).tolist())
diff = np.linalg.norm(cp - ap, axis=1)
print("correction (px):", np.round(diff, 1).tolist(), "mean", round(float(diff.mean()), 1))

rec = {"auto": ap.tolist(), "corrected": cp.tolist(), "diff": diff.tolist()}
try:
    rounds = json.load(open("rounds.json"))
except Exception:
    rounds = []
rounds.append(rec)
json.dump(rounds, open("rounds.json", "w"), indent=1)
print("saved; total rounds:", len(rounds))
