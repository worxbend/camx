"""Geometry checks on placed solids, shared by cad/export.py and tests/."""
from itertools import combinations

import numpy as np
from build123d import Pos
from matplotlib.path import Path as Polygon2D

from . import P
from .assembly import PRINTED, _camera_body, components, frame_of, frames, parts, print_oriented
from .components import ear_points
from .gears import outline
from .geometry import cyl
from .layout import (CD, PINION_XY, R_OUT, RATIO, U_CRADLE_OUT, U_HUB_END, U_POD_IN, Z_CEIL, Z_DECK, Z_TOP,
                     Z_TURRET, Z_UNDER)

# Mechanical sweep covers the full -30..+90 brief; the camera cable only reaches the bore up to tilt.maximum.
TILTS = list(range(P["tilt"]["minimum"], P["tilt"]["mechanical_maximum"] + 1, 10))
CABLE_TILTS = list(range(P["tilt"]["minimum"], P["tilt"]["maximum"] + 1, 10))
PANS = [P["pan"]["minimum"], 0, P["pan"]["maximum"]]
PROBE_D = 14.0
# Intentional press fits: interference expected, measured separately.
PRESS_FITS = ("pivot_pin|turret", "pod_cap|turret")


def _overlap(a, b):
    ba, bb = a.bounding_box(), b.bounding_box()
    return (ba.min.X < bb.max.X and bb.min.X < ba.max.X and ba.min.Y < bb.max.Y and
            bb.min.Y < ba.max.Y and ba.min.Z < bb.max.Z and bb.min.Z < ba.max.Z)


def _ivol(a, b):
    r = a & b
    return 0.0 if r is None else r.volume


def _depends(fa, fb):
    """Which pose variables change the relative placement of two frames."""
    fs = {fa, fb}
    if "cable" in fs:  # the cable keep-out changes shape with tilt, so nothing is rigid relative to it
        return {"pan", "tilt"}
    if len(fs) == 1 and "pinion" not in fs:
        return set()
    if "tilt" in fs and len(fs) == 2 and "turret" in fs:
        return {"tilt"}
    if "tilt" in fs:
        return {"pan", "tilt"}
    return {"pan"}


def interference(tilts=TILTS, pans=PANS):
    """Pairwise intersection volume (mm^3) between every part and purchased envelope.

    Each pair is evaluated at every pose that changes its relative placement. Keep-out vs keep-out
    pairs are skipped: the plug passages are used one at a time during assembly and both cables
    then share the bore.
    Returns {"a|b": (worst volume, pan, tilt)} for pairs whose bounding boxes ever overlapped.
    """
    worst = {}
    for pan in pans:
        for tilt in tilts:
            shapes = {**parts(pan, tilt), **components(pan, tilt)}
            for a, b in combinations(sorted(shapes), 2):
                if a.endswith("keepout") and b.endswith("keepout"):
                    continue
                dep = _depends(frame_of(a), frame_of(b))
                if ("pan" not in dep and pan != pans[0]) or ("tilt" not in dep and tilt != tilts[0]):
                    continue
                if not _overlap(shapes[a], shapes[b]):
                    continue
                v = _ivol(shapes[a], shapes[b])
                key = f"{a}|{b}"
                if v > worst.get(key, (-1,))[0]:
                    worst[key] = (v, pan, tilt)
    return worst


def bore_probe(pan=0, tilt=0):
    """Intersection of a 14 mm probe through deck, spindle, clip and turret with everything."""
    probe = cyl(PROBE_D, Z_TOP + 1 - (Z_UNDER - 10), z=Z_UNDER - 10)
    shapes = {**parts(pan, tilt), **components(pan, tilt)}
    for k in [k for k in shapes if k.endswith("keepout")]:
        shapes.pop(k)
    return {k: _ivol(probe, s) for k, s in shapes.items() if _overlap(probe, s)}


def _com_xy(shape):
    c = shape.center()
    return c.X, c.Y


def gear_geometry():
    placed = parts(0, 0)
    pinion_xy = _com_xy(placed["pan_pinion"])
    ring = placed["turret"] & (cyl(62, Z_CEIL - Z_TURRET - 1, z=Z_TURRET + 0.5) -
                               cyl(53.5, 20, z=Z_TURRET - 1))
    ring_xy = _com_xy(ring)
    shaft = components(0, 0)["pan_motor"] & cyl(12, 20, *PINION_XY, Z_DECK + 0.1)
    shaft_xy = _com_xy(shaft)
    dist = ((pinion_xy[0] - ring_xy[0]) ** 2 + (pinion_xy[1] - ring_xy[1]) ** 2) ** 0.5
    coax = ((pinion_xy[0] - shaft_xy[0]) ** 2 + (pinion_xy[1] - shaft_xy[1]) ** 2) ** 0.5
    pan = P["pan"]
    return {"center_distance": dist, "nominal": pan["module"] * (pan["ring_teeth"] - pan["pinion_teeth"]) / 2,
            "pinion_shaft_offset": coax, "ring_axis_offset": (ring_xy[0] ** 2 + ring_xy[1] ** 2) ** 0.5}


def envelope(pan=0, tilt=0):
    """Overall size at a pose. Footprint counts printed parts + camera body; plug and cable are reported apart."""
    shapes = list(parts(pan, tilt).values())
    shapes.append(frames(pan, tilt)["tilt"] * _camera_body())
    xs, ys, zs = [], [], []
    for s in shapes:
        bb = s.bounding_box()
        xs += [bb.min.X, bb.max.X]
        ys += [bb.min.Y, bb.max.Y]
        zs += [bb.min.Z, bb.max.Z]
    comps = components(pan, tilt)
    rear = max(c.bounding_box().max.Y for k, c in comps.items() if k in ("camera", "camera_cable_keepout"))
    return {"width_x": max(xs) - min(xs), "depth_y": max(ys) - min(ys), "height": max(zs) - min(zs),
            "plug_and_cable_overhang_rear": max(0.0, rear - R_OUT)}


def rear_extent():
    """Largest |y| reached by the camera cable keep-out, and largest rear y of the camera with its plug,
    over the tilt sweep at pan 0 (the cable exists only at the usable tilts)."""
    worst = 0.0
    for tilt in TILTS:
        comps = components(0, tilt)
        worst = max(worst, comps["camera"].bounding_box().max.Y)
        if "camera_cable_keepout" in comps:
            bb = comps["camera_cable_keepout"].bounding_box()
            worst = max(worst, bb.max.Y, -bb.min.Y)
    return worst


def _segment_distance(points, a, b):
    ab = b - a
    t = np.clip(((points[:, None, :] - a) * ab).sum(-1) / (ab * ab).sum(-1), 0, 1)
    closest = a + t[..., None] * ab
    return np.linalg.norm(points[:, None, :] - closest, axis=-1).min(axis=1)


def mesh_clearance(cd_delta=0.0, step_deg=0.05):
    """Smallest 2D gap (mm) between pinion and ring teeth over one ring tooth pitch, at centre distance
    CD + cd_delta. Negative = the teeth overlap by that much."""
    pan = P["pan"]
    pin = np.array(outline(pan["pinion_teeth"], pan["module"], pan["pressure_angle"], 1.0, 1.25, -pan["backlash"] / 2))
    cav = np.array(outline(pan["ring_teeth"], pan["module"], pan["pressure_angle"], 1.25, pan["ring_addendum"],
                           pan["backlash"] / 2))

    def rot(p, deg):
        c, s_ = np.cos(np.radians(deg)), np.sin(np.radians(deg))
        return p @ np.array([[c, s_], [-s_, c]])

    worst = np.inf
    centre = np.array([CD + cd_delta, 0.0])
    for a in np.arange(0, 360 / pan["ring_teeth"], step_deg):
        ring = rot(cav, a)
        near = np.linalg.norm(ring - centre, axis=1) < 11
        ring_seg = (ring, np.roll(ring, -1, axis=0))
        p = rot(pin, RATIO * a) + centre
        p = p[np.linalg.norm(p, axis=1) > CD - 2]
        d = _segment_distance(p, ring_seg[0][near], ring_seg[1][near])
        outside = ~Polygon2D(ring).contains_points(p)
        worst = min(worst, -d[outside].max() if outside.any() else d.min())
    return worst


def cradle_insertion(dx, lifts=(0, 1, 2, 4, 8, 15, 30, 60)):
    """Worst cradle/turret overlap when the cradle (pin out, tilt motor not yet fitted) is slid dx toward
    the arm and then lifted straight out. Returns (overlap mm^3, slide needed to clear the boss)."""
    placed = parts(0, 0)
    worst = max(_ivol(Pos(-dx, 0, dz) * placed["cradle"], placed["turret"]) for dz in lifts)
    return worst, U_HUB_END - U_POD_IN


def arm_gap():
    """Free side gap between the cradle wall and the slim arm (where the cradle slides to)."""
    from .layout import U_ARM_IN
    return U_ARM_IN - U_CRADLE_OUT


def clip_fit():
    """(overlap when the clip is lifted by the land height: > 0 = retained,
        worst clip/turret overlap while pushing the clip down from above through the opening)."""
    from .base import GROOVE, SPINDLE_TOP
    placed = parts(0, 0)
    lifted = Pos(0, 0, SPINDLE_TOP - GROOVE[1]) * placed["retaining_clip"]
    push = max(_ivol(Pos(0, 0, dz) * placed["retaining_clip"], placed["turret"]) for dz in (1, 3, 6, 10))
    return _ivol(lifted, placed["spindle"]), push


def holes():
    """Measured fastener holes: (name, nominal d, volume of material inside a probe of d - 0.05,
    volume inside a probe of d + 0.3). First must be ~0 (hole not undersize), second > 0 (not oversize)."""
    fa, base_cfg, sp = P["fasteners"], P["base"], P["spindle"]
    placed = parts(0, 0)
    from .layout import X_CAM, U_EAR, Z_POD, polar
    from .geometry import xcyl
    from .base import SPINDLE_PILOT_TOP, Z_LUG
    checks = []

    def probe(name, part, d, solid_at):
        checks.append((name, d, _ivol(placed[part], solid_at(d - 0.05)),
                       _ivol(placed[part], solid_at(d + 0.3))))

    for i, (x, y) in enumerate(ear_points()):
        probe(f"pan ear pilot {i}", "base_shell", fa["m3_pilot"], lambda d, x=x, y=y: cyl(d, 2.5, x, y, Z_UNDER + 0.2))
    for a in base_cfg["lug_angles"]:
        x, y = polar(base_cfg["lug_radius"], a)
        probe(f"plate lug pilot {a}", "base_shell", fa["m3_pilot"], lambda d, x=x, y=y: cyl(d, 6, x, y, Z_LUG + 0.5))
        probe(f"plate clearance {a}", "bottom_plate", fa["m3_clearance"], lambda d, x=x, y=y: cyl(d, 1.2, x, y, 2.7))
    for a in sp["screw_angles"]:
        x, y = polar(sp["screw_radius"], a)
        probe(f"spindle pilot {a}", "spindle", fa["m2_pilot"],
              lambda d, x=x, y=y: cyl(d, 2.3, x, y, SPINDLE_PILOT_TOP - 2.4))
        probe(f"deck clearance {a}", "base_shell", fa["m2_clearance"], lambda d, x=x, y=y: cyl(d, 0.8, x, y, Z_UNDER + 0.1))
    for y in (-P["motor"]["ear_pitch"] / 2, P["motor"]["ear_pitch"] / 2):
        probe(f"tilt ear pilot {y:+.1f}", "turret", fa["m3_pilot"],
              lambda d, y=y: xcyl(d, 5, X_CAM + U_EAR - 5.3, y, Z_POD))
    return checks


def printed_report():
    """Volume, validity and print-orientation size of every printed part."""
    bed = P["printer"]
    out = {}
    for name in PRINTED:
        s = print_oriented(name)
        bb = s.bounding_box()
        size = [bb.size.X, bb.size.Y, bb.size.Z]
        limit = [bed["bed"][0] - 2 * bed["margin"], bed["bed"][1] - 2 * bed["margin"], bed["bed"][2]]
        out[name] = {"valid": s.is_valid, "solids": len(s.solids()), "volume_mm3": s.volume,
                     "print_size": size, "fits_bed": all(a <= b for a, b in zip(size, limit))}
    return out


__all__ = ["PANS", "PROBE_D", "TILTS", "bore_probe", "envelope", "gear_geometry", "holes",
           "interference", "printed_report"]
