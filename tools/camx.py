#!/usr/bin/env python3
"""Minimal CAMX Mini test console: find the camera on the LAN and drive it, no app needed.

  python3 tools/camx.py discover                 # list cameras broadcasting on UDP 47800
  python3 tools/camx.py                          # connect to the first camera found
  python3 tools/camx.py --host 192.168.1.40      # connect by IP
  python3 tools/camx.py --serial /dev/ttyUSB0    # USB serial, no Wi-Fi or token (needs pyserial)

The token comes from --token, $CAMX_TOKEN, or firmware/include/credentials.h. Protocol rules
(firmware/docs/api.md): read state first, send epoch and an increasing seq, heartbeat every
second while armed, never retry a command after a timeout. Ctrl-C sends STOP.
"""
import argparse
import http.client
import json
import os
import re
import shlex
import socket
import sys
import threading
import time
from pathlib import Path

BEACON_PORT = 47800
CREDENTIALS = Path(__file__).resolve().parent.parent / "firmware" / "include" / "credentials.h"
HELP = """commands:
  state                      show state
  config                     show every tunable value the camera holds
  ref [PAN TILT]             confirm the head is physically at PAN/TILT degrees (default 0 0); motors released
  arm | disarm               energise / release the motors
  move PAN TILT [SPEED]      absolute move in degrees, SPEED 0.05-1
  rel PAN TILT               relative move in degrees
  center                     move to 0/0
  jog PAN TILT SECONDS       jog at normalised speeds (-1..1) for SECONDS, then brake
  save N | go N              save the present pose to preset N (0-7) / move to preset N
  set KEY=VALUE ...          stored settings (motors released, then ref again). Keys, per axis pan_/tilt_:
                               steps (2000-6000 half-steps per motor turn), min, max (deg), speed (deg/s),
                               accel (0.1-20 deg/s2), jerk (1-500 deg/s3), inverted (true/false); and commissioned
                               e.g. set pan_speed=12 tilt_speed=20 tilt_min=-30 tilt_max=50 commissioned=true
  motion KEY=VALUE ...       runtime scales 0.05-1 of speed, accel, jerk; any time, reset at boot
                               e.g. motion speed=0.5
  stop                       latched software stop (keeps torque; disarm, ref, arm to recover)
  quit                       disarm and exit"""


def discover(seconds):
    """Yield (ip, beacon) for each distinct camera heard within `seconds`."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("", BEACON_PORT))
    sock.settimeout(0.25)
    seen, end = set(), time.monotonic() + seconds
    try:
        while time.monotonic() < end:
            try:
                data, (ip, _) = sock.recvfrom(512)
            except socket.timeout:
                continue
            try:
                beacon = json.loads(data)
            except ValueError:
                continue
            if beacon.get("camx") == 1 and ip not in seen:
                seen.add(ip)
                yield ip, beacon
    finally:
        sock.close()


def read_token():
    if os.environ.get("CAMX_TOKEN"):
        return os.environ["CAMX_TOKEN"]
    if CREDENTIALS.exists():
        match = re.search(r'API_TOKEN\[\]\s*=\s*"([^"]*)"', CREDENTIALS.read_text())
        if match and match.group(1):
            return match.group(1)
    return None


class HttpLink:
    def __init__(self, host, port, token):
        self.host, self.port, self.token = host, port, token

    def _request(self, method, path, body=None):
        conn = http.client.HTTPConnection(self.host, self.port, timeout=3)
        headers = {"Authorization": f"Bearer {self.token}"}
        if body is not None:
            headers["Content-Type"] = "application/json"
        try:
            conn.request(method, path, body=body, headers=headers)
            response = conn.getresponse()
            text = response.read().decode()
        finally:
            conn.close()
        if response.status == 401:
            raise SystemExit("401: wrong API token")
        return json.loads(text)

    def state(self):
        return self._request("GET", "/api/state")

    def send(self, command):
        return self._request("POST", "/api/command", json.dumps(command, separators=(",", ":")))


class SerialLink:
    def __init__(self, port):
        try:
            import serial
        except ImportError:
            raise SystemExit("serial needs pyserial: pip install pyserial (PlatformIO's venv has it)")
        self.port = serial.Serial()
        self.port.port, self.port.baudrate, self.port.timeout = port, 115200, 0.2
        self.port.dtr = self.port.rts = False  # do not reset the board or enter the bootloader
        self.port.open()
        self._skip_boot()

    def _skip_boot(self):
        """Opening the port can reset the board on Linux. Print its boot lines until 1 s of quiet."""
        quiet_since, end = time.monotonic(), time.monotonic() + 8
        while time.monotonic() < end and time.monotonic() - quiet_since < 1:
            line = self.port.readline().strip()
            if line:
                print(f"  device: {line.decode(errors='replace')}")
                quiet_since = time.monotonic()

    def send(self, command):
        self.port.write(json.dumps(command, separators=(",", ":")).encode() + b"\n")
        end = time.monotonic() + 3
        while time.monotonic() < end:
            line = self.port.readline().strip()
            if line.startswith(b"{"):
                return json.loads(line)
            if line:
                print(f"  device: {line.decode(errors='replace')}")
        raise TimeoutError("no reply over serial")

    def state(self):
        return self.send({"op": "state"})


class Session:
    """Owns epoch/seq and the heartbeat. One lock serialises every exchange."""

    def __init__(self, link):
        self.link, self.lock, self.last = link, threading.Lock(), None
        self.refresh()
        threading.Thread(target=self._heartbeat, daemon=True).start()

    def refresh(self):
        with self.lock:
            self.last = self.link.state()
        return self.last

    def command(self, op, **fields):
        with self.lock:
            command = {"op": op}
            if op != "stop":
                command.update(epoch=self.last["epoch"], seq=self.last["seq"] + 1)
            command.update(fields)
            self.last = self.link.send(command)
        return self.last

    def _heartbeat(self):
        while True:
            time.sleep(1)
            if self.last and self.last.get("armed") and not self.last.get("stopped"):
                try:
                    self.command("heartbeat")
                except Exception as error:  # never retry; the watchdog stops the motors
                    print(f"\nheartbeat failed: {error}")

    def jog(self, pan, tilt, seconds):
        end = time.monotonic() + seconds
        reply = self.command("jog", pan=pan, tilt=tilt)
        if reply["result"] != "ok":
            return reply  # e.g. busy: a move is still running, so no jog was started
        while reply["result"] == "ok" and time.monotonic() < end:
            time.sleep(0.25)  # renew well inside the 500 ms lease
            reply = self.command("jog", pan=pan, tilt=tilt)
        return self.command("jog", pan=0, tilt=0)


def summary(state):
    pan, tilt = state["axes"]
    flags = [name for name in ("armed", "referenced", "stopped", "moving", "jogging") if state.get(name)]
    fault = f"  fault={state['fault']}" if state.get("fault") not in (None, "none", "ok", "") else ""
    return (f"{state['result']:<14} pan {pan['degrees']:+7.2f}°  tilt {tilt['degrees']:+7.2f}°  "
            f"[{' '.join(flags) or 'released'}]{fault}")


def setting(word):
    key, _, value = word.partition("=")
    if not key or not value:
        raise ValueError(f"expected KEY=VALUE, got {word!r}")
    flags = {"true": True, "false": False}
    return key, flags[value.lower()] if value.lower() in flags else float(value)


def config(state):
    lines = [f"commissioned {state['commissioned']}  runtime scales: " +
             "  ".join(f"{key} {value:g}" for key, value in state["motion"].items())]
    for name, axis in zip(("pan", "tilt"), state["axes"]):
        lines.append(f"{name:<4} steps {axis['motor_steps']:g}  x{axis['reduction']:g}  "
                     f"range {axis['minimum']:g}..{axis['maximum']:g} deg  speed {axis['speed']:g} deg/s  "
                     f"accel {axis['acceleration']:g}  jerk {axis['jerk']:g}  inverted {axis['inverted']}")
    return "\n".join(lines)


def run(session, words):
    if words[0] == "set":
        return session.command("settings", **dict(setting(word) for word in words[1:]))
    if words[0] == "motion":
        return session.command("motion", **dict(setting(word) for word in words[1:]))
    op, args = words[0], [float(word) for word in words[1:]]
    if op == "state":
        return session.refresh()
    if op == "ref":
        pan, tilt = args or (0.0, 0.0)
        return session.command("reference", pan=pan, tilt=tilt)
    if op in ("arm", "disarm", "center", "stop"):
        return session.command(op)
    if op == "move":
        extra = {"speed": args[2]} if len(args) > 2 else {}
        return session.command("move", pan=args[0], tilt=args[1], **extra)
    if op == "rel":
        return session.command("relative", pan=args[0], tilt=args[1])
    if op == "jog":
        return session.jog(args[0], args[1], args[2])
    if op == "save":
        return session.command("preset_save", slot=int(args[0]))
    if op == "go":
        return session.command("preset_move", slot=int(args[0]))
    raise ValueError(f"unknown command {op!r}")


def console(session):
    print(summary(session.last))
    print("type 'help' for commands; Ctrl-C sends STOP")
    while True:
        try:
            line = input("camx> ").strip()
        except EOFError:
            line = "quit"
        except KeyboardInterrupt:
            print("\n" + summary(session.command("stop")))
            continue
        if not line:
            continue
        if line in ("help", "?"):
            print(HELP)
            continue
        if line == "config":
            try:
                print(config(session.refresh()))
            except (OSError, TimeoutError) as error:
                print(f"link error: {error}")
            continue
        if line in ("quit", "exit"):
            if session.last.get("armed"):
                try:
                    print(summary(session.command("disarm")))
                except (OSError, TimeoutError) as error:
                    print(f"disarm failed ({error}); the 5 s watchdog stops the motors")
            return
        try:
            print(summary(run(session, shlex.split(line))))
        except KeyboardInterrupt:
            print("\n" + summary(session.command("stop")))
        except (ValueError, IndexError) as error:
            print(f"error: {error or 'missing argument'}; type 'help'")
        except (OSError, TimeoutError) as error:
            print(f"link error: {error}. Not retried: check 'state' before the next command.")


def main():
    sys.stdout.reconfigure(line_buffering=True)  # show each reply at once, also when piped to a log
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("action", nargs="?", choices=["discover"], help="only list cameras and exit")
    parser.add_argument("--host", help="camera IP (default: first camera that broadcasts)")
    parser.add_argument("--port", type=int, default=80)
    parser.add_argument("--serial", metavar="DEVICE", help="use USB serial instead of Wi-Fi, e.g. /dev/ttyUSB0")
    parser.add_argument("--token", help="API token (default: $CAMX_TOKEN or credentials.h)")
    parser.add_argument("--wait", type=float, default=3, help="seconds to listen for beacons")
    options = parser.parse_args()

    if options.action == "discover":
        found = False
        for ip, beacon in discover(options.wait):
            found = True
            print(f"{ip:<16} {beacon.get('name')}  id {beacon.get('id')}  {beacon.get('fw')}  http {beacon.get('http')}")
        if not found:
            print(f"no camera heard on UDP {BEACON_PORT} in {options.wait:g} s")
        return

    if options.serial:
        link = SerialLink(options.serial)
    else:
        host, port = options.host, options.port
        if not host:
            camera = next(discover(options.wait), None)
            if camera is None:
                raise SystemExit("no camera found; is it on the same network? Try --host IP")
            host, port = camera[0], camera[1].get("http", 80)
            print(f"found {camera[1].get('name')} at {host}")
        token = options.token or read_token()
        if not token:
            raise SystemExit("no API token: pass --token or set API_TOKEN in credentials.h")
        link = HttpLink(host, port, token)
    console(Session(link))


if __name__ == "__main__":
    sys.exit(main())
