"""Tilting parts: camera cradle, pivot pin and the pod accent cap."""
from build123d import Axis, Box, Pos, Rot

from .geometry import box, cyl, tube, xcyl
from .layout import (CAM, FIT, MOTOR, R_POD_BORE, TILT, U_ARM_OUT, U_BOSS_TIP,
                     U_CRADLE_IN, U_CRADLE_OUT, U_HUB_END, U_POD_END, X_CAM, Z_POD, Z_TILT)

WALL = TILT["cradle_wall"]
POCKET_Y = CAM["depth"] / 2 + FIT["camera_side"] / 2
POCKET_Z = -CAM["height"] / 2 - FIT["camera_side"] / 2
Y_OUT = POCKET_Y + 1.6
Z_BOTTOM = POCKET_Z - WALL
LIP_H = 2.4
# side profile concentric with the camera's rounded edges
OUTER_R = CAM["corner_radius"] + FIT["camera_side"] / 2 + WALL
CAP_SEAT = 4.0  # round depth of the pod opening: cap face + spigot
SEAT_D = 2 * R_POD_BORE + 0.2


def _xsocket(d, flats, length, x):
    """Double-D socket along +x with flats facing +-y (matches the tilt motor shaft at tilt 0)."""
    s = cyl(d, length) & box(d + 1, flats, length)
    return Pos(x, 0, 0) * Rot(0, 90, 0) * s


def cradle():
    """Tilt frame: origin on the tilt axis = camera centre."""
    top = TILT["cradle_top"]
    c = Pos(0, 0, (Z_BOTTOM + top) / 2) * Box(2 * U_CRADLE_OUT, 2 * Y_OUT, top - Z_BOTTOM)
    c = c.fillet(OUTER_R, c.edges().filter_by(Axis.X))
    pocket = Pos(0, 0, POCKET_Z + 40) * Box(2 * U_CRADLE_IN, 2 * POCKET_Y, 80)
    pocket = pocket.fillet(CAM["corner_radius"] + FIT["camera_side"] / 2,
                           pocket.edges().filter_by(Axis.Y).group_by(Axis.Z)[0])
    c -= pocket
    for s in (-1, 1):  # open front (lens) and rear (plug), keep low lips
        c -= box(2 * U_CRADLE_IN, 10, 60, 0, s * (POCKET_Y + 5 - 0.01), POCKET_Z + LIP_H)
    x0, x1 = TILT["cable_notch"]  # rear lip gap for the right-angle plug and its cable
    c -= box(x1 - x0, 10, 60, (x0 + x1) / 2, POCKET_Y + 5 - 0.01, Z_BOTTOM - 1)
    lip_w, lip_h = TILT["lip"]
    for s in (-1, 1):  # snap lips over the camera's rounded top edges
        lip = box(lip_w + 0.5, 34, lip_h, s * (U_CRADLE_IN - lip_w / 2 + 0.25), 0, top - lip_h)
        c += lip.chamfer(0.6, None, lip.edges().filter_by(Axis.Y).group_by(Axis.Z)[-1]
                         .sort_by(lambda e: abs(e.center().X))[:1])
    # motor-side hub: journal over the pod boss + double-D socket on the shaft
    boss_od = TILT["boss"][0]
    c += xcyl(TILT["hub"], U_HUB_END - U_CRADLE_OUT + 0.5, U_CRADLE_OUT - 0.5, 0, 0)
    c -= xcyl(boss_od + FIT["sliding"], U_HUB_END - U_BOSS_TIP + 1.3, U_BOSS_TIP - 0.3, 0, 0)
    sd = MOTOR["shaft_diameter"] + FIT["sliding"] + 0.1
    c -= _xsocket(sd, MOTOR["shaft_flats"] + FIT["shaft_diametral"], U_BOSS_TIP - U_CRADLE_IN + 1, U_CRADLE_IN - 1)
    # pivot side: plain hole in the flush wall, so the cradle drops in before the pin goes in
    c -= xcyl(TILT["pin"][0] + FIT["sliding"], WALL + 2, -U_CRADLE_OUT - 1, 0, 0)
    return c


def pivot_pin():
    """Turret frame. Head sits flush in the arm; shank ends 0.2 mm short of the camera pocket."""
    pin_d, head_d, head_t = TILT["pin"]
    shank = U_ARM_OUT - head_t - (U_CRADLE_IN + 0.2)
    pin = cyl(head_d, head_t) + cyl(pin_d, shank, z=head_t - 0.01)
    return Pos(X_CAM - U_ARM_OUT, 0, Z_TILT) * Rot(0, 90, 0) * pin


def pod_cap():
    """Flush press-in accent disc ('camera island') closing the pod. Turret frame.

    A plain spigot centres it; four crush ribs hold it. A blade in the 0.3 mm reveal lifts it out.
    """
    face = 2 * R_POD_BORE - 0.6
    t = TILT["cap"]
    cap = cyl(face, t)
    for r in (6.0, 11.0, 16.0):
        cap -= tube(2 * r + 1.0, 2 * r - 1.0, 0.4, z=-0.01)
    spigot_d, spigot_len = SEAT_D - 0.2, CAP_SEAT - t - 0.2
    cap += tube(spigot_d, spigot_d - 3.2, spigot_len, z=t - 0.01)
    count, interference = TILT["cap_ribs"]
    rib_h = 0.1 + interference
    for i in range(count):
        rib = box(rib_h + 0.2, 1.0, spigot_len - 0.8, spigot_d / 2 + rib_h / 2 - 0.1, 0, t)  # 0.8 plain lead-in
        cap += Rot(0, 0, 45 + i * 360 / count) * rib
    # built face-down (print orientation); front face ends flush with the pod end
    return Pos(X_CAM + U_POD_END, 0, Z_POD) * Rot(0, -90, 0) * cap
