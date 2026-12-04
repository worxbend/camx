"""Pose functions: place printed parts and purchased envelopes for a pan/tilt pose."""
from functools import lru_cache

from build123d import Location, Pos, Rot

from . import base, cable, components as comp, tilt as tilt_parts, turret as turret_parts
from .layout import RATIO, X_CAM, Z_TILT

# frame of each printed part: 'base' fixed, 'turret' pans, 'tilt' pans and tilts
PRINTED = {
    "base_shell": ("base", base.base_shell),
    "bottom_plate": ("base", base.bottom_plate),
    "spindle": ("base", base.spindle),
    "retaining_clip": ("base", base.clip),
    "pan_pinion": ("pinion", base.pinion),
    "turret": ("turret", turret_parts.turret),
    "pod_cap": ("turret", tilt_parts.pod_cap),
    "pivot_pin": ("turret", tilt_parts.pivot_pin),
    "cradle": ("tilt", tilt_parts.cradle),
}

# rotation from assembled orientation to print orientation (bed = z min)
PRINT_ROT = {
    "base_shell": (180, 0, 0),
    "pan_pinion": (180, 0, 0),
    "pod_cap": (0, 90, 0),
    "pivot_pin": (0, -90, 0),
}
PRINT_NOTE = {
    "base_shell": "deck face down, open bottom up",
    "bottom_plate": "outside face down",
    "spindle": "flange down",
    "retaining_clip": "flat",
    "pan_pinion": "closed top down",
    "turret": "as assembled, flat underside down (tree support only inside the gear cavity)",
    "pod_cap": "accent face down",
    "pivot_pin": "head down",
    "cradle": "floor down (support under the motor-side hub only)",
}


@lru_cache(maxsize=None)
def _shape(name):
    return PRINTED[name][1]()


def frames(pan=0.0, tilt=0.0):
    turret = Location((0, 0, 0), (0, 0, pan))
    tilt_frame = turret * Pos(X_CAM, 0, Z_TILT) * Rot(-tilt, 0, 0)
    return {"base": Location(), "turret": turret, "tilt": tilt_frame}


def parts(pan=0.0, tilt=0.0):
    f = frames(pan, tilt)
    out = {}
    for name, (frame, _) in PRINTED.items():
        out[name] = base.pinion(pan) if frame == "pinion" else f[frame] * _shape(name)
    return out


def components(pan=0.0, tilt=0.0):
    f = frames(pan, tilt)
    out = {
        "pan_motor": comp.pan_motor(pan),
        "tilt_motor": f["turret"] * comp.tilt_motor(tilt),
        "driver_lower": comp.uln_lower(),
        "driver_upper": comp.uln_upper(),
        "esp32": comp.esp32(),
        "usb_c_board": comp.usb_c(),
        "camera": f["tilt"] * _camera(),
        "screws_base": _base_screws(),
        "screws_tilt": f["turret"] * _tilt_screws(),
        "cable_keepout": _keepout(),
        "tilt_lead_keepout": f["turret"] * _lead(),
        "usb_plug_keepout": comp.usb_plug_keepout(),
    }
    if tilt in cable.stored_paths():  # a cable path exists only for the usable tilt range, every 10 deg
        out["camera_cable_keepout"] = f["turret"] * _camera_cable(int(tilt))
    return out


@lru_cache(maxsize=None)
def _camera_cable(tilt):
    return cable.keepout(tilt)


@lru_cache(maxsize=None)
def _base_screws():
    return comp.base_screws()


@lru_cache(maxsize=None)
def _tilt_screws():
    return comp.tilt_screws()


@lru_cache(maxsize=None)
def _camera():
    return comp.camera()


@lru_cache(maxsize=None)
def _camera_body():
    return comp.camera_body()


@lru_cache(maxsize=None)
def _lead():
    return comp.tilt_lead_keepout()


@lru_cache(maxsize=None)
def _keepout():
    return comp.cable_keepout()


def frame_of(name):
    """Which moving frame a part or component belongs to (used to skip constant pairs)."""
    if name in PRINTED:
        return PRINTED[name][0]
    return {"tilt_motor": "turret", "tilt_lead_keepout": "turret", "screws_tilt": "turret", "camera": "tilt",
            "camera_cable_keepout": "cable"}.get(name, "base")


def print_oriented(name):
    shape = _shape(name) if PRINTED[name][0] != "pinion" else base.pinion(0)
    shape = Rot(*PRINT_ROT.get(name, (0, 0, 0))) * shape
    bb = shape.bounding_box()
    return Pos(-(bb.min.X + bb.max.X) / 2, -(bb.min.Y + bb.max.Y) / 2, -bb.min.Z) * shape


__all__ = ["PRINTED", "PRINT_NOTE", "RATIO", "components", "frame_of", "frames", "parts", "print_oriented"]
