# Camera calibration tools

These are host-side experiments and diagnostics for the camera-enabled Android app. The normal
auto-calibration flow is built into the app; these scripts are optional and some are historical
prototypes rather than a supported calibration pipeline.

## Requirements

Python 3.10+ with OpenCV and NumPy:

```sh
cd tools/camera-calibration
python3 -m venv .venv
. .venv/bin/activate
pip install opencv-python numpy
```

Scripts that contact the projector use `PP_BASE_URL`, defaulting to
`http://127.0.0.1:8765`. For a projector on the LAN, set it explicitly, for example:

```sh
export PP_BASE_URL=http://PROJECTOR-IP:8765
```

The app's LAN API is unauthenticated. Do not expose it outside a trusted local network.

## Main tools

- `lattice_autocal.py` — measures the projected and printed 12×12 lattices from a live camera frame
  or `--image` input. It is **dry-run by default**; pass `--apply` to write the correction to the
  app.
- `autocal.py` and `do_autocal.py` — earlier host-assisted calibration prototypes. They change the
  projected screen and write calibration state; use only with the projector connected and the target
  mat in place.
- `grid_lattice.json` — normalized lattice target used by the prototype tools. The Android app has
  its own corresponding target in `AutoCalibrator.java`.
- `detect.py`, `detect_grid.py`, and `refine_square.py` — offline image-analysis experiments. Supply
  a camera image path as the first argument; diagnostic captures are intentionally not included.
- `fit_correction.py`, `measure.py`, `measure2.py`, and `read_correction.py` — historical experiments
  from development. Some assume a prior live calibration or generated local JSON files.

Run the scripts from this directory. They create diagnostic images and temporary JSON here when run.
Those outputs, camera snapshots, and device-specific state files are ignored and are not part of the
source tree.
