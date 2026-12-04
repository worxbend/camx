"""Derived positions shared by parts, components, assembly and tests.

Frames: z = 0 is the underside of the base, the pan axis is the z axis, the
camera looks toward -y at tilt 0. 'u' is the camera-local x offset from the
camera centre; +u points to the tilt-motor pod.
"""
from math import cos, radians, sin

from . import P

FIT, MOTOR, CAM, BASE, PAN, TILT = P["fit"], P["motor"], P["camera"], P["base"], P["pan"], P["tilt"]

R_OUT = BASE["diameter"] / 2
R_IN = R_OUT - BASE["wall"]
Z_FLOOR = BASE["floor"]
Z_DECK = BASE["floor"] + BASE["interior"] + BASE["deck"]  # deck top face
Z_UNDER = Z_DECK - BASE["deck"]  # deck underside = pan motor ear face
Z_TURRET = Z_DECK + BASE["shadow_gap"]
Z_TOP = Z_TURRET + P["turret"]["height"]
Z_CEIL = Z_TURRET + P["turret"]["ring_zone"]  # underside of turret ceiling over the gears
Z_HUB_TOP = Z_CEIL + P["turret"]["ceiling"]
Z_TILT = Z_DECK + TILT["axis_above_deck"]

# Pan gear train
CD = PAN["module"] * (PAN["ring_teeth"] - PAN["pinion_teeth"]) / 2
RATIO = PAN["ring_teeth"] / PAN["pinion_teeth"]
_a = radians(PAN["motor_angle"])
PINION_XY = (CD * cos(_a), CD * sin(_a))
PINION_Z = Z_DECK + 0.5
# 28BYJ body axis sits motor_rotation deg (from radial) away from the shaft.
MOTOR_DIR = PAN["motor_angle"] + PAN["motor_rotation"]

# Tilt stack along u, from the camera side face outwards.
U_CAM = CAM["width"] / 2
U_CRADLE_IN = U_CAM + FIT["camera_side"] / 2
U_CRADLE_OUT = U_CRADLE_IN + TILT["cradle_wall"]
U_TIP = U_CRADLE_IN + TILT["shaft_tip_gap"]  # tilt shaft tip
U_EAR = U_TIP + MOTOR["shaft_length"]  # tilt motor ear face (bulkhead outboard face)
U_BOSS_TIP = U_TIP + TILT["socket"]
U_HUB_END = U_BOSS_TIP + TILT["journal"]
U_POCKET = U_HUB_END + FIT["gap"]  # pocket floor / bulkhead inboard face
U_POD_IN = U_BOSS_TIP  # pod face flush with the boss tip, so the cradle hub clears it after a short slide
U_MOTOR_BACK = U_EAR + MOTOR["depth"]
U_CAP_IN = U_MOTOR_BACK + TILT["cap_gap"]
U_POD_END = U_CAP_IN + TILT["cap"]
U_ARM_IN = U_CRADLE_OUT + TILT["arm_gap"]  # free side gap = cradle slide needed to clear the boss
U_ARM_OUT = U_ARM_IN + TILT["arm"]
X_CAM = -(U_POD_END - U_ARM_OUT) / 2  # centres the yoke on the pan axis

R_POD_BORE = MOTOR["ear_pitch"] / 2 + MOTOR["ear_diameter"] / 2 + 0.3
R_POD = R_POD_BORE + TILT["pod_wall"]
Z_POD = Z_TILT - MOTOR["shaft_offset"]  # pod centre = tilt motor body axis


def polar(r, deg):
    return r * cos(radians(deg)), r * sin(radians(deg))
