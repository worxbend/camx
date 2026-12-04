"""Involute spur pinion and internal ring outline (own generator, no extra deps)."""
from math import acos, cos, pi, sin, tan

from build123d import Polygon, extrude


def _inv(a):
    return tan(a) - a


def outline(teeth, module, pressure_deg, addendum, dedendum, thickness_delta, steps=7):
    """Closed polygon of an external involute gear, tooth 0 centred on +X.

    thickness_delta adds to the circular tooth thickness at the pitch circle
    (negative = thinner tooth = backlash). Used as-is for the pinion and as the
    cavity of an internal ring (the cavity 'teeth' are the ring's tooth spaces).
    """
    pa = pressure_deg * pi / 180
    rp = module * teeth / 2
    rb = rp * cos(pa)
    ra = rp + addendum * module
    rf = rp - dedendum * module
    psi_p = (pi * module / 2 + thickness_delta) / (2 * rp)

    def half(r):
        return psi_p + _inv(pa) - _inv(acos(rb / max(r, rb)))

    if half(ra) <= 0:
        raise ValueError("pointed teeth: reduce addendum or backlash")
    r0 = max(rb, rf)
    radii = [r0 + (ra - r0) * i / steps for i in range(steps + 1)]
    flank = ([(rf, half(rb))] if rf < rb else []) + [(r, half(r)) for r in radii]
    pts = []
    pitch = 2 * pi / teeth
    for k in range(teeth):
        c = k * pitch
        side = [(r, c - a) for r, a in flank]
        side += [(ra, c)]
        side += [(r, c + a) for r, a in reversed(flank)]
        gap_start, gap_end = c + flank[0][1], c + pitch - flank[0][1]
        side += [(rf, gap_start + (gap_end - gap_start) * i / 3) for i in (1, 2)]
        pts += side
    return [(r * cos(a), r * sin(a)) for r, a in pts]


def gear_solid(points, height):
    return extrude(Polygon(*points, align=None), height)
