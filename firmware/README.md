# CAMX Mini ESP32 firmware

Firmware for **ESP32-WROOM-32 / ESP32 DevKit**, two **5 V 28BYJ-48** motors and
two **ULN2003** boards. Ported from the [CAMX Pro firmware](https://github.com/worxbend/camx-pro/tree/main/firmware)
with the Mini's mechanics compiled in. The webcam stays a separate USB video device.
Control it from the [CAMX Android app](../android/), which finds the camera through a UDP
broadcast, or from any HTTP client using the [API](docs/api.md).

The pan motor drives a **14T pinion into a 56T internal ring (4:1)**. Tilt is **direct
drive (1:1)**: the motor shaft is the tilt axis. Nominal 4096 half-steps per geared motor
output revolution is provisional, giving 16384 pan and 4096 tilt half-steps per axis
revolution. Do not multiply the motor's internal gearbox ratio again.

**Why not flash the CAMX Pro firmware as-is:** the GPIO map and the 4:1 pan match, but the
Pro compiles in a 2:1 tilt belt and a −30…+90° tilt envelope. On a Mini every tilt command
would move twice as far as asked and could drive the camera into the turret and pull its
cable. `firmware/include/camx/mechanics.hpp` is generated from `cad/parameters.json` by
`tools/contracts/firmware.py` and checked before every build, and the firmware rejects
settings with a different reduction or travel.

## Build and check

From the repository root, use Python 3.10+ and PlatformIO 6.2.0:

```sh
python -m pip install platformio==6.2.0 intelhex
python3 tools/contracts/firmware.py --check
python3 firmware/tools/test_native.py
pio run -d firmware -e public
python3 firmware/tools/check_variants.py
```

Native checks require Clang with AddressSanitizer/UndefinedBehaviorSanitizer;
`CXX=g++ python3 firmware/tools/test_native.py` selects GCC. PlatformIO pins
Espressif32 6.12.0, Arduino-ESP32 2.0.17 and its package revision; the packaged
SDK identifies itself as ESP-IDF 4.4.7. There are no third-party runtime libraries.
The variant check uses temporary fake credentials and enables GPIO32 STOP in
an isolated copy; it never reads private credentials, uploads or keeps its binary.
CI runs all of these.

## Wiring

| ULN2003 input | Pan GPIO | Tilt GPIO |
|---|---:|---:|
| IN1 | 21 | 16 |
| IN2 | 22 | 17 |
| IN3 | 23 | 18 |
| IN4 | 25 | 19 |

Connect to the physical **IN1–IN4 labels in this order**. This is four-phase
half-step control, not servo PWM, STEP/DIR or current-controlled microstepping.
The eight output masks are `1, 3, 2, 6, 4, 12, 8, 9`. Use the axis inversion
settings if positive movement is reversed; check the motor/module wiring if
the shaft vibrates without turning.

These pins are intended for WROOM: Espressif reserves GPIO16/17 for other uses
on WROVER variants. See the
[DevKitC pin guide](https://documentation.espressif.com/esp-dev-kits/en/latest/esp32/esp32-devkitc/user_guide.html).
Clone-board labels and electrical behavior still need verification.

Feed regulated 5 V directly to each driver and join grounds. Never feed
motor current through the ESP32. Keep the camera USB path separate. Select one
ESP32 power path while programming; see the [wiring table](../README.md#wiring).
Verify that driver inputs remain inactive while the ESP32 resets; fit pull-downs
if the actual modules leave those inputs floating.

An optional normally closed stop contact can use **GPIO32 to GND**. Set
`board::stopPin = 32` in `include/board.hpp` only after wiring it. Open/high
latches STOP; closing it does not resume motion. Disabled by default: no switch
is confirmed. This GPIO input and the app's STOP button are
software stops; neither disconnects motor power independently of firmware.

## Configure and flash

1. Copy `firmware/include/credentials.example.h` to ignored
   `firmware/include/credentials.h`.
2. Set the 2.4 GHz SSID/password and a random 16–96 character printable ASCII
   API token. For example, generate a token with
   `python -c 'import secrets; print(secrets.token_hex(24))'`.
3. Identify the programming port with `pio device list`. Build locally:
   `pio run -d firmware -e esp32dev`.
4. With the mechanism supported and motor power disconnected for the initial
   flash, upload using your actual port:
   `pio run -d firmware -e esp32dev -t upload --upload-port /dev/ttyUSB0`.
5. Open `pio device monitor -b 115200 -p /dev/ttyUSB0`. The firmware reports
   its IP when Wi-Fi connects and starts broadcasting its UDP discovery beacon.
   Open the CAMX app on a phone on the same Wi-Fi, pick the camera and enter the API token.

## Update over Wi-Fi (OTA)

Once a configured build runs, later updates need no USB: an assembled unit never has to be opened.

```sh
pio run -d firmware -e ota -t upload --upload-port 192.168.1.147   # the camera's IP
```

The OTA password is `API_TOKEN` from `credentials.h`; `scripts/ota_auth.py` passes it, so keep the
token the camera runs with. The firmware releases the motors before it writes, and keeps running the
old image if an upload fails. To move the camera to a new Wi-Fi network or token, edit
`credentials.h` and upload over the air **while it is still on the old network**. A build that cannot
join any network can only be recovered over USB.

The `public` build always ignores credentials and has network control disabled.
It still accepts physical serial commands. No default access point or password
is created. Configured binaries contain your credentials and must stay private.
HTTP is for a trusted local network; the bearer token is not encrypted on the
wire. Use a secured host bridge/VPN for remote access, not a public port forward.

First bench session (2026-12-06): flashing, serial and Wi-Fi control, settings and motor moves work. Since 1.2.0 pan reaches 17.5 deg/s and tilt 60 deg/s on Wi-Fi without timing faults. Every fault found and fixed is in [docs/known-issues.md](../docs/known-issues.md). Not yet done: a completed OTA transfer, electrical verification and a test in the assembled unit.

## First motion and calibration

1. Confirm the unpowered motors, pan gear, tilt journal and cable paths move
   freely. Support the camera when coils are released.
2. With motors released, physically align pan center and level tilt to witness
   marks. Confirm the reference in the app, then arm the motors. Energizing the
   initial phase can cause a small settling movement: keep clear and verify it.
3. Start with one-degree moves on one axis at a time. Verify direction, then
   configure inversion while released if necessary and repeat the reference.
4. Defaults limit pan to **±20°** and tilt to **±15°**, at **4°/s**, **8°/s²** and
   **80°/s³** jerk. Inspect clearance and cable behavior throughout this reduced
   travel first.
5. Measure repeatable travel with an external angle reference. Adjust each
   `*_steps` independently: `new_steps = old_steps × commanded_angle / measured_angle`.
   Approach measurements from the same direction to separate backlash from
   scale error. Repeat referencing after configuration changes.
6. Qualify load, missed steps, holding temperature, PLA creep and USB routing.
   Only then set `commissioned: true` and explicitly widen limits, up to the CAD
   envelope **pan −170…170°, tilt −30…+50°** (the camera cable sets +50°). Setting the flag alone does not
   widen travel. Leave margin before physical stops and cable tension.

Tune the feel without touching calibration: `motion` (the app's speed slider)
lowers speed, acceleration and jerk for new moves at runtime, with no re-reference.
If a motor skips or the printed gears chatter, lower the acceleration percentage
first, then the jerk; lowering `*_jerk` in the settings makes that permanent. A jerk
near the acceleration number (for example 10°/s³ with 8°/s²) gives very soft starts
and stops at the cost of longer moves; the default ten-times ratio ramps in 0.1 s.

Motor speed limits apply at the **axis**, after both reductions. The hard
scheduler ceiling is 800 half-steps/s; that is a software ceiling, not a claim
that the loaded motors can achieve it. PLA thermal limits are not measured by
this firmware. Coils remain energized while armed, including after STOP or
connection loss. Release only with the camera supported; release invalidates
position. There is no automatic hold-current reduction on ULN2003.

## Behavior and architecture

- `include/camx/`: portable C++17 motion, protocol, bounded HTTP parser, settings
  codec and status serialization; `src/main.cpp`: ESP32 GPIO/network/NVS adapter.
- `include/camx/discovery.hpp`: the UDP discovery beacon (`255.255.255.255:47800`, once a
  second, no secrets). There is no built-in web page. `tests/`: host tests.
  `.clang-format`: C++ style.
- Moves are jerk-limited S-curves (`include/camx/profile.hpp`): speed, acceleration
  and jerk never exceed the configured values, and every stop (jog release, lease
  expiry, retarget) is planned from the exact present speed and acceleration. Pan
  and tilt of one position move arrive together, the quicker axis being stretched
  in time. `motion` scales speed/acceleration/jerk down at runtime, a move can carry
  its own `speed`, and `"retarget":true` brakes and then goes to the newest target
  instead of answering `busy`. Without `retarget`, a new position move, or a jog in
  a new direction, still returns `busy` during motion; release a jog and wait before
  reversing. A stop uses the move's ceilings from before the synchronization
  stretch, so the slowed-down axis stops as promptly as the leading one (the two then
  stop independently). The planner handles rest-to-rest
  moves and stops only; it does not blend a new target into a running move without
  braking.
- A 250 µs `ESP_TIMER_TASK` callback advances the motor state under a short
  mutex. Parsing, networking, NVS and serialization happen outside that callback.
  It emits at most one half-step per axis per callback, keeps step intervals
  at least 1250 µs and stretches the profile for timer quantization instead of
  replaying delayed steps. A >10 ms moving callback gap or more than one overdue
  step latches a timing fault and invalidates position.
- [Espressif documents task/flash-related timer delays](https://docs.espressif.com/projects/esp-idf/en/v4.4.8/esp32/api-reference/system/esp_timer.html).
  Scheduling is not a hard real-time guarantee. Measure waveforms with Wi-Fi
  traffic and check `max_tick_gap_us`/`timing_faults` during bench qualification.
  The ESP32 has no double-precision hardware: S-curve planning and the per-step
  time search are software floating point. They fit comfortably in the host model
  (about 2.7 search rounds per step on average) but **have not been timed on a
  board**. Read `max_tick_cost_us` while moving both axes at full speed with Wi-Fi
  traffic; it must stay well below 250 µs.
- Jog commands need renewal within **500 ms**; expiry decelerates to rest.
  Active controllers send heartbeats at least every second. **5 s** without an
  accepted command latches STOP. Wi-Fi link loss also stops; reconnection never
  resumes. The app sends STOP when it goes to the background, backed by the watchdog.
- STOP holds the last phase. If motion was interrupted, its position is no
  longer trusted. Recovery is **support → release → align → reference → arm**.
  Boot and brownout never restore reference or arm from flash.
- Eight presets (angles and an optional 16-character name), axis calibration
  including jerk, and the last resting pose persist in a versioned, CRC32 checked
  NVS blob (392 bytes; blobs written by firmware 1.0.0 are still read and keep
  their presets). Flash is never written while armed: saving the present pose or
  clearing a preset while armed only marks the settings dirty, and the write
  happens when the motors are released. A changed mechanical fingerprint or corrupt
  blob falls back to reduced defaults. Storage failures are reported; RAM settings
  may remain active until reboot.
- The last resting pose is a hint for the next manual reference, offered by the
  app, never applied automatically. Only the
  release of an armed session replaces it (a STOP at rest keeps it valid; interrupted
  motion or a timing fault records none). An accepted `arm` erases it from flash
  first, with the coils still off, so a reset during a session cannot leave a stale
  hint; the write adds a flash write's latency to `arm`, and a failed write is
  reported through `storage_ok` without blocking the arm.

There are no installed home sensors or encoders. `reference` is an operator
acknowledgment; `center` moves to zero. Automatic sensor search is deliberately
unimplemented. Adding it requires selected sensors, wiring, approach/back-off,
debounce, travel/time limits, stuck-sensor detection and hardware tests.

See the [CAMX Mini API](docs/api.md).
Host-side automation must implement this versioned command protocol. Optional
OBS integration belongs on the host; the ESP32 handles motion only.
