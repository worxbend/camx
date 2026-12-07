<div align="center">

# CAMX Mini

**A pan/tilt head for your webcam that fits in the palm of your hand.**

Two 28BYJ-48 steppers, two ULN2003 drivers and an ESP32, all inside a Ø92 mm base.
Every part prints on a Bambu Lab A1 mini. Drive it from your phone: the Android app finds it on your Wi-Fi, or open the [web remote](https://worxbend.github.io/camx/remote/) in Chrome.

[![CI](https://github.com/worxbend/camx/actions/workflows/ci.yml/badge.svg)](https://github.com/worxbend/camx/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/worxbend/camx?include_prereleases&label=release)](https://github.com/worxbend/camx/releases)
![CAD](https://img.shields.io/badge/CAD-build123d%200.13-4b5563)
![Printer](https://img.shields.io/badge/prints%20on-A1%20mini-4b5563)
![Firmware](https://img.shields.io/badge/firmware-ESP32%20%C2%B7%20PlatformIO-4b5563)
![App](https://img.shields.io/badge/app-Kotlin%20Multiplatform%20%C2%B7%20Compose-4b5563)

<img src="docs/images/hero.png" alt="CAMX Mini hero render" width="640">

**[Open the live 3D viewer](https://worxbend.github.io/camx/)**: orbit it, drive pan and tilt, X-ray the base.

**92 × 92 × 134.7 mm** · **9 printed parts** · **4:1 pan, ±170°** · **direct tilt** · **no visible screws**

</div>

> [!NOTE]
> **Status: prototype.** The CAD passes 50 automated checks, the firmware 8 sanitizer test suites, the app 58 tests and an emulator run against the real controller logic. The firmware runs on a bench ESP32 with both motors; see [known issues](docs/known-issues.md). Printing and assembly are not verified yet.
> Read [Verified vs not verified](#verified-vs-not-verified) before you print.

## Why it looks like this

Inspired by Apple, Honor and Xiaomi hardware: one round off-white form, nothing bolted on.

- **One line.** A crisp 0.6 mm shadow gap is the only seam between the fixed base and the rotating turret.
- **Floating base.** A 1.2 mm chamfer at the bottom edge lifts the base visually off its graphite bottom plate.
- **One accent.** The round tilt-motor pod carries a champagne "camera island" cap with concentric rings.
- **Nothing exposed.** All screws sit under the base or under the pod cap. The USB-C power port sits flush in the rear wall.

| Front | Side | Rear, from below |
|:---:|:---:|:---:|
| ![front](docs/images/front.png) | ![side](docs/images/side.png) | ![rear](docs/images/rear.png) |

| Exploded | Section (y = 0) |
|:---:|:---:|
| ![exploded](docs/images/exploded.png) | ![section](docs/images/section.png) |

## Mini vs Pro

CAMX Mini packs the same electronics as [CAMX Pro](https://github.com/worxbend/camx-pro) into a much smaller body.

| | CAMX Pro | CAMX Mini |
|---|---|---|
| Base footprint | 160 × 160 mm | Ø92 mm (about 4× less desk area) |
| Printed parts | 47 | 9 |
| Pan drive | 4:1 planetary | 4:1 internal ring gear |
| Tilt drive | 2:1 hidden belt | direct drive |
| Electronics | 2× 28BYJ-48, 2× ULN2003, ESP32 | same |
| Firmware | ESP32, 2:1 tilt compiled in | same code base and pins, Mini mechanics compiled in (1:1 tilt) |
| Remote | firmware web panel, web remote, terminal remote | Android app with automatic Wi-Fi discovery, web remote |

## Quick start

1. **Download** the latest [release](https://github.com/worxbend/camx/releases): STL and STEP files, renders and checksums. Or use `exports/` in this repo.
2. **Print** the 9 parts in PLA with the orientations in the [bill of materials](#bill-of-materials).
3. **Buy** the parts in the [purchased list](#purchased), including a right-angle USB-C cable for the camera.
4. **Assemble** in the [assembly order](#assembly-order) and wire per the [wiring table](#wiring).
5. **Flash** the [firmware](firmware/README.md) with your Wi-Fi and API token, then **install** `camx-remote-*.apk` from the release on a phone on the same Wi-Fi.

> [!WARNING]
> Do not flash the CAMX Pro firmware onto a Mini. It compiles in a 2:1 tilt belt, so every tilt command would move the Mini twice as far as asked and could drive the camera into the turret. The firmware here is generated from this repo's CAD.

## Remote app

| Discover | Remote |
|:---:|:---:|
| <img src="docs/images/app-discover.png" alt="CAMX Remote discovery screen" width="270"> | <img src="docs/images/app-remote.png" alt="CAMX Remote control screen" width="270"> |

A Kotlin Multiplatform app with a Jetpack Compose UI in [`android/`](android/).

- **Finds the camera by itself.** The camera broadcasts a small JSON beacon to UDP port 47800 every second; cameras on the same Wi-Fi show up in the list. Networks that block broadcasts can add the camera by IP.
- **Drive it.** A circular jog pad, live pan and tilt dials, a speed slider, centre, and eight named presets (tap to recall, hold to save).
- **Safe by default.** STOP is always on screen. The app never arms on its own, never resends a command after a timeout, and sends STOP when it goes to the background.
- **Your token stays on the phone.** Enter the firmware's API token once per camera. The beacon carries no secrets.

The screenshots come from the Android emulator driving the firmware's own controller code through a host simulator.

### Web remote

[worxbend.github.io/camx/remote](https://worxbend.github.io/camx/remote/) drives the camera from a browser, with the same jog pad, speed, reference and STOP. The page is static and talks to the camera directly over your LAN; the IP and token stay in the browser.

- Needs **Chrome or Edge**: allow "local network access" when asked. Firefox and Safari block a secure page from calling a local `http://` device.
- Needs firmware **1.3.0** or newer, which answers the browser's CORS preflight.
- Escape is STOP, arrow keys jog. Hiding the tab sends STOP, like the app going to the background.


## Key specs

All numbers are measured from the placed CAD solids (`exports/validation.json`).

| Item | Value |
|---|---|
| Footprint at rest | 92.0 x 92.0 mm (printed parts + camera body + plug + cable stay inside the Ø92 circle) |
| Height at rest (tilt 0) | 134.7 mm (target 135 mm or less) |
| Base / turret | Ø92 x 41.2 mm base, 0.6 mm gap, 16.6 mm turret |
| Tilt axis height | 107.2 mm above the desk |
| Pan drive | 14T pinion into a 56T internal ring, module 1, centre distance 21.000 mm, ratio 4:1 |
| Pan resolution | 16384 half-steps per turret turn (0.022 deg per half-step) |
| Tilt drive | direct, 4096 half-steps per turn (0.088 deg per half-step) |
| Pan range | ±170 deg. The cables twist in the bore. There is no slip ring. |
| Tilt range, usable | -30 to +50 deg (set by the camera cable, see below) |
| Tilt range, mechanical | -30 to +90 deg, swept clear |
| Cable bore | Ø15. A Ø14 probe through deck, spindle, clip and turret is clear at every sweep pose. |
| Printed parts | 9 parts, 204 cm³ solid CAD volume in total |

## How it works

1. **Base (fixed).** A Ø92 puck with a 4 mm deck. The pan motor hangs from the deck underside on 2 screws, 21 mm off-centre, turned 65 deg. Both ear holes sit outside the spindle seat (r 16.9 and r 40.2). The two ULN2003 boards stack on the left with 6 mm between them for the mated motor plug and the header wires. The ESP32 stands on edge along the front. The USB-C board sits at the rear wall. The camera cable leaves through a notch at the bottom rear. Five rubber-foot recesses, at most 80 deg apart, keep it from rocking.
2. **Spindle.** A separate printed hollow post (Ø20 OD, Ø15 bore). Its conical flange sits in a matching 45 deg seat in the deck, so the base prints deck-down without supports. Three M2 screws fix it from inside the base. The flange top is the thrust face.
3. **Turret.** It rides on the spindle on an 8.6 mm sleeve journal with 0.3 mm diametral clearance. A printed C-clip in a spindle groove stops it lifting off: the clip pushes straight down over a 1 mm lead-in chamfer and snaps under a 1.6 mm land. The 56T internal ring is moulded into the turret underside.
4. **Pan mesh.** The pan motor boss locates in a counterbore 0.2 mm over size (±0.1 mm). Backlash is 0.35 mm. The ring addendum is cut to 0.7 m, so the ring tip circle (r 27.3) clears the pinion root flank. The 2D mesh stays clear over a full tooth cycle at centre distance 21.0 ± 0.2 mm (smallest gap 0.05 mm at +0.2).
5. **Yoke.** It is part of the turret. On +x is the round pod (Ø45.8) on a 45 deg flared stem. The tilt motor lies inside it with its shaft on the tilt axis. On -x is a slim 3.6 mm arm whose outer face continues the turret wall.
6. **Tilt.** The cradle hub rides on a printed Ø12 boss at the pod bulkhead (2.4 mm journal, 0.3 mm diametral clearance). A double-D socket on the motor shaft drives it (flats 0.15 mm diametral clearance, round part 0.4 mm). The pivot side is a plain hole in the flush cradle wall, carried by a printed Ø6 pin pressed into the arm. The camera centre lies on the tilt axis.
   - **Load path, honestly.** Journal and shaft both locate the cradle, so the design is overconstrained. It relies on float-and-clamp: the tilt motor sits loose (±0.3 mm) in its counterbore, and its screws are tightened only after the camera is in and the cradle rests on its journal. The shaft is then coaxial with the loaded cradle, and the journal carries the weight. If the motor is clamped off-centre, the shaft shares the load. Neither case is tested.
7. **Tilt lead.** The 28BYJ-48 lead ends in a JST XHP-5 housing (about 14.9 x 5.8 x 9.8 mm). It passes face-first down an 11.5 x 15.5 mm slot in the pod stem, turns at the slot foot, runs along a 15.5 x 7 mm channel in the turret, and drops on edge into the bore (9.8 x 5.8 section, 11.4 mm diagonal, in a Ø15 bore). No de-pinning is needed.
8. **Camera cable.** A right-angle USB-C plug on the camera, cable exiting downward. From the plug the cable bends (R20 or more) under the camera, through the centre opening and down the bore. One path per 10 deg of tilt is computed and checked as a solid in the interference sweep. The cable slides in the bore: its free length above the deck changes from 108 mm at -30 deg to 42 mm at +50 deg.

### Why the usable tilt stops at +50 deg

The brief asks for -30 to +90. The mechanism clears the whole range, but the camera cable does not. With an R20 bend limit, the cable has to get from the plug (behind and below the camera) to a Ø15 bore 11 mm off the camera centre line. Above about +50 deg the plug swings under the camera and points forward, and no R20 path fits between the camera and the turret top. A straight plug is worse: at tilt 0 its loop sticks out 27 mm behind the base. The other ways out (a taller head, a much larger opening in the turret top, or a cable outside the bore) break the height target, the look, or the brief. So the firmware limit is +50 deg.

## Bill of materials

### Printed (PLA, 0.4 mm nozzle, 0.2 mm layers)

| Part | Print orientation | Infill | Supports |
|---|---|---|---|
| `turret` (turret + yoke + pod) | as assembled, flat underside down | 15 % gyroid, 3 walls | tree supports from the plate inside the gear cavity only. Pod cavities use 45 deg roofs and short bridges. |
| `base_shell` | deck face down, open bottom up | 15 % gyroid, 3 walls | none (45 deg spindle seat, 45 deg reveal) |
| `bottom_plate` | outside face down | 20 % | none (foot recesses bridge Ø9) |
| `cradle` | floor down | 20 %, 3 walls | small tree supports under the motor-side hub (hidden inside the yoke) |
| `spindle` | flange down | 100 % | none. The groove roof is a 1 mm overhang. |
| `pan_pinion` | closed top down | 100 % | none |
| `pod_cap` | accent face down | 100 % | none |
| `pivot_pin` | head down | 100 % | none |
| `retaining_clip` | flat | 100 % | none |

Print files are in `exports/stl/` and `exports/step/`, each already in its print orientation. `exports/camx-mini-assembly.step` holds the assembled model with the purchased-part envelopes and screws.

### Purchased

| Qty | Item | Note |
|---|---|---|
| 2 | 28BYJ-48 5 V stepper | pan + tilt, stock JST XHP-5 lead |
| 2 | ULN2003 driver board (35 x 32 mm) | pan board on the plate, tilt board taped under the deck |
| 1 | ESP32 DevKit V1 (30-pin) or DevKitC, ESP32-WROOM-32 module | on edge, USB end toward +x. WROVER boards reserve GPIO16/17. |
| 1 | electrolytic capacitor 470-1000 µF, 10 V or more | across VIN and GND at the ESP32, rides out Wi-Fi current spikes |
| 1 | USB-C 5 V sink breakout, 12 x 18 mm | must have 5.1 kOhm CC resistors. Use a supply of 1.5 A or more. |
| 1 | Anker PowerConf C200 | |
| 1 | USB-C to USB-C cable, Ø4 jacket | camera end: right-angle plug, cable exits down, head about 12.5 x 8 x 18 mm. Host end: straight plug, overmold 12.5 x 6.5 mm or smaller (it must pass the Ø15 bore). Add a USB-A adapter at the host if needed. |
| 3 | M2 x 3 self-tapping, pan head | spindle flange, from inside the base (about 1.7 mm of thread, 1.3 mm spare pilot) |
| 2 | M3 x 4 self-tapping, pan head | pan motor ears into through-pilots in the deck |
| 2 | M3 x 6 self-tapping, pan head | tilt motor ears into the pod bulkhead (0.6 mm spare pilot) |
| 3 | M3 x 8 self-tapping, pan head | bottom plate into the wall lugs, heads under the feet |
| 5 | rubber foot Ø8 x 1.5 mm or thicker | Ø9 x 1 mm recesses, three cover the screws |
| – | double-sided foam tape (1 mm), hook-up wire | upper driver, 5 V/GND and 8 signal wires |
| – | optional: a drop of CA glue | pivot pin, if the press fit prints loose |

## Assembly order

Printable version with the wiring diagram, cut lengths, soldering steps and pre-power checks: [CAMX Mini build guide (PDF)](docs/camx-mini-build-guide.pdf). Rebuild it with `cad/.venv/bin/python -m cad.guide` after `cad.render`.

1. **Spindle.** Drop it into the deck seat from above. Fix it with 3x M2 x 3 from inside the base.
2. **Pan motor.** Seat its boss in the deck counterbore from below. Fix it with 2x M3 x 4. Push the pinion onto the shaft above the deck.
3. **Electronics.** Flash the ESP32 over USB once, with your Wi-Fi and token. Later updates go over Wi-Fi (`pio run -d firmware -e ota -t upload --upload-port <IP>`).
   - Tape the tilt ULN2003 under the deck, on the left (-x).
   - Set the pan ULN2003, the ESP32 and the USB-C board into their ribs on the bottom plate.
   - Wire everything per the table below. Leave the tilt motor socket free.
4. **Turret subassembly** (on the bench).
   - Cradle: hold it with its pin hole toward the arm, slide it 2.4 mm toward the arm, drop it in, slide its hub onto the pod boss. The arm does not flex (2.8 mm free gap).
   - Press the pivot pin in from outside until its head is flush.
   - Tilt motor: insert it from the open pod end, shaft into the cradle socket (turn the cradle to line up the flats), boss into the counterbore. Start the 2x M3 x 6 screws but leave them loose.
   - Feed the XH plug down the stem slot, along the channel, and out of the centre opening.
5. **Cables through the bore.**
   - Camera cable first: host end down through the turret opening and hub, down the spindle bore and out of the open base bottom. Lay the cable into the rear notch from below.
   - Then the tilt XH plug, on edge, down the bore beside it.
   - Lower the turret onto the spindle so the ring meshes with the pinion.
   - Push the clip straight down over the spindle through the centre opening until it snaps into the groove. The cables pass through its 14 mm gap.
   - Plug the tilt lead into its driver.
6. **Bottom plate.** Fit it, with its boards, using 3x M3 x 8. Stick on the 5 feet.
7. **Camera.** Plug the right-angle USB-C into the camera. Press the camera down into the cradle, lens forward, until the top lips click over it. It lifts out the same way, no tools.
8. **Clamp the tilt motor.** With the camera in and the cradle resting on its journal, tighten the 2x M3 x 6 through the open pod end.
9. **Pod cap.** Press it in until flush. Four crush ribs hold it. A blade in the 0.3 mm reveal lifts it out.

The ESP32's USB end faces the inside wall about 1.5 mm away, so no plug fits in place. Program it before step 3 or over the air. Reflashing over USB means lifting the ESP32 out of its ribs.

## Wiring

The pin map is the one in [`firmware/include/board.hpp`](firmware/include/board.hpp) (four-phase half-step). Pan and tilt are swapped relative to CAMX Pro.

| From | To |
|---|---|
| ESP32 GPIO21 / 22 / 23 / 25 | pan ULN2003 IN1 / IN2 / IN3 / IN4 |
| ESP32 GPIO16 / 17 / 18 / 19 | tilt ULN2003 IN1 / IN2 / IN3 / IN4 |
| USB-C breakout VBUS (5 V) | pan ULN2003 +5 V, tilt ULN2003 +5 V, ESP32 VIN (labelled 5V on a DevKitC) |
| USB-C breakout GND | both ULN2003 GND, ESP32 GND (common ground) |
| capacitor + / - (stripe) | ESP32 VIN / GND |
| pan 28BYJ-48 JST-XH | pan ULN2003 motor socket |
| tilt 28BYJ-48 JST-XH (through the bore) | tilt ULN2003 motor socket |
| camera USB-C | host computer (separate path, not through the ESP32) |

Motor current never flows through the ESP32. Do not feed 5 V from the breakout while the ESP32 is also powered over its own USB, unless your board isolates the two. Check that the driver inputs stay low while the ESP32 resets. Add pull-downs if they float. Limit tilt to -30..+50 deg in firmware.

## Build the CAD

```sh
uv venv --python 3.14 cad/.venv
uv pip install --python cad/.venv/bin/python -r requirements.txt

cad/.venv/bin/python -m cad.export   # exports/step, exports/stl, assembly STEP, validation.json
cad/.venv/bin/python -m cad.render   # docs/images/*.png
cad/.venv/bin/python -m pytest -q    # geometry tests
cad/.venv/bin/python -m cad.web      # site/model.glb for the 3D viewer (serve site/ to preview)

# only after a geometry change that moves the camera, plug, turret top or bore:
cad/.venv/bin/python -m cad.camx_mini.cable   # recomputes cad/cable_paths.json (about 30 min)
```

Exports are reproducible: the same source gives byte-identical STEP and STL files. Commit `exports/` with every geometry change, or CI fails.

## Build the firmware and the app

```sh
# firmware (details: firmware/README.md)
python -m pip install -r firmware/requirements.txt
python3 tools/contracts/firmware.py --check   # CAD ratios and travel match the firmware
python3 firmware/tools/test_native.py         # host tests with sanitizers
pio run -d firmware -e esp32dev               # needs firmware/include/credentials.h

# Android app (JDK 17+, Android SDK)
cd android && ./gradlew :shared:allTests :androidApp:assembleDebug
```

After a change to the pan gear or travel in `cad/parameters.json`, run `python3 tools/contracts/firmware.py` and commit the regenerated `firmware/include/camx/mechanics.hpp`.

## CI and releases

| Workflow | Runs on | Does |
|---|---|---|
| [`ci.yml`](.github/workflows/ci.yml) | push to `main`, pull requests, manual | four jobs: lints workflows and the CLI installer; CAD (export, stale-export check, geometry tests, renders); firmware (CAD contract, sanitizer tests, ESP32 builds); Android (shared tests, APK, lint). Uploads the CAD and the APK as artifacts |
| [`release.yml`](.github/workflows/release.yml) | tag `v*` | reruns CI, builds the Linux amd64 and arm64 CLI on those CPUs, then publishes STL, STEP, renders and source zips, the GLB model, the Android APK, `camx-<tag>-linux-amd64.tar.gz`, `camx-<tag>-linux-arm64.tar.gz`, `install.sh`, and `SHA256SUMS` |
| [`pages.yml`](.github/workflows/pages.yml) | after CI passes on `main` | deploys the [3D viewer](https://worxbend.github.io/camx/) (`site/`) with the GLB model CI just built |
| [`dependabot.yml`](.github/dependabot.yml) | weekly | grouped updates for the CAD and firmware Python toolchains, the Android Gradle dependencies and the SHA-pinned actions |

To cut a release, tag the next free version (v0.1.0 to v0.5.1 belong to the original CAMX; CAMX Mini starts at v0.6.0):

```sh
git tag -a v0.6.1 -m "CAMX Mini v0.6.1"
git push origin v0.6.1
```

Layout:

- `firmware/`: ESP32 firmware (PlatformIO). `include/camx/` is portable C++ with host tests; `src/main.cpp` is the ESP32 adapter.
- `tools/contracts/firmware.py`: generates the firmware's mechanics header from the CAD.
- `android/`: the remote app. `shared/` holds discovery, the HTTP client and the session rules; `androidApp/` holds the Compose UI.
- `site/`: the 3D viewer page.
- `cad/parameters.json`: every dimension and fit.
- `cad/cable_paths.json`: computed camera cable paths, one per usable tilt.
- `cad/camx_mini/`
  - `layout.py`: derived positions.
  - `gears.py`: involute generator.
  - `components.py`: purchased-part envelopes, screws and cable keep-outs.
  - `cable.py`: camera cable path search and keep-out sweep.
  - `base.py`, `turret.py`, `tilt.py`: printed parts.
  - `assembly.py`: pan/tilt pose functions and print orientations.
  - `checks.py`: measurements shared by the export and the tests.

## Verified vs not verified

**Verified in CAD.** The tests measure placed solids, not re-read parameters.

- Every printed part is one valid closed solid with positive volume. Its STL is watertight, under 3 MB, and fits the A1 mini bed (164 x 164 x 180 usable) in its print orientation.
- Pairwise intersection stays under 1 mm³ between all printed parts, all purchased-part envelopes, all screws and the cable keep-outs. The sweep runs tilt -30 to +90 in 10 deg steps at pan -170, 0 and +170. Envelopes cover both motors with ears, shaft and wire cover, both drivers with mated-plug and header-wire zones, the ESP32, the USB-C board and its plug overmold, the camera with its right-angle plug, the tilt XH plug passage, and the camera cable from plug to base notch (usable tilts only).
- The two press fits (pivot pin, pod cap ribs) do interfere, by a bounded amount.
- Every screw sits in a pilot at least as long as its thread (a screw core intersects its host only if the pilot is short).
- The gear mesh is clear over a full tooth cycle at centre distance 21.0 ± 0.2 mm. The centre distance measures 21.000 mm. The pinion is coaxial with the motor shaft.
- The Ø14 probe through deck, spindle, clip and turret is unobstructed at every sweep pose.
- Every camera cable path keeps a bend radius of 20 mm or more and ends on the bore axis.
- Insertion paths: the cradle drops in with a 2.4 mm slide (2.8 mm free), so the arm does not flex. The clip pushes down through the opening without touching the turret, and a clip lifted by the land height runs into the spindle.
- Footprint and height targets are met. Fastener pilots and clearances match nominal (M2 1.6 / 2.4, M3 2.5 / 3.4).
- The camera centre of mass sits on the tilt axis. The pod wall has no breakthrough.

**Not verified.** These are CAD checks, not physical tests.

- Motor torque margin for pan friction, tilt holding, and pulling the camera cable through the bore.
- Gear backlash and wear of the module-1 PLA gears in real FDM accuracy.
- Tilt play: the 0.15 mm double-D fit gives roughly ±2 deg at the socket, on top of the 28BYJ-48 gearbox play.
- The float-and-clamp load path of the tilt journal.
- Snap and press strength: the C-clip, the pod cap crush ribs, the cradle lips, the pivot pin press.
- PLA creep under the camera load.
- Cable wear from ±170 deg twist and from the camera cable sliding up to 66 mm through the bore and notch. If it binds, it forms a bigger loop behind the camera.
- Print quality of the bridges: turret channel, pod roof, cap seat, the 1 mm spindle groove roof.
- Real board, connector, plug and camera dimensions:
  - the camera is a 52 x 55 x 55 mm box with R7 front-view corners
  - the right-angle plug head is assumed 12.5 x 8 x 18 mm with a rear-centre receptacle
  - board mounting holes are not modelled; boards sit in ribs or on foam tape

**Firmware and app, verified.** Firmware: 8 host test suites under AddressSanitizer and UBSan, including the discovery beacon wire format, plus ESP32 builds with and without Wi-Fi. App: 58 tests, including raw HTTP requests checked against the firmware's header rules. On the Android emulator the app received the exact beacon bytes over its UDP socket, connected, referenced, armed and jogged the firmware's controller code through a host simulator, braked on release, and latched STOP when sent to the background.

**Bench findings.** The first powered session found and fixed a timing fault above the default speeds on Wi-Fi (firmware 1.2.0) and swapped pan and tilt pins. An observed travel shortfall and power dropouts are still open. See [docs/known-issues.md](docs/known-issues.md).

**Firmware and app, not verified.** Nothing has run on a real ESP32 or phone: step timing with Wi-Fi traffic, broadcast reception on real routers (client isolation drops it; use add by IP), motor directions and limits, and the app's look on physical screens and with TalkBack. Release APKs are debug-signed, so a newer release may need an uninstall before it installs.

**Not modelled.** Wires (only passages and keep-outs exist), the cable shape at tilts between the 10 deg steps, connectors beyond their keep-outs, rubber feet, foam tape and board component detail.

## Design notes and deviations from the brief

- **Tilt range.** Usable -30..+50 deg instead of -30..+90 (see "Why the usable tilt stops at +50 deg").
- **Height.** 134.7 mm. The tilt axis sits 66 mm above the deck so the R20 camera cable fits under the camera at tilt 0.
- **Turret retention.** A printed C-clip, pushed axially, in a spindle groove. A screwed collar would need M2 pilots in a 2.5 mm wall. The groove roof stays flat: a 45 deg roof would wedge the clip open under a lift-off load.
- **Pan gear.** 14T/56T, not 12T/48T, so the pinion tips clear the turret hub. Still 4:1.
- **Separate spindle.** The base prints without supports, and the spindle flange is the thrust face.
- **Tilt motor location.** Loose counterbore on purpose (float-and-clamp, see "Load path"). A tight counterbore would fix the shaft a few tenths off the printed journal axis, and the rigid D-socket would then bind.
- **USB-C power port.** The receptacle face sits at the inner wall. A 12.5 x 7 mm slot with a chamfer lets the plug overmold seat fully. The wall stays 1.5 mm thick around it.
- **Footprint limit.** The width is set by the 52 mm camera, the 10 mm motor shaft plus 19 mm motor body, and a 3.6 mm arm.
- **Base height.** The two stacked drivers with a 6 mm plug gap and the on-edge ESP32 set the 35.2 mm interior.
