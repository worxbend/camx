"""Fixed base: shell with deck, bottom plate, spindle, retaining clip, pan pinion."""
from build123d import Axis, Cone, Plane, Polygon, Pos, Rot, SlotCenterToCenter, SlotOverall, extrude, revolve

from . import P
from .components import (ESP_Y, ULN_X, ULN_Y, USB_C, USB_PORT_Z, USB_Y_REAR, Z_BOARD, Z_USB,
                         ear_points)
from .gears import gear_solid, outline
from .geometry import BOTTOM, box, cyl, double_d, tube
from .layout import (BASE, CAM, FIT, MOTOR, PAN, PINION_XY, R_IN, R_OUT, Z_DECK, Z_FLOOR,
                     Z_HUB_TOP, Z_TURRET, Z_UNDER, polar)

FA, SP = P["fasteners"], P["spindle"]
PAD = 1.6  # bottom-plate screw pad height
Z_LUG = Z_FLOOR + PAD
GROOVE = (Z_HUB_TOP + 0.1, Z_HUB_TOP + 1.4)  # clip groove z range on the spindle
SPINDLE_TOP = GROOVE[1] + SP["land"]
# Spindle seat: short round pocket, then a 45 deg cone, so the base prints deck-down without an overhang.
SEAT_R = SP["flange"] / 2 + 0.2
SEAT_CONE_TOP = Z_DECK - 1.0
SEAT_CONE_H = SEAT_R - (SP["outer"] / 2 + 0.2)
SPINDLE_PILOT_TOP = Z_DECK + 0.3  # 0.3 mm below the thrust face
PLATE_HEAD_TOP = 0.99 + 1.6  # top of the bottom-plate screw head recess


def _reveal():
    """Dark ring under the shadow gap, with a 45 deg lower face (no droop when printed deck-down)."""
    prof = Polygon((R_OUT - 1, Z_DECK + 0.2), (R_OUT + 1, Z_DECK + 0.2), (R_OUT + 1, Z_DECK - 2.8),
                   (R_OUT - 1, Z_DECK - 0.8), align=None)
    return revolve(Plane.XZ * prof, Axis.Z)


def _lug(angle):
    x, y = polar(BASE["lug_radius"], angle)
    h = Z_UNDER - Z_LUG + 0.5
    web_len = R_IN + 0.5 - BASE["lug_radius"]
    col = cyl(7, h, x, y, Z_LUG) + Rot(0, 0, angle) * box(web_len, 5, h, BASE["lug_radius"] + web_len / 2, 0, Z_LUG)
    return col - cyl(FA["m3_pilot"], 8, x, y, Z_LUG - 0.1)


def _spindle_seat():
    seat = cyl(2 * SEAT_R, 2, z=SEAT_CONE_TOP)
    seat += Pos(0, 0, SEAT_CONE_TOP - SEAT_CONE_H) * Cone(SEAT_R - SEAT_CONE_H, SEAT_R, SEAT_CONE_H, align=BOTTOM)
    seat += cyl(2 * (SEAT_R - SEAT_CONE_H), 6, z=Z_UNDER - 1)
    for a in SP["screw_angles"]:
        seat += cyl(FA["m2_clearance"], Z_DECK - Z_UNDER + 1, *polar(SP["screw_radius"], a), Z_UNDER - 1)
    return seat


def _usb_port():
    w, h = P["boards"]["usb_c_plug"]
    port = Pos(0, 0, USB_PORT_Z) * extrude(Plane.XZ.offset(-(R_IN - 0.5)) * SlotOverall(w, h), -6)
    chamfer = Plane.XZ.offset(-(R_OUT + 0.6)) * SlotOverall(w + 2.4, h + 2.4)
    port += Pos(0, 0, USB_PORT_Z) * extrude(chamfer, 1.2, taper=45)
    # shallow pocket for the board corners; the wall keeps >= 1.4 mm there
    port += box(USB_C[0] + 0.2, 1.2, USB_C[2] + 0.2, 0, USB_Y_REAR - 0.5, Z_USB - 0.1)
    return port


def base_shell():
    shell = cyl(2 * R_OUT, Z_DECK) - cyl(2 * R_IN, Z_UNDER + 1, z=-1)
    bottom_edge = shell.edges().filter_by(Axis.Z, reverse=True).group_by(Axis.Z)[0].sort_by(lambda e: -e.radius)[:1]
    shell = shell.chamfer(BASE["bottom_chamfer"], None, bottom_edge)  # shadow line: the base floats
    shell -= _reveal()
    for a in BASE["lug_angles"]:
        shell += _lug(a)
    shell -= _spindle_seat()
    # pan motor: shaft hole, locating boss counterbore, ear pilots through the deck (tips stay 1 mm below the top)
    shell -= cyl(6, 6, *PINION_XY, Z_UNDER - 1)
    shell -= cyl(MOTOR["boss"][0] + FIT["locating"], MOTOR["boss"][1] + 0.3, *PINION_XY, Z_UNDER - 0.01)
    for x, y in ear_points():
        shell -= cyl(FA["m3_pilot"], BASE["deck"] + 0.02, x, y, Z_UNDER - 0.01)
    shell -= _usb_port()
    nx, ny = polar(R_OUT, BASE["cable_exit_angle"])
    notch = box(8, CAM["cable_diameter"] + 2, Z_FLOOR + CAM["cable_diameter"] + 2.5, z=-1)
    shell -= Pos(nx, ny, 0) * Rot(0, 0, BASE["cable_exit_angle"]) * notch
    return shell


def bottom_plate():
    t = BASE["floor"]
    plate = cyl(2 * (R_IN - FIT["sliding"]), t)
    for a in BASE["lug_angles"]:
        x, y = polar(BASE["lug_radius"], a)
        plate += cyl(7, PAD, x, y, t)
        plate -= cyl(FA["m3_head"][0] + 0.6, PLATE_HEAD_TOP - 0.99, x, y, 0.99)
        plate -= cyl(FA["m3_clearance"], t + PAD + 1, x, y, -0.5)
    for a in BASE["foot_angles"]:  # rubber foot recesses; three of them cover the screw heads
        plate -= cyl(9, 1.0, *polar(BASE["lug_radius"], a), -0.01)
    for i in range(-3, 4):  # underside vent micro-slots
        plate -= Pos(3.0 * i, -10, -1) * extrude(Rot(0, 0, 90) * SlotCenterToCenter(8, 1.0), t + 2)
    # locating ribs: ESP32 front rail + rear tabs, USB-C pad and pocket, lower ULN2003 stops
    rib = 5.0
    plate += box(54, 1.2, rib, 0, ESP_Y[0] - 0.8, t)
    plate += box(18, 1.2, rib, 16, ESP_Y[1] + 0.8, t)
    usb_back = USB_Y_REAR - USB_C[1]
    plate += box(USB_C[0], USB_C[1] - 4, Z_USB - t, 0, usb_back + USB_C[1] / 2, t)  # pad stops 2 mm short of the wall
    plate += box(USB_C[0] + 2.8, 1.2, rib + Z_USB - Z_BOARD, 0, usb_back - 0.8, t)
    for s in (-1, 1):
        plate += box(1.2, 13, rib + Z_USB - Z_BOARD, s * (USB_C[0] / 2 + 0.8), usb_back + 6.5, t)
    plate += box(1.2, 6, rib, ULN_X[0] - 0.8, 0, t)
    plate += box(1.2, 6, rib, ULN_X[1] + 0.8, 0, t)
    plate += box(6, 1.2, rib, -12, ULN_Y[1] + 0.8, t)
    return plate


def spindle():
    """Hollow journal post. Its conical flange sits in the deck seat; 3 screws from inside the base."""
    cone_bottom = SEAT_CONE_TOP - 0.2 - SEAT_CONE_H
    r_flange = SP["flange"] / 2
    s = cyl(SP["flange"], Z_TURRET - (SEAT_CONE_TOP - 0.2), z=SEAT_CONE_TOP - 0.2)
    s += Pos(0, 0, cone_bottom) * Cone(r_flange - SEAT_CONE_H, r_flange, SEAT_CONE_H, align=BOTTOM)
    s += cyl(SP["outer"], SPINDLE_TOP - Z_TURRET, z=Z_TURRET)
    s = s.chamfer(SP["lead_in"], None, s.edges().group_by(Axis.Z)[-1].sort_by(lambda e: -e.radius)[:1])
    s -= tube(SP["outer"] + 2, SP["groove"], GROOVE[1] - GROOVE[0], z=GROOVE[0])
    s -= cyl(SP["bore"], SPINDLE_TOP - cone_bottom + 2, z=cone_bottom - 1)
    for a in SP["screw_angles"]:
        s -= cyl(FA["m2_pilot"], SPINDLE_PILOT_TOP - cone_bottom + 1, *polar(SP["screw_radius"], a), cone_bottom - 1)
    return s


def clip():
    """Printed C-clip, pushed straight down over the spindle's lead-in into the groove above the turret hub."""
    od, t, opening = SP["clip"]
    c = tube(od, SP["groove"] + 0.4, t, z=GROOVE[0] + 0.1)
    return c - box(opening, od, t + 2, 0, -od / 2, GROOVE[0] - 1)


def pinion(pan=0):
    m = MOTOR
    g = gear_solid(outline(PAN["pinion_teeth"], PAN["module"], PAN["pressure_angle"], 1.0, 1.25,
                           -PAN["backlash"] / 2), PAN["pinion_face"])
    bore_d = m["shaft_diameter"] + FIT["shaft_diametral"]
    g -= double_d(bore_d, m["shaft_flats"] + FIT["shaft_diametral"], PAN["pinion_face"] - 0.5, z=-0.01)
    from .layout import PINION_Z, RATIO
    return Pos(*PINION_XY, PINION_Z) * Rot(0, 0, RATIO * pan) * g

