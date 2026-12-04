"""Rotating turret with integral yoke: round tilt-motor pod (+x) and slim pivot arm (-x)."""
from math import pi

from build123d import Axis, Circle, Vector, Plane, Polygon, Pos, RectangleRounded, extrude, fillet

from . import P
from .gears import gear_solid, outline
from .geometry import box, cyl, teardrop_x, tube, xcyl
from .layout import (FIT, MOTOR, PAN, R_OUT, R_POD, R_POD_BORE, TILT, U_ARM_IN, U_ARM_OUT,
                     U_BOSS_TIP, U_EAR, U_POCKET, U_POD_END, U_POD_IN, X_CAM,
                     Z_CEIL, Z_HUB_TOP, Z_POD, Z_TILT, Z_TOP, Z_TURRET)
from .tilt import CAP_SEAT, SEAT_D

T, SP, FA = P["turret"], P["spindle"], P["fasteners"]
NECK = 11.0  # half width of the pod stem foot (stays inside the turret silhouette)
FOOT = T["top_fillet"] + 0.5  # arm and stem start below the rounded top edge, so the round never notches them
SLOT_X = X_CAM + 46.0  # centre of the tilt-lead slot in the pod stem
PILOT_TILT = FA["screw_length"]["tilt_motor_m3"] - MOTOR["ear_thickness"] + 0.6  # thread + tip margin


def _yz(sketch, x0, length):
    return extrude(Plane.YZ.offset(x0) * sketch, length)


def _round_outer_edges(part, x_face, radius, z_min):
    edges = part.edges().filter_by_position(Axis.X, x_face - 0.01, x_face + 0.01)
    edges = [e for e in edges if e.center().Z > z_min]
    return part.fillet(radius, edges)


def pod_body():
    """Round pod on a stem that flares at 45 deg in both views, so it prints without support."""
    k = R_POD * 0.7071  # 45 deg point: below it the neck carries the pod
    neck = Polygon((-NECK, Z_TOP - FOOT), (NECK, Z_TOP - FOOT), (k, Z_POD - k), (-k, Z_POD - k), align=None)
    prof = Pos(0, Z_POD) * Circle(R_POD) + neck
    prof = fillet([v for v in prof.vertices() if Z_TOP + 1 < v.Y < Z_POD - 1], 7)
    x0, x1 = X_CAM + U_POD_IN, X_CAM + U_POD_END
    foot0, foot1 = X_CAM + 37.0, X_CAM + 55.0  # stem foot on the turret (holds the lead slot)
    z0 = Z_TOP - FOOT
    side = Polygon((foot0, z0), (foot1, z0), (x1, z0 + (x1 - foot1)),
                   (x1, Z_POD + 30), (x0, Z_POD + 30), (x0, z0 + (foot0 - x0)), align=None)
    side = fillet([v for v in side.vertices() if Z_TOP < v.Y < Z_POD], 5)
    body = _yz(prof, x0, x1 - x0) & extrude(Plane.XZ.offset(-40) * side, 80)
    body = _round_outer_edges(body, x1, 2.0, Z_POD - R_POD + 2)
    return _round_outer_edges(body, x0, 1.0, Z_POD - R_POD + 2)


def arm_body():
    r, foot = 8.5, 12.0
    prof = Pos(0, Z_TILT) * Circle(r) + Polygon((-foot, Z_TOP - FOOT), (foot, Z_TOP - FOOT), (r, Z_TILT), (-r, Z_TILT),
                                                align=None)
    body = _yz(prof, X_CAM - U_ARM_OUT, U_ARM_OUT - U_ARM_IN) & cyl(2 * R_OUT, 120)  # outer face continues the turret wall
    return _round_outer_edges(body, X_CAM - U_ARM_IN, 0.8, Z_TOP + 2)


def turret():
    t = cyl(2 * R_OUT, Z_TOP - Z_TURRET, z=Z_TURRET)
    t = t.fillet(T["top_fillet"], t.edges().group_by(Axis.Z)[-1])
    t = _blend_yoke(t + (pod_body() + arm_body()))
    t = t.chamfer(0.4, None, t.edges().group_by(Axis.Z)[0])
    ring = gear_solid(outline(PAN["ring_teeth"], PAN["module"], PAN["pressure_angle"], 1.25,
                              PAN["ring_addendum"], PAN["backlash"] / 2), Z_CEIL - Z_TURRET + 0.01)
    t -= Pos(0, 0, Z_TURRET - 0.01) * ring
    hub_bore = SP["outer"] + FIT["sliding"]
    t += tube(24.6, hub_bore, Z_HUB_TOP - Z_TURRET, z=Z_TURRET)
    t -= cyl(hub_bore, Z_HUB_TOP - Z_TURRET + 2, z=Z_TURRET - 1)
    t -= cyl(T["opening"], Z_TOP, z=Z_HUB_TOP)  # clip access + camera cable entry into the bore
    t = t.fillet(1.0, _opening_edges(t))
    w, h = T["channel"]  # tilt-motor lead: pod -> stem slot -> turret channel -> bore
    t -= box(X_CAM + 53, w, h, (X_CAM + 53) / 2, 0, Z_HUB_TOP)
    sx, sy = T["slot"]
    t -= Pos(SLOT_X, 0, Z_HUB_TOP) * extrude(RectangleRounded(sx, sy, 1.0), Z_POD - Z_HUB_TOP)
    t -= _pod_cavities()
    # pivot pin hole (press fit) with a flush head counterbore
    pin_d, head_d, head_t = TILT["pin"]
    t -= xcyl(pin_d + FIT["press"], U_ARM_OUT - U_ARM_IN + 2, X_CAM - U_ARM_OUT - 1, 0, Z_TILT)
    t -= xcyl(head_d + 0.4, head_t + 0.02, X_CAM - U_ARM_OUT - 0.01, 0, Z_TILT)
    return t


def _opening_edges(t):
    """Top rim of the centre opening: the full circle of its diameter at the turret top."""
    return [e for e in t.edges().filter_by_position(Axis.Z, Z_TOP - 0.01, Z_TOP + 0.01)
            if abs(e.length - pi * T["opening"]) < 0.05]


def _blend_yoke(t):
    """Concave round where the arm and the pod stem rise out of the turret top."""
    edges = [e for e in t.edges().filter_by_position(Axis.Z, Z_TOP - 0.01, Z_TOP + 0.01)
             if Vector(e.center().X, e.center().Y).length < R_OUT - 1]
    return t.fillet(T["blend"], edges)


def _pod_cavities():
    x0 = X_CAM
    bore = 2 * R_POD_BORE
    cav = teardrop_x(bore, U_POD_END - CAP_SEAT - U_EAR + 1.0, x0 + U_EAR, 0, Z_POD)
    cav -= box(80, 80, 20, x0 + U_POD_END, 0, Z_POD + 17.5)  # flat 25 mm bridge; keeps the 45 deg roof inside the pod wall
    cav += xcyl(SEAT_D, CAP_SEAT + 1, x0 + U_POD_END - CAP_SEAT, 0, Z_POD)
    hub = TILT["hub"] + FIT["moving"]
    pocket = teardrop_x(hub, U_POCKET - U_POD_IN + 1, x0 + U_POD_IN - 1, 0, Z_TILT)
    boss_od, boss_id = TILT["boss"]
    pocket -= xcyl(boss_od, U_POCKET - U_BOSS_TIP + 0.01, x0 + U_BOSS_TIP, 0, Z_TILT)
    cav += pocket
    cav += xcyl(boss_id, U_EAR - U_BOSS_TIP + 2, x0 + U_BOSS_TIP - 1, 0, Z_TILT)
    # loose counterbore on purpose: the motor centres itself on the cradle socket before its screws are tightened
    boss_d, boss_h = MOTOR["boss"]
    cav += xcyl(boss_d + 0.6, boss_h + 0.3, x0 + U_EAR - boss_h - 0.3, 0, Z_TILT)
    for y in (-MOTOR["ear_pitch"] / 2, MOTOR["ear_pitch"] / 2):
        cav += xcyl(FA["m3_pilot"], PILOT_TILT, x0 + U_EAR - PILOT_TILT, y, Z_POD)
    return cav
