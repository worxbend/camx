"""Build the printable CAMX Mini soldering and assembly guide (PDF).

Run from the repository root after cad.render:  cad/.venv/bin/python -m cad.guide
Writes docs/camx-mini-build-guide.pdf. Facts mirror README.md and firmware/include/board.hpp.
"""
from pathlib import Path

from reportlab.graphics.shapes import Circle, Drawing, Line, PolyLine, Rect, String
from reportlab.lib import colors
from reportlab.lib.enums import TA_CENTER
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import ParagraphStyle, getSampleStyleSheet
from reportlab.lib.units import mm
from reportlab.platypus import (Image, PageBreak, Paragraph, SimpleDocTemplate, Spacer,
                                Table, TableStyle)

ROOT = Path(__file__).resolve().parent.parent
IMAGES = ROOT / "docs" / "images"
OUT = ROOT / "docs" / "camx-mini-build-guide.pdf"

INK, MUTED, LINE = colors.HexColor("#1d1d1f"), colors.HexColor("#6e6e73"), colors.HexColor("#d9d7d1")
ACCENT, PAPER = colors.HexColor("#8c6a3f"), colors.HexColor("#f5f5f3")
RED, BLACK = colors.HexColor("#d0342c"), colors.HexColor("#202124")
SIGNAL = [colors.HexColor(c) for c in ("#f29d38", "#e8c547", "#3f9e5a", "#3a78c2")]  # IN1..IN4
PAN_PINS, TILT_PINS = (21, 22, 23, 25), (16, 17, 18, 19)  # firmware/include/board.hpp
SILK = {16: "RX2", 17: "TX2", 18: "D18", 19: "D19", 21: "D21", 22: "D22", 23: "D23", 25: "D25"}  # DevKit V1 labels

base = getSampleStyleSheet()
H1 = ParagraphStyle("H1", parent=base["Heading1"], fontName="Helvetica-Bold", fontSize=20, leading=24,
                    textColor=INK, spaceAfter=8)
H2 = ParagraphStyle("H2", parent=base["Heading2"], fontName="Helvetica-Bold", fontSize=13, leading=16,
                    textColor=INK, spaceBefore=10, spaceAfter=4)
BODY = ParagraphStyle("Body", parent=base["BodyText"], fontName="Helvetica", fontSize=9.5, leading=13.5,
                      textColor=INK)
SMALL = ParagraphStyle("Small", parent=BODY, fontSize=8, leading=11, textColor=MUTED)
STEP = ParagraphStyle("Step", parent=BODY, leftIndent=14, bulletIndent=0, spaceAfter=3)
WARN = ParagraphStyle("Warn", parent=BODY, backColor=colors.HexColor("#fbeee6"), borderPadding=6,
                      borderColor=colors.HexColor("#e8b89a"), borderWidth=0.6, spaceBefore=6, spaceAfter=8)
COVER_T = ParagraphStyle("CoverT", parent=H1, fontSize=34, leading=40, alignment=TA_CENTER)
COVER_S = ParagraphStyle("CoverS", parent=BODY, fontSize=13, leading=18, alignment=TA_CENTER, textColor=MUTED)


def p(text, style=BODY):
    return Paragraph(text, style)


def steps(items):
    return [Paragraph(text, STEP, bulletText=f"{i}.") for i, text in enumerate(items, 1)]


def table(rows, widths, header=True):
    t = Table(rows, colWidths=widths, repeatRows=1 if header else 0)
    style = [("FONT", (0, 0), (-1, -1), "Helvetica", 8.5), ("TEXTCOLOR", (0, 0), (-1, -1), INK),
             ("VALIGN", (0, 0), (-1, -1), "TOP"), ("LINEBELOW", (0, 0), (-1, -1), 0.4, LINE),
             ("TOPPADDING", (0, 0), (-1, -1), 3), ("BOTTOMPADDING", (0, 0), (-1, -1), 3)]
    if header:
        style += [("FONT", (0, 0), (-1, 0), "Helvetica-Bold", 8.5), ("BACKGROUND", (0, 0), (-1, 0), PAPER)]
    t.setStyle(TableStyle(style))
    return t


def cells(rows):
    """Wrap every cell in a Paragraph so long text breaks inside its column."""
    style = ParagraphStyle("Cell", parent=BODY, fontSize=8.5, leading=11)
    return [[Paragraph(str(c), style) for c in row] for row in rows]


def picture(name, width):
    path = IMAGES / name
    from PIL import Image as PILImage
    w, h = PILImage.open(path).size
    return Image(str(path), width=width, height=width * h / w)


# ---------------------------------------------------------------- wiring diagram
def board(d, x, y, w, h, title, fill):
    d.add(Rect(x, y, w, h, rx=6, ry=6, fillColor=fill, strokeColor=INK, strokeWidth=0.8))
    d.add(String(x + w / 2, y + h - 13, title, fontName="Helvetica-Bold", fontSize=8.5, fillColor=colors.white,
                 textAnchor="middle"))


def pin(d, x, y, label, side):
    d.add(Circle(x, y, 2.4, fillColor=colors.HexColor("#d8c08a"), strokeColor=INK, strokeWidth=0.5))
    anchor, dx = ("start", 5) if side == "right" else ("end", -5)
    d.add(String(x + dx, y - 2.8, label, fontName="Helvetica", fontSize=7, fillColor=colors.white,
                 textAnchor=anchor))


def wire(d, points, colour, width=1.6):
    flat = [v for pt in points for v in pt]
    d.add(PolyLine(flat, strokeColor=colour, strokeWidth=width, strokeLineJoin=1, strokeLineCap=1))


def bridge(d, points, colour, width=1.6):
    """Wire drawn over a white halo, so where it crosses another wire it visibly passes over it."""
    wire(d, points, colors.white, width + 3)
    wire(d, points, colour, width)


def capacitor(d, x, top, bottom):
    """Polarised capacitor C1 between two horizontal rails, + at the top."""
    mid = (top + bottom) / 2
    d.add(Line(x, top, x, mid + 3, strokeColor=RED, strokeWidth=1.4))
    d.add(Line(x, mid - 3, x, bottom, strokeColor=BLACK, strokeWidth=1.4))
    d.add(Line(x - 6, mid + 3, x + 6, mid + 3, strokeColor=INK, strokeWidth=1.6))
    d.add(Rect(x - 6, mid - 4.5, 12, 1.5, fillColor=INK, strokeColor=INK, strokeWidth=0))
    d.add(String(x - 9, mid + 6, "+", fontName="Helvetica-Bold", fontSize=8, fillColor=RED, textAnchor="middle"))
    d.add(String(x - 10, mid - 2.5, "C1", fontName="Helvetica-Bold", fontSize=6.5, fillColor=INK, textAnchor="end"))


def wiring_diagram():
    d = Drawing(500, 480)
    green, navy, grey = colors.HexColor("#2f6b4f"), colors.HexColor("#1e2a44"), colors.HexColor("#4a4f5a")

    # ESP32 DevKit V1 (30-pin), only the pins used are drawn, with the board's own labels
    ex, ey, ew, eh = 160, 120, 92, 300
    board(d, ex, ey, ew, eh, "ESP32 DevKit V1", navy)
    esp = {}
    for i, g in enumerate(PAN_PINS + TILT_PINS):
        y = ey + eh - 40 - i * 26
        esp[g] = (ex + ew, y)
        pin(d, ex + ew, y, f"{SILK[g]} · GPIO{g}", "left")
    esp["5V"], esp["GND"] = (ex, ey + 72), (ex, ey + 30)
    pin(d, *esp["5V"], "VIN", "right")
    pin(d, *esp["GND"], "GND", "right")
    d.add(String(ex + ew / 2, ey + 10, "micro-USB: flashing only", fontName="Helvetica", fontSize=6.5,
                 fillColor=colors.white, textAnchor="middle"))

    # USB-C 5 V sink breakout
    ux, uy = 20, 40
    board(d, ux, uy, 80, 70, "USB-C 5 V in", grey)
    usb = {"VBUS": (ux + 80, uy + 40), "GND": (ux + 80, uy + 18)}
    pin(d, *usb["VBUS"], "VBUS", "left")
    pin(d, *usb["GND"], "GND", "left")

    # Two ULN2003 boards with motor sockets
    uln = {}
    for name, top, pins in (("pan", 300, PAN_PINS), ("tilt", 120, TILT_PINS)):
        bx, bw, bh = 330, 82, 150
        board(d, bx, top, bw, bh, f"ULN2003 {name.upper()}", green)
        ins = {}
        for i in range(4):
            y = top + bh - 34 - i * 18
            ins[i] = (bx, y)
            pin(d, bx, y, f"IN{i + 1}", "right")
        plus, minus = (bx, top + 36), (bx, top + 18)
        pin(d, *plus, "+5V", "right")
        pin(d, *minus, "GND", "right")
        d.add(Rect(bx + bw - 6, top + 60, 14, 46, fillColor=colors.white, strokeColor=INK, strokeWidth=0.6))
        d.add(String(bx + bw - 12, top + 112, "JST-XH", fontName="Helvetica", fontSize=6, fillColor=colors.white,
                     textAnchor="end"))
        # motor
        mx, my = 470, top + 83
        d.add(Circle(mx, my, 20, fillColor=colors.HexColor("#7f8aa0"), strokeColor=INK, strokeWidth=0.8))
        d.add(String(mx, my - 3, "28BYJ", fontName="Helvetica-Bold", fontSize=6.5, fillColor=colors.white,
                     textAnchor="middle"))
        d.add(String(mx, my - 30, f"{name} motor", fontName="Helvetica", fontSize=7, fillColor=INK,
                     textAnchor="middle"))
        for k in range(5):
            d.add(Line(bx + bw + 8, top + 66 + k * 8, mx - 20 + k * 1.2, my - 8 + k * 4,
                       strokeColor=MUTED, strokeWidth=0.6))
        uln[name] = {"in": ins, "+": plus, "-": minus}

    # Power first. 5 V comes over the top, ground along the bottom, each in its own lane, so no
    # two nets share a segment. Signals are drawn last and bridge over the power lanes.
    red_x, black_x, red_lane, black_lane, top_y, bottom_y = 116, 132, 326, 322, 466, 22
    wire(d, [usb["VBUS"], (red_x, usb["VBUS"][1]), (red_x, top_y), (red_lane, top_y),
             (red_lane, uln["tilt"]["+"][1]), uln["tilt"]["+"]], RED, 2.4)
    wire(d, [(red_x, esp["5V"][1]), esp["5V"]], RED, 2.4)
    wire(d, [(red_lane, uln["pan"]["+"][1]), uln["pan"]["+"]], RED, 2.4)
    wire(d, [usb["GND"], (black_x, usb["GND"][1]), (black_x, esp["GND"][1]), esp["GND"]], BLACK, 2.4)
    wire(d, [(black_x, usb["GND"][1]), (black_x, bottom_y), (black_lane, bottom_y),
             (black_lane, uln["tilt"]["-"][1]), uln["tilt"]["-"]], BLACK, 2.4)
    bridge(d, [(black_lane, uln["tilt"]["-"][1]), (black_lane, uln["pan"]["-"][1]), uln["pan"]["-"]], BLACK, 2.4)
    capacitor(d, 148, esp["5V"][1], esp["GND"][1])
    for x, y, colour in ((red_x, esp["5V"][1], RED), (red_lane, uln["pan"]["+"][1], RED),
                         (148, esp["5V"][1], RED), (148, esp["GND"][1], BLACK),
                         (black_x, usb["GND"][1], BLACK), (black_lane, uln["tilt"]["-"][1], BLACK)):
        d.add(Circle(x, y, 3.4, fillColor=colour, strokeColor=colors.white, strokeWidth=0.8))

    for axis, pins, lane0 in (("pan", PAN_PINS, 268), ("tilt", TILT_PINS, 296)):
        for i, g in enumerate(pins):
            sx, sy = esp[g]
            tx, ty = uln[axis]["in"][i]
            lane = lane0 + i * 6
            bridge(d, [(sx, sy), (lane, sy), (lane, ty), (tx, ty)], SIGNAL[i])

    d.add(String(116, 4, "Dots are joints: make one splice per rail. A gap where wires cross means they do not "
                 "touch.", fontName="Helvetica", fontSize=7, fillColor=MUTED, textAnchor="start"))
    return d


def legend():
    rows = [["Colour", "Meaning"], ["Red / black, 24 AWG", "5 V and ground, from the USB-C breakout"]]
    rows += [[f"{name}, 28 AWG", f"IN{i + 1} on both drivers (pan and tilt)"]
             for i, name in enumerate(("Orange", "Yellow", "Green", "Blue"))]
    rows += [["C1, 470-1000 µF, 10 V+", "electrolytic across VIN and GND at the ESP32; stripe (-) to GND"]]
    t = table(rows, [45 * mm, 120 * mm])
    t.setStyle(TableStyle([("TEXTCOLOR", (0, i + 2), (0, i + 2), SIGNAL[i]) for i in range(4)]
                          + [("TEXTCOLOR", (0, 1), (0, 1), RED)]))
    return t


# ---------------------------------------------------------------- content
def story():
    s = []
    s += [Spacer(1, 30 * mm), p("CAMX Mini", COVER_T), p("Soldering and assembly guide", COVER_S),
          Spacer(1, 8 * mm), picture("hero.png", 130 * mm), Spacer(1, 6 * mm),
          p("92 x 92 x 134.7 mm  ·  9 printed parts  ·  2x 28BYJ-48  ·  2x ULN2003  ·  ESP32", COVER_S),
          Spacer(1, 10 * mm),
          p("Prototype status: the CAD, firmware and app pass automated checks, but no unit has been printed, "
            "flashed or powered yet. Check every step against your actual boards.", SMALL), PageBreak()]

    s += [p("1. What you need", H1), p("Purchased parts", H2), table(cells([
        ["Qty", "Part", "Note"],
        ["2", "28BYJ-48 5 V stepper", "pan + tilt, stock JST-XH 5-pin lead"],
        ["2", "ULN2003 driver board, 35 x 32 mm", "keep the motor-power jumper fitted"],
        ["1", "ESP32 DevKit V1 (30-pin) or DevKitC, ESP32-WROOM-32", "WROVER boards reserve GPIO16/17: do not use"],
        ["1", "Electrolytic capacitor 470-1000 µF, 10 V or more, about Ø8 x 12 mm", "C1: rides out Wi-Fi current spikes"],
        ["1", "USB-C 5 V sink breakout, 12 x 18 mm", "with 5.1 kOhm CC resistors; supply of 1.5 A or more"],
        ["1", "Anker PowerConf C200 webcam", ""],
        ["1", "USB-C to USB-C cable, Ø4 jacket", "right-angle plug at the camera, straight host plug that passes Ø15"],
        ["3", "M2 x 3 self-tapping, pan head", "spindle flange"],
        ["2", "M3 x 4 self-tapping, pan head", "pan motor ears"],
        ["2", "M3 x 6 self-tapping, pan head", "tilt motor ears"],
        ["3", "M3 x 8 self-tapping, pan head", "bottom plate"],
        ["5", "Rubber foot Ø8 x 1.5 mm or thicker", "three cover the plate screws"],
    ]), [12 * mm, 70 * mm, 88 * mm])]
    s += [p("Printed parts (PLA, 0.4 mm nozzle, 0.2 mm layers)", H2), table(cells([
        ["Part", "Orientation", "Supports"],
        ["turret (with yoke and pod)", "as assembled, underside down", "tree supports inside the gear cavity only"],
        ["base_shell", "deck face down", "none"],
        ["bottom_plate", "outside face down", "none"],
        ["cradle", "floor down", "small, under the motor-side hub"],
        ["spindle, pan_pinion, pod_cap, pivot_pin, retaining_clip", "see README", "none, 100 % infill"],
    ]), [62 * mm, 55 * mm, 53 * mm])]
    s += [p("Tools and consumables", H2), table(cells([
        ["Item", "Why"],
        ["Temperature-controlled iron, 330-350 °C, fine chisel tip", "header pins and breakout pads"],
        ["0.5-0.8 mm rosin-core solder, flux pen", "clean joints on small pads"],
        ["Silicone wire: 24 AWG red + black, 28 AWG orange, yellow, green, blue", "power and signals"],
        ["Heat-shrink 1.5 mm and 3 mm, Kapton tape, 1 mm foam tape", "insulate joints, mount the upper driver"],
        ["Multimeter with continuity beep", "checks before first power"],
        ["Wire stripper, flush cutters, tweezers, small screwdrivers", ""],
        ["Optional: drop of CA glue", "pivot pin, if its press fit prints loose"],
    ]), [95 * mm, 75 * mm]), PageBreak()]

    s += [p("2. Wiring diagram", H1),
          p("Solder the wires straight to the header pins: Dupont housings do not fit the 6 mm gap between the "
            "stacked drivers. Only the motors plug in. The camera's USB cable goes to your computer and is not "
            "part of this circuit."),
          Spacer(1, 4 * mm), wiring_diagram(), Spacer(1, 4 * mm), legend(), PageBreak()]

    s += [p("3. Connection list and cut lengths", H1), table(cells([
        ["From", "To", "Wire"],
        ["ESP32 D21 / D22 / D23 / D25 (GPIO21-25)", "pan ULN2003 IN1 / IN2 / IN3 / IN4", "28 AWG, 70 mm each"],
        ["ESP32 RX2 / TX2 / D18 / D19 (GPIO16-19)", "tilt ULN2003 IN1 / IN2 / IN3 / IN4", "28 AWG, 110 mm each"],
        ["USB-C VBUS", "splice: ESP32 VIN, pan +5V, tilt +5V", "24 AWG red: 40 mm to splice, branches 60 / 50 / 100 mm"],
        ["USB-C GND", "splice: ESP32 GND, pan GND, tilt GND", "24 AWG black, same lengths"],
        ["C1 + (long lead)", "ESP32 VIN; C1 - (stripe) to ESP32 GND", "leads cut to 10 mm, sleeved"],
        ["pan 28BYJ-48", "pan ULN2003 motor socket", "stock lead, plug in"],
        ["tilt 28BYJ-48", "tilt ULN2003 motor socket", "stock lead, routed down the spindle bore"],
    ]), [50 * mm, 62 * mm, 58 * mm]),
          p("The pan driver, the ESP32 and the USB-C board sit on the bottom plate. The tilt driver is taped under "
            "the deck. Lengths include slack so the plate can be lifted about 60 mm with everything connected. "
            "Lengths are estimates from the CAD board positions: dry-fit before cutting.", SMALL),
          p("Pin labels on the ESP32 DevKit V1", H2), table(cells([
              ["Board label", "GPIO", "Side (USB down)", "Connects to"],
              ["D21", "21", "right", "pan IN1"], ["D22", "22", "right", "pan IN2"],
              ["D23", "23", "right", "pan IN3"], ["D25", "25", "left", "pan IN4"],
              ["RX2", "16", "right", "tilt IN1"], ["TX2", "17", "right", "tilt IN2"],
              ["D18", "18", "right", "tilt IN3"], ["D19", "19", "right", "tilt IN4"],
              ["VIN", "-", "left, bottom", "5 V rail and C1 +"], ["GND", "-", "both, bottom", "ground rail and C1 -"],
          ]), [30 * mm, 18 * mm, 32 * mm, 90 * mm]),
          p("Other boards: match by GPIO number, not by position. A DevKitC labels VIN as 5V. The pin map is in "
            "<font face='Courier'>firmware/include/board.hpp</font>; change it there if your board differs, and keep "
            "the IN1 to IN4 order. Never use 3V3 as a supply: it is the regulator output.", SMALL),
          p("Powering while you test", H2), table(cells([
              ["Setup", "Use"],
              ["ESP32 USB only, motors unplugged", "flash and check Wi-Fi and the app. Start here."],
              ["ESP32 USB only, drivers fed from VIN", "bench tests, one motor at a time. A computer port gives about "
               "0.5 A; two motors and Wi-Fi need up to 1 A. Resets when a motor starts mean the supply is too weak."],
              ["ESP32 USB and the USB-C breakout together", "only if VIN measures about 4.6-4.8 V with USB alone (a "
               "diode isolates USB). At 5.0 V the two supplies tie together and can feed back into the computer."],
              ["USB-C breakout only", "the finished build. The ESP32's USB port is for flashing."],
          ]), [55 * mm, 115 * mm]),
          p("If the board disconnects a second after you plug it in, plug it straight into the computer, not into a "
            "keyboard or a bus-powered hub: the Wi-Fi start-up spike can be more than the hub supplies.", WARN),
          PageBreak()]

    s += [p("4. Soldering, step by step", H1)]
    s += steps([
        "<b>Dry-fit first.</b> Place the boards in the base and on the plate, route each wire along the wall and "
        "confirm the cut lengths.",
        "<b>Tin the pads and pins</b>: USB-C VBUS and GND, ESP32 VIN, GND and the eight signal pins, both drivers' IN1 "
        "to IN4 and their +/- power pins. A little flux makes the next joints quick.",
        "<b>Signal wires.</b> Slide 1.5 mm heat-shrink on each 28 AWG wire, solder the ESP32 end, then the driver "
        "end: D21, D22, D23, D25 to pan IN1 to IN4, and RX2, TX2, D18, D19 to tilt IN1 to IN4. Use the same "
        "colour for the same IN number on both boards.",
        "<b>Power harness.</b> Solder the red and black 24 AWG leads to VBUS and GND on the USB-C breakout. Make one "
        "splice per rail: twist the lead and its three branches, solder, cover with 3 mm heat-shrink. Solder the "
        "branches to ESP32 VIN/GND, pan +5V/GND and tilt +5V/GND.",
        "<b>Capacitor C1.</b> Solder it on the back of the ESP32 header: long lead (+) to VIN, striped lead (-) to "
        "GND. Cut the leads to about 10 mm, sleeve them, and lay the can flat along the board. Reversed, an "
        "electrolytic can burst.",
        "<b>Insulate.</b> Shrink all sleeves. Put Kapton tape over the back of the upper (tilt) driver before it "
        "goes under the deck, so its pins cannot touch the lower board.",
        "<b>Leave the motor sockets empty</b> until the electrical checks pass.",
    ])
    s += [p("5. Checks before first power", H1)]
    s += steps([
        "Continuity: each GPIO beeps only to its own IN pin. No beep between neighbouring pins.",
        "Resistance between VBUS and GND on the breakout: well above a few hundred ohms. A beep means a short.",
        "Every GND point (breakout, ESP32, both drivers) beeps to the others: one common ground.",
        "Both drivers have their motor-power jumper fitted. C1's stripe is on the GND side.",
        "Power from a 5 V supply of 1.5 A or more, motors still unplugged. ESP32 and the driver LEDs may flicker "
        "at boot; nothing gets warm.",
        "Flash the firmware (section 7) and check the drivers' inputs stay low while the ESP32 resets. If they "
        "float, add 10 kOhm pull-downs on IN1 to IN4.",
        "Unplug power, then plug in both motors.",
    ])
    s += [p("Motor current never flows through the ESP32. STOP in the app is a software stop: unplug the USB-C "
            "supply to cut motor power.", WARN), PageBreak()]

    s += [p("6. Mechanical assembly", H1),
          Table([[picture("exploded.png", 80 * mm), picture("section.png", 80 * mm)]],
                colWidths=[85 * mm, 85 * mm]), Spacer(1, 3 * mm)]
    s += steps([
        "<b>Spindle.</b> Drop it into the deck seat from above. Fix it with 3x M2 x 3 from inside the base.",
        "<b>Pan motor.</b> Seat its boss in the deck counterbore from below. Fix it with 2x M3 x 4. Push the pinion "
        "onto the shaft above the deck.",
        "<b>Electronics.</b> Tape the tilt ULN2003 under the deck on the left (-x). Set the pan ULN2003, the ESP32 "
        "and the USB-C board into their ribs on the bottom plate. Leave the tilt motor socket free.",
        "<b>Turret subassembly.</b> Slide the cradle 2.4 mm toward the arm, drop it in, slide its hub onto the pod "
        "boss. Press the pivot pin in until flush. Insert the tilt motor from the open pod end, shaft into the "
        "cradle socket, and start its 2x M3 x 6 screws loosely. Feed the XH plug down the stem slot, along the "
        "channel and out of the centre opening.",
        "<b>Cables through the bore.</b> Camera cable first (host end down the bore, out of the base, into the rear "
        "notch), then the tilt XH plug on edge. Lower the turret onto the spindle so the ring meshes with the "
        "pinion. Push the clip straight down until it snaps into the groove. Plug the tilt lead into its driver.",
        "<b>Bottom plate.</b> Fit it with its boards using 3x M3 x 8. Stick on the 5 feet.",
        "<b>Camera.</b> Plug in the right-angle USB-C, press the camera into the cradle, lens forward, until the "
        "lips click.",
        "<b>Clamp the tilt motor.</b> With the camera in and the cradle resting on its journal, tighten the two "
        "M3 x 6 screws through the open pod end.",
        "<b>Pod cap.</b> Press it in until flush. A blade in the 0.3 mm reveal lifts it out.",
    ])
    s += [PageBreak()]

    s += [p("7. Firmware and first run", H1)]
    s += steps([
        "Copy <font face='Courier'>firmware/include/credentials.example.h</font> to "
        "<font face='Courier'>credentials.h</font>. Set your 2.4 GHz Wi-Fi and a random 16-96 character API token.",
        "With the motors unplugged, connect the ESP32's own USB port straight to the computer and flash: "
        "<font face='Courier'>pio run -d firmware -e esp32dev -t upload</font>. <font face='Courier'>pio device list"
        "</font> shows the port, for example <font face='Courier'>/dev/ttyUSB0</font> for the CP2102 on a DevKit V1.",
        "Install <font face='Courier'>camx-remote-&lt;version&gt;.apk</font> from the GitHub release on a phone on "
        "the same Wi-Fi. The camera appears within a second or two; otherwise add it by IP from the serial log.",
        "Enter the API token once. With the motors released, turn the head by hand to straight ahead and level, "
        "confirm the reference (0 / 0), then Arm.",
        "Start with small jogs on one axis at a time. Check the direction; if it is reversed, set the axis "
        "inversion while released and reference again.",
        "Defaults limit travel to pan ±20° and tilt ±15°. Widen to pan ±170° and tilt -30° to +50° only after "
        "checking clearance, cable behaviour and missed steps.",
    ])
    s += [Spacer(1, 4 * mm),
          Table([[picture("app-discover.png", 52 * mm), picture("app-remote.png", 52 * mm)]],
                colWidths=[60 * mm, 60 * mm]),
          p("Do not flash the CAMX Pro firmware on a Mini: it assumes a 2:1 tilt belt and would move the tilt twice "
            "as far as commanded.", WARN),
          p("Not yet verified on hardware: motor torque, gear backlash, step timing with Wi-Fi traffic, cable wear, "
            "PLA creep, and the real board and connector dimensions. See README.md, \"Verified vs not verified\".",
            SMALL)]
    return s


def footer(canvas, doc):
    canvas.saveState()
    canvas.setFont("Helvetica", 7.5)
    canvas.setFillColor(MUTED)
    canvas.drawString(18 * mm, 10 * mm, "CAMX Mini · soldering and assembly guide · github.com/worxbend/camx")
    canvas.drawRightString(A4[0] - 18 * mm, 10 * mm, str(doc.page))
    canvas.restoreState()


def main():
    doc = SimpleDocTemplate(str(OUT), pagesize=A4, leftMargin=18 * mm, rightMargin=18 * mm, topMargin=16 * mm,
                            bottomMargin=18 * mm, title="CAMX Mini soldering and assembly guide",
                            author="CAMX", invariant=1)
    doc.build(story(), onFirstPage=footer, onLaterPages=footer)
    print(f"wrote {OUT} ({OUT.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    main()
