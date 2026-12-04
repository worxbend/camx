"""Camera USB cable: right-angle plug exit -> free bend under the camera -> spindle bore.

The cable slides freely through the bore and the base notch, so its free length may change
with tilt. Each sweep tilt has one quintic Bezier path in cad/cable_paths.json. Regenerate it
after a geometry change with:  cad/.venv/bin/python -m cad.camx_mini.cable
The path search uses a simple analytic obstacle model; the exact boolean interference sweep
in checks.py is what verifies the resulting keep-outs.
"""
import json
from functools import lru_cache
from math import comb, cos, radians, sin
from pathlib import Path

import numpy as np

from . import P
from .layout import CAM, U_ARM_IN, U_CRADLE_OUT, U_POD_IN, X_CAM, Z_TILT, Z_TOP, Z_UNDER

PATHS = Path(__file__).resolve().parent.parent / "cable_paths.json"
BEND_R = CAM["bend_radius"]
RADIUS = CAM["cable_diameter"] / 2 + CAM["cable_margin"]  # keep-out tube radius
_SAMPLES = np.linspace(0.0, 1.0, 200)


def _to_turret(tilt, yc, zc):
    t = radians(tilt)
    return yc * cos(t) + zc * sin(t), -yc * sin(t) + zc * cos(t)


def exit_pose(tilt):
    """Turret-frame point and unit direction where the cable leaves the right-angle plug."""
    plug = CAM["plug"]
    y, z = _to_turret(tilt, CAM["depth"] / 2 + plug["depth"] / 2, -plug["below"])
    hy, hz = _to_turret(tilt, 0.0, -1.0)
    return np.array([X_CAM, y, Z_TILT + z]), np.array([0.0, hy, hz])


def bezier(points, s=_SAMPLES):
    pts = np.asarray(points, float)
    n = len(pts) - 1
    return sum(comb(n, i) * ((1 - s) ** (n - i) * s ** i)[:, None] * pts[i] for i in range(n + 1))


def min_bend_radius(points):
    pts = np.asarray(points, float)
    n = len(pts) - 1
    d1 = n * bezier(np.diff(pts, axis=0))
    d2 = n * (n - 1) * bezier(np.diff(pts, 2, axis=0))
    k = np.linalg.norm(np.cross(d1, d2), axis=1) / np.linalg.norm(d1, axis=1) ** 3
    return 1.0 / k.max()


def free_length(points):
    """Cable length from the plug to the deck underside for one path."""
    b = bezier(points)
    return float(np.linalg.norm(np.diff(b, axis=0), axis=1).sum() + (points[-1][2] - Z_UNDER))


@lru_cache(maxsize=1)
def stored_paths():
    data = json.loads(PATHS.read_text())
    return {int(k): v for k, v in data["paths"].items()}


def keepout(tilt):
    """Turret-frame tube along the stored path, continued straight down the bore to the deck underside."""
    from build123d import Bezier, Circle, Edge, Plane, Wire, sweep
    pts = [tuple(p) for p in stored_paths()[tilt]]
    path = Wire([Bezier(*pts), Edge.make_line(pts[-1], (0, 0, Z_UNDER))])
    start, direction = exit_pose(tilt)
    profile = Plane(origin=tuple(start), z_dir=tuple(direction)) * Circle(RADIUS)
    return sweep(profile, path)


# ---- path search (generator only) ---------------------------------------------------------

def _obstacle_penalty(b, tilt, rc):
    """Sum of penetration depths of the sampled centre line into the analytic obstacle model."""
    from .base import SPINDLE_TOP
    from .tilt import OUTER_R, POCKET_Y, Z_BOTTOM
    x, y, z = b.T
    r = np.hypot(x, y)
    pen = np.where(r > P["turret"]["opening"] / 2 - rc, np.clip(Z_TOP + rc - z, 0, None), 0).sum()
    pen += np.where(r > P["spindle"]["bore"] / 2 - rc, np.clip(SPINDLE_TOP + rc - z, 0, None), 0).sum()
    pen += np.clip(x - (X_CAM + U_POD_IN - rc), 0, None).sum() + np.clip((X_CAM - U_ARM_IN + rc) - x, 0, None).sum()
    t = radians(tilt)
    xc, zr = x - X_CAM, z - Z_TILT
    yc, zc = y * cos(t) - zr * sin(t), y * sin(t) + zr * cos(t)
    # cradle + camera side profile: rounded rectangle (rear lip is notched where the cable passes)
    top = CAM["height"] / 2
    qy = np.abs(yc) - (POCKET_Y - OUTER_R)
    qz = np.abs(zc - (top + Z_BOTTOM) / 2) - ((top - Z_BOTTOM) / 2 - OUTER_R)
    dist = np.hypot(np.clip(qy, 0, None), np.clip(qz, 0, None)) + np.minimum(np.maximum(qy, qz), 0) - OUTER_R
    pen += np.where(np.abs(xc) < U_CRADLE_OUT + rc, np.clip(rc - dist, 0, None), 0).sum()
    plug = CAM["plug"]
    pc = np.stack([xc, yc, zc], 1)
    half = np.array([CAM["width"], CAM["depth"], CAM["height"]]) / 2 + rc  # camera body, square in side view
    boxes = [(-half, half),
             (np.array([-plug["width"] / 2 - rc, CAM["depth"] / 2, -plug["below"] + 0.2]),
              np.array([plug["width"] / 2 + rc, CAM["depth"] / 2 + plug["depth"] + rc, plug["above"] + rc]))]
    for lo, hi in boxes:
        pen += np.clip(np.minimum(pc - lo, hi - pc).min(axis=1), 0, None).sum()
    pen += np.clip(-POCKET_Y - yc, 0, None).sum()  # never in front of the lens
    return pen


def _control_points(v, start, direction):
    a, b, z_end = abs(v[0]), abs(v[1]), v[2]
    end = np.array([0.0, 0.0, z_end])
    return [start, start + a * direction, v[3:6], v[6:9], end + [0, 0, b], end]


def search(tilt, starts=120, seed=1):
    """Shortest path found that clears the obstacle model with bend radius >= BEND_R (+2 %)."""
    from scipy.optimize import minimize

    from .base import SPINDLE_TOP
    start, direction = exit_pose(tilt)
    rc = RADIUS + 0.3

    def cost(v):
        pts = _control_points(v, start, direction)
        b = bezier(pts)
        d1 = 5 * bezier(np.diff(pts, axis=0))
        d2 = 20 * bezier(np.diff(pts, 2, axis=0))
        k = np.linalg.norm(np.cross(d1, d2), axis=1) / np.linalg.norm(d1, axis=1) ** 3
        pen = np.clip(k - 1 / (1.02 * BEND_R), 0, None).sum() * 200 + _obstacle_penalty(b, tilt, rc)
        pen += np.clip(v[2] - (SPINDLE_TOP - 2), 0, None) * 10 + np.clip(Z_UNDER + 2 - v[2], 0, None) * 10
        return pen * 10 + 0.001 * np.linalg.norm(np.diff(b, axis=0), axis=1).sum(), pen

    rng = np.random.default_rng(seed)
    best = None
    for _ in range(starts):
        v0 = np.r_[rng.uniform(5, 40), rng.uniform(5, 40), rng.uniform(Z_UNDER + 2, SPINDLE_TOP - 2),
                   rng.uniform([-15, -20, Z_TOP], [5, 45, Z_TILT - 10]),
                   rng.uniform([-10, -15, Z_TOP], [5, 30, Z_TILT - 20])]
        res = minimize(lambda v: cost(v)[0], v0, method="Powell", options={"maxiter": 4000, "xtol": 1e-3})
        c, pen = cost(res.x)
        if pen < 1e-9 and (best is None or c < best[0]):
            best = (c, res.x)
    if best is None:
        raise RuntimeError(f"no cable path found at tilt {tilt}")
    return [list(map(float, p)) for p in _control_points(best[1], start, direction)]


def main():
    from .checks import CABLE_TILTS
    paths = {}
    for tilt in CABLE_TILTS:
        paths[str(tilt)] = search(tilt)
        print(f"tilt {tilt:4d}: bend R {min_bend_radius(paths[str(tilt)]):.1f} mm, "
              f"free length {free_length(paths[str(tilt)]):.0f} mm", flush=True)
    PATHS.write_text(json.dumps({"bend_radius": BEND_R, "keepout_radius": RADIUS, "paths": paths}, indent=1) + "\n")


if __name__ == "__main__":
    main()
