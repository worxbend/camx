"""Purchased-part envelopes, fasteners and cable keep-outs (not printed). Dimensions from parameters.json."""
from build123d import Axis, Box, Circle, FilletPolyline, Plane, Pos, Rot, SlotOverall, extrude, sweep

from . import P
from .geometry import box, cyl, double_d
from .layout import (BASE, CAM, MOTOR, MOTOR_DIR, PINION_XY, R_IN, RATIO, U_EAR, X_CAM, Z_FLOOR,
                     Z_HUB_TOP, Z_POD, Z_TILT, Z_TOP, Z_UNDER, polar)

M, FA, BOARDS = MOTOR, P["fasteners"], P["boards"]
SCREW_LEN = FA["screw_length"]


def motor(shaft_angle=0):
    """28BYJ-48 in its own frame: shaft on +z from the ear face z=0, body on -y."""
    off, d = M["shaft_offset"], M["depth"]
    body = cyl(M["diameter"], d, y=-off, z=-d)
    ears = box(M["ear_pitch"], M["ear_diameter"], M["ear_thickness"], y=-off, z=-M["ear_thickness"])
    for x in (-M["ear_pitch"] / 2, M["ear_pitch"] / 2):
        ears += cyl(M["ear_diameter"], M["ear_thickness"], x, -off, -M["ear_thickness"])
        ears -= cyl(M["ear_hole"], 3, x, -off, -2)
    w, protrude, length = M["wire_box"]
    r = M["diameter"] / 2
    wires = box(w, protrude + 6, length, y=-off - r - protrude + (protrude + 6) / 2, z=-d)
    boss = cyl(M["boss"][0], M["boss"][1])
    round_len = M["shaft_length"] - M["flat_length"]
    shaft = cyl(M["shaft_diameter"], round_len) + double_d(
        M["shaft_diameter"], M["shaft_flats"], M["flat_length"], z=round_len)
    return body + ears + wires + boss + Rot(0, 0, shaft_angle) * shaft


def ear_points():
    """Pan motor ear hole centres (world xy)."""
    bx, by = (PINION_XY[0] + polar(M["shaft_offset"], MOTOR_DIR)[0],
              PINION_XY[1] + polar(M["shaft_offset"], MOTOR_DIR)[1])
    ex, ey = polar(M["ear_pitch"] / 2, MOTOR_DIR + 90)
    return [(bx + ex, by + ey), (bx - ex, by - ey)]


def pan_motor(pan=0):
    loc = Pos(*PINION_XY, Z_UNDER) * Rot(0, 0, MOTOR_DIR - 270)
    # the pinion turns RATIO x the turret; express the shaft angle in the motor frame
    return loc * motor(RATIO * pan - (MOTOR_DIR - 270))


def tilt_motor(tilt=0):
    """Turret frame. Shaft = tilt axis pointing -x into the cradle, body below it."""
    plane = Plane(origin=(X_CAM + U_EAR, 0, Z_TILT), x_dir=(0, -1, 0), z_dir=(-1, 0, 0))
    return plane.location * motor(tilt)


def camera_body():
    """Camera body in the tilt frame (origin on the tilt axis, looking -y)."""
    body = Box(CAM["width"], CAM["depth"], CAM["height"])
    return body.fillet(CAM["corner_radius"], body.edges().filter_by(Axis.Y))


def camera():
    """Camera body plus the right-angle USB-C plug overmold on its rear face."""
    plug = CAM["plug"]
    head = box(plug["width"], plug["depth"], plug["above"] + plug["below"],
               y=CAM["depth"] / 2 + plug["depth"] / 2, z=-plug["below"])
    return camera_body() + head


# ---- electronics in the base --------------------------------------------------------------

DRIVER, ESP32, USB_C = BOARDS["driver"], BOARDS["esp32"], BOARDS["usb_c"]
Z_BOARD = Z_FLOOR + 0.2
ULN_X = (-39.5, -7.5)
ULN_Y = (-17.0, 18.0)
Z_ULN_UPPER = Z_UNDER - BOARDS["driver_tape"] - DRIVER[2]  # inverted under the deck on foam tape
ESP_Y = (-31.7, -17.7)
USB_Y_REAR = R_IN  # receptacle face at the inner wall; the plug overmold enters through the wall
Z_USB = Z_BOARD + BOARDS["usb_c_pad"]
USB_PORT_Z = Z_USB + 1.6 + 1.6  # receptacle centre: 1.6 mm PCB + half the 3.2 mm shell


def _driver(z0, face_up):
    """ULN2003 envelope plus keep-outs for the mated JST-XH plug and the soldered header wires.

    JST socket at the front-left corner, input/power header at the rear-right corner of a board
    lying face-up. The upper board is flipped about the y axis, which mirrors those corners in x.
    """
    xc, yc = sum(ULN_X) / 2, sum(ULN_Y) / 2
    env = box(DRIVER[1], DRIVER[0], DRIVER[2], xc, yc, z0)
    side = 1 if face_up else -1
    top = z0 + DRIVER[2] if face_up else z0
    for (w, d, h), corner in ((BOARDS["driver_jst_zone"], (-1, -1)), (BOARDS["driver_header_zone"], (1, 1))):
        x = xc + side * corner[0] * (DRIVER[1] - w) / 2
        y = yc + corner[1] * (DRIVER[0] - d) / 2
        env += box(w, d, h, x, y, top if face_up else top - h)
    return env


def uln_lower():
    return _driver(Z_BOARD, face_up=True)


def uln_upper():
    return _driver(Z_ULN_UPPER, face_up=False)


def esp32():
    """ESP32 DevKitC standing on its long edge along the front chord, USB end at +x."""
    return box(ESP32[0], ESP32[2], ESP32[1], 0, sum(ESP_Y) / 2, Z_BOARD)


def usb_c():
    return box(USB_C[0], USB_C[1], USB_C[2], 0, USB_Y_REAR - USB_C[1] / 2, Z_USB)


def usb_plug_keepout():
    """Room for a USB-C plug overmold (not just the metal shell) up to the receptacle face."""
    w, h = BOARDS["usb_c_plug"]
    return Pos(0, 0, USB_PORT_Z) * extrude(Plane.XZ.offset(-USB_Y_REAR) * SlotOverall(w, h), -20)


# ---- fasteners (core = pilot - 0.1, so a screw intersects its host only if the pilot is too short) ----

def _screw(core, length, head, at, direction=(0, 0, 1)):
    """Screw whose head bears at point 'at' and whose shank runs along 'direction'."""
    head_d, head_h = head
    s = cyl(core, length) + cyl(head_d, head_h, z=-head_h)
    return Plane(origin=at, z_dir=direction).location * s


def base_screws():
    from .base import PLATE_HEAD_TOP
    sp = P["spindle"]
    m2 = (FA["m2_pilot"] - 0.1, FA["m2_head"])
    m3 = (FA["m3_pilot"] - 0.1, FA["m3_head"])
    screws = [_screw(m2[0], SCREW_LEN["spindle_m2"], m2[1], (*polar(sp["screw_radius"], a), Z_UNDER))
              for a in sp["screw_angles"]]
    screws += [_screw(m3[0], SCREW_LEN["pan_motor_m3"], m3[1], (x, y, Z_UNDER - M["ear_thickness"]))
               for x, y in ear_points()]
    screws += [_screw(m3[0], SCREW_LEN["bottom_plate_m3"], m3[1], (*polar(BASE["lug_radius"], a), PLATE_HEAD_TOP))
               for a in BASE["lug_angles"]]
    return sum(screws[1:], screws[0])


def tilt_screws():
    """Turret frame: tilt motor ear screws, heads inside the pod, shanks toward the cradle."""
    core, head = FA["m3_pilot"] - 0.1, FA["m3_head"]
    a, b = (_screw(core, SCREW_LEN["tilt_motor_m3"], head, (X_CAM + U_EAR + M["ear_thickness"], y, Z_POD), (-1, 0, 0))
            for y in (-M["ear_pitch"] / 2, M["ear_pitch"] / 2))
    return a + b


# ---- cable passages ---------------------------------------------------------------------------

def tilt_lead_keepout():
    """Turret frame. Passage of the tilt-motor JST-XH 5-pin plug (14.9 x 5.8 x 9.8 mm), face first:
    down the stem slot, a turn at its foot, along the turret channel, then sideways down the bore."""
    from .turret import SLOT_X
    w, t, h = M["xh_plug"]
    z0 = Z_HUB_TOP + 0.05
    top = Z_POD - M["diameter"] / 2 - M["wire_box"][1] - 0.5  # just below the wire cover
    down = box(t, w, top - z0, SLOT_X, 0, z0)
    turn = box(h + 0.4, w, (h ** 2 + t ** 2) ** 0.5, SLOT_X, 0, z0)
    x_open = P["turret"]["opening"] / 2
    along = box(SLOT_X - x_open, w, t, (SLOT_X + x_open) / 2, 0, z0)
    bore = box(h, t, Z_TOP + 2 - Z_UNDER, 0, 0, Z_UNDER)  # lifted out of the channel end, dropped in on edge
    return down + turn + along + bore


def cable_keepout():
    """Camera USB cable inside the base: down the bore, R20 bend, out of the notch."""
    bend = CAM["bend_radius"]
    zc = Z_FLOOR + CAM["cable_diameter"] / 2 + 0.7
    end = polar(R_IN + 4, BASE["cable_exit_angle"])
    path = FilletPolyline((0, 0, Z_UNDER), (0, 0, zc), (end[0], end[1], zc), radius=bend)
    profile = Plane(origin=(0, 0, Z_UNDER), z_dir=(0, 0, -1)) * Circle(CAM["cable_diameter"] / 2 + 0.5)
    return sweep(profile, path)

