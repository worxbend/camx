# Known issues and bench findings

First powered bench session, 2026-12-06. Setup:

- ESP32 DevKit V1 (30-pin, ESP32-D0WDQ6 rev 1.0, 4 MB flash, CP2102)
- firmware `camx-mini-1.1.0`, then 1.2.0 with the fixes below (`esp32dev` build, Arduino-ESP32 2.0.17), on Wi-Fi
- two 28BYJ-48 motors on ULN2003 boards
- driven from a Linux PC with `tools/camx.py` over HTTP and USB serial

Open issues come first, then fixed ones. Each entry says what happened, the evidence, the cause (or that the cause is unknown), and what to do.

## Open

### 1. Moves looked about 80 % of the commanded angle

**What happened.** The operator saw roughly 80 % of the commanded travel. The firmware reported every target reached, to within one half-step: +15.01, +20.00, +49.92 deg.

**Cause unknown.** The firmware emitted every step, so the loss is between the driver and the output, or it is a measurement error.
- The configured 4096 half-steps per turn differs from the real 28BYJ-48 gearbox (about 4076) by only 0.5 %.
- A pan motor shaft turns 4 times the pan angle, because of the 4:1 gear.
- Pan and tilt were swapped at the time (see "Fixed"). A pan command turned the tilt motor 4 times too far; a tilt command turned the pan motor a quarter as far. Repeat the test with 1.2.0.

**What to do.** Run the mark-return test:
1. Mark the start position.
2. Sweep pan -20/+20 deg and tilt -30/+50 deg three times each, then return to 0.
3. Check where it ends:
   - it returns to the mark but travel is short: a measurement or gear issue
   - it creeps further from the mark each cycle: missed steps (weak 5 V, or IN1-IN4 out of order)
   - it buzzes instead of turning: IN2 and IN3 are swapped

Calibrate with `set pan_steps=...` or `set tilt_steps=...` (2000-6000) only after that.

### 2. Board lost USB power during a tilt sweep

**What happened.** At 15:52:37, during the fourth -30 to +50 deg tilt sweep, the PC logged a clean USB disconnect of the CP2102. HTTP stopped answering at +49.92 deg. The host logged no over-current, so the board lost USB power rather than the port shutting down.

**Cause unconfirmed.** The likely cause is the moving tilt motor tugging the USB cable. The 5 s watchdog stops an armed session that loses its heartbeat.

**What to do.** Route the cable clear of the moving parts. The finished build takes power from the USB-C breakout, not the ESP32's own port.

### 3. Brownout on boot

**What happened.** Once, with motors connected and the board powered from a PC port, the boot log showed `Brownout detector was triggered` twice before a normal start. Wi-Fi was off (`public` build). It did not recur in later boots.

**What to do.**
- Power from a supply of 1.5 A or more.
- Fit the bulk capacitor C1 (470-1000 µF across VIN and GND; see the build guide).
- Avoid long or thin USB cables.

## Fixed

### Timing fault above the default speed on Wi-Fi (fixed in 1.2.0)

**What happened (1.1.0).** With pan at 12 deg/s, the firmware latched `fault:"timing_fault"` 0.8 s into a 20 deg move. Every speed above the 4 deg/s default faulted, even when polling only every 0.5 s.

**Cause.** An axis faults when the 250 µs motor timer runs late by more than one step period ([`axis.hpp`](../firmware/include/camx/axis.hpp), `tick`). The callback ran in the `esp_timer` task, which Arduino-ESP32 2.0.17 pins to core 0, the Wi-Fi core. Wi-Fi preempted it: one callback took 4.1 ms.

**Fix.** A hardware timer interrupt now wakes a top-priority stepping task pinned to core 1 ([`main.cpp`](../firmware/src/main.cpp), `stepLoop`). The fault check stays: it is what stops the motors when timing breaks.

**Verified over Wi-Fi,** polling state every 0.05 s, 27 moves in total:

| | 1.1.0 (core 0) | 1.2.0 (core 1) |
|---|---|---|
| Worst gap between motor ticks | 5143 µs | 1251 µs |
| Longest single tick | 4135 µs | 347 µs |
| Fastest pan without a fault | 4 deg/s | 17.5 deg/s (the 800 steps/s ceiling) |
| Tilt | 4 deg/s | 60 deg/s, also with pan at 17.5 deg/s at the same time |
| Timing faults | 1 in the first fast move | 0 |

### Pan and tilt were swapped in the first build

**What happened.** A pan-only move (910 half-steps on the pan outputs, 0 on tilt) turned the **tilt** motor.

**Fix.** In 1.2.0 the pin map in [`board.hpp`](../firmware/include/board.hpp) matches that harness:
- pan: GPIO21, 22, 23, 25
- tilt: GPIO16, 17, 18, 19

The READMEs and the build guide follow it. The repeated pan-only move turned the pan motor.

### The OTA upload printed the API token

**What happened.** PlatformIO runs `espota` with `--debug`, which logs its options, the OTA password included.

**Fix.** [`ota_auth.py`](../firmware/scripts/ota_auth.py) drops `--debug`. A dry run shows no options line and no token.

**Rotate a token that was printed:** edit `credentials.h`, then upload over the air.

## Operating rules learned

- **Never reference after a fault without re-aligning.** After a timing fault, a STOP or a lost session, the position estimate is untrustworthy. The firmware clears `referenced` after a timing fault. Turn the head back to the physical zero by hand (motors released), then `ref 0 0`.

  During the session above, referencing at "0" after each fault left pan about 40.5 deg off the mark. It was moved back by referencing at +40.55 deg and moving to 0.
- **Plug the ESP32 straight into the PC for flashing and serial.** Through a keyboard's bus-powered hub, the board dropped off USB about one second after enumerating, twice. The Wi-Fi start-up current is more than the hub supplies. A direct port was stable.
- **Allow the discovery beacon through the host firewall.** `ufw` on the Linux host dropped the UDP 47800 broadcasts, so `tools/camx.py discover` found nothing. Ping and HTTP by IP worked. To allow it:

  ```
  sudo ufw allow from 192.168.1.0/24 to any port 47800 proto udp
  ```
- **Allow the OTA connection back.** During an OTA upload, the camera connects back to TCP 3233 on the host, set by `ota_auth.py`. With `ufw` blocking it, the upload authenticated, then stopped with `No response from device`. To allow it:

  ```
  sudo ufw allow from 192.168.1.0/24 to any port 3233 proto tcp
  ```

## Verified on hardware in this session

- **Flashing:** over USB at 115200 baud, both the `public` and `esp32dev` builds.
- **Serial control, no network:**
  - reference, arm, absolute and relative moves, jog with brake on release
  - STOP latches and blocks moves
  - unknown commands are rejected
  - quit releases the motors
- **Wi-Fi:**
  - joins the network and prints its IP
  - accepts the bearer token
  - runs the same command set over HTTP
- **Stored settings:**
  - `settings` changes speed, acceleration and jerk, with the move-time effect measured. At defaults, pan 20 deg takes 5.9 s and tilt 40 deg 10.9 s. With acceleration 2 they take 6.6 s and 9.2 s.
  - widened tilt limits (-30..+50 deg, `commissioned:true`) persist across reboots
- **Out-of-range settings are rejected** (`invalid`) and leave the configuration unchanged:
  - `pan_speed=50` (above the step-rate ceiling)
  - `tilt_accel=25`
  - `tilt_max=60` (beyond the CAD limit)
  - `pan_steps=1500`
- **Repeatability (reported positions):** 3 pan sweeps of ±20 deg and 3 tilt sweeps of ±15 deg, each returning to 0.00.

- **Core-1 stepping (1.2.0):** see "Fixed" above.
- **Over-the-air (OTA) update:** authentication works. The image transfer has not completed yet, because the host firewall blocked the camera's connection back (see the rules above).

Not verified: the runtime `motion` scale and the per-move speed. Their test runs started while the latched fault from issue 1 was still active, so they were refused with `stopped`.
