package com.worxbend.camx.cli

import java.nio.file.Files
import java.nio.file.Path

import com.worxbend.camx.protocol.{Command, FaultCode, JogComponent, JogVector, Port, Scale, Slot, StateJson, WhenBusy}

import kyo.{Chunk, Duration}

import munit.FunSuite

final class CommandLineTest extends FunSuite:
  private val unspecified = Invocation.Target(None, Port.Http)
  private val local       = Invocation.Target(Some("127.0.0.1"), Port.Http)
  private val secret      = "super-secret-token-value"

  test("a missing command is usage and exits 2"):
    val parsed = parse()
    assert(message(parsed).startsWith("camx: missing command"))
    assert(message(parsed).contains(Usage.Synopsis))
    assertEquals(CommandLine.terminalStatus(parsed), Some(ExitCode.Usage))

  test("help, --help, and -h exit 0"):
    assertEquals(parse("help"), Invocation.Help)
    assertEquals(parse("--help"), Invocation.Help)
    assertEquals(parse("-h"), Invocation.Help)
    assertEquals(parse("state", "--help"), Invocation.Help)
    assertEquals(CommandLine.terminalStatus(Invocation.Help), Some(ExitCode.Accepted))
    assert(Usage.Synopsis.contains("camx discover [--wait SECONDS]"))
    assert(Usage.Synopsis.contains("camx help"))

  test("help does not echo a token written beside it"):
    val parsed = parse("--token", secret, "help")
    assertEquals(parsed, Invocation.Help)
    assert(!parsed.toString.contains(secret))

  test("quit, preset_set, --token, and --serial are usage and do not echo the secret"):
    assert(message(parse("quit")).contains("unknown command quit"))
    assert(message(parse("preset_set", "0")).contains("unknown command preset_set"))
    val token  = message(parse("state", "--token", secret))
    assert(token.contains("--token is not a camx option"))
    assert(!token.contains(secret))
    val serial = message(parse("--serial", "/dev/ttyUSB0", "state"))
    assert(serial.contains("--serial is not a camx option"))
    assert(!serial.contains("/dev/ttyUSB0"))
    assertEquals(CommandLine.terminalStatus(parse("quit")), Some(ExitCode.Usage))

  test("discover listens for 3 seconds unless --wait is set"):
    assertEquals(parse("discover"), Invocation.Discover(Duration.fromNanos(3_000_000_000L)))
    assertEquals(parse("discover", "--wait", "3"), Invocation.Discover(Duration.fromNanos(3_000_000_000L)))
    assertEquals(parse("discover", "--wait", "1.5"), Invocation.Discover(Duration.fromNanos(1_500_000_000L)))
    assertEquals(parse("discover", "--wait", "0"), Invocation.Discover(Duration.fromNanos(0L)))
    assertEquals(CommandLine.terminalStatus(parse("discover")), None)

  test("discover rejects a negative wait and an extra argument"):
    val negative = parse("discover", "--wait", "-1")
    assert(message(negative).contains("wait is out of range"))
    assertEquals(CommandLine.terminalStatus(negative), Some(ExitCode.Usage))
    assert(message(parse("discover", "--wait", "nope")).contains("wait is not a number"))
    assert(message(parse("discover", "extra")).contains("discover does not take an argument"))
    assert(message(parse("discover", "--host", "127.0.0.1")).contains("unexpected option --host"))

  test("a hostname exits 5 and an IPv4 host is kept"):
    val parsed = parse("state", "--host", "camx.local")
    assert(Usage.isBadAddress(message(parsed)))
    assert(message(parsed).contains("--host camx.local"))
    assertEquals(CommandLine.terminalStatus(parsed), Some(ExitCode.Config))
    assert(Usage.isBadAddress(message(parse("state", "--host", "10.0.0.256"))))
    assertEquals(parse("state", "--host", " 127.0.0.1 "), Invocation.State(local))
    assertEquals(
      parse("state", "--host", "010.000.000.001"),
      Invocation.State(Invocation.Target(Some("010.000.000.001"), Port.Http)),
    )

  test("the port defaults to 80, an explicit port is kept, and an illegal port exits 5"):
    assertEquals(parse("state"), Invocation.State(unspecified))
    assertEquals(parse("state", "--port", "9"), Invocation.State(Invocation.Target(None, portOf(9))))
    assertEquals(
      parse("--host=127.0.0.1", "--port=9", "state"),
      Invocation.State(Invocation.Target(Some("127.0.0.1"), portOf(9))),
    )
    val zero = parse("state", "--port", "0")
    assert(Usage.isBadAddress(message(zero)))
    assertEquals(CommandLine.terminalStatus(zero), Some(ExitCode.Config))
    assert(Usage.isBadAddress(message(parse("state", "--port", "65536"))))
    assert(message(parse("state", "--port", "abc")).contains("port is not an integer"))
    assertEquals(CommandLine.terminalStatus(parse("state", "--port", "abc")), Some(ExitCode.Usage))

  test("a port written on the host is kept and a conflicting --port is usage"):
    assertEquals(
      parse("tui", "--host", "127.0.0.1:8080"),
      Invocation.Tui(Invocation.Target(Some("127.0.0.1"), portOf(8080))),
    )
    assertEquals(
      parse("tui", "--host", "127.0.0.1:80", "--port", "80"),
      Invocation.Tui(local),
    )
    val conflict = parse("tui", "--host", "127.0.0.1:8080", "--port", "80")
    assert(message(conflict).contains("port does not match --host"))
    assertEquals(CommandLine.terminalStatus(conflict), Some(ExitCode.Usage))
    assert(Usage.isBadAddress(message(parse("tui", "--host", "127.0.0.1:0"))))

  test("state, config, arm, disarm, stop, and tui carry only a target"):
    assertEquals(parse("state"), Invocation.State(unspecified))
    assertEquals(parse("config", "--host", "127.0.0.1"), Invocation.Config(local))
    assertEquals(parse("arm"), Invocation.Arm(unspecified))
    assertEquals(parse("disarm"), Invocation.Disarm(unspecified))
    assertEquals(parse("stop"), Invocation.Stop(unspecified))
    assertEquals(parse("tui"), Invocation.Tui(unspecified))
    assert(message(parse("state", "1")).contains("state does not take an argument"))
    assert(!message(parse("state", secret)).contains(secret))
    assertEquals(CommandLine.terminalStatus(parse("state")), None)

  test("ref omits angles as None and keeps an explicit pair"):
    assertEquals(parse("ref"), Invocation.Reference(unspecified, None))
    assertEquals(parse("ref", "1.5", "-2"), Invocation.Reference(unspecified, Some(Command.Angles(1.5, -2.0))))
    assertEquals(parse("ref", "0", "0"), Invocation.Reference(unspecified, Some(Command.Angles(0.0, 0.0))))
    assert(message(parse("ref", "1")).contains("ref needs zero or two angles"))

  test("move takes pan, tilt, an optional speed, and --retarget"):
    assertEquals(
      parse("move", "10", "-3"),
      Invocation.Move(unspecified, Command.Angles(10.0, -3.0), Command.Modifiers(None, WhenBusy.Refuse)),
    )
    assertEquals(
      parse("move", "10", "-3", "0.25", "--retarget", "--host", "127.0.0.1"),
      Invocation.Move(local, Command.Angles(10.0, -3.0), Command.Modifiers(Some(scaleOf(0.25)), WhenBusy.Retarget)),
    )
    assert(message(parse("move", "10")).contains("move needs PAN TILT [SPEED]"))
    assert(message(parse("move", "10", "-3", "--speed", "0.5")).contains("unexpected option --speed"))
    assert(message(parse("move", "10", "-3", "0.01")).contains("speed is out of range"))

  test("rel and center take --speed and --retarget"):
    assertEquals(
      parse("rel", "1", "2", "--speed", "0.05", "--retarget"),
      Invocation.Relative(
        unspecified,
        Command.Angles(1.0, 2.0),
        Command.Modifiers(Some(scaleOf(0.05)), WhenBusy.Retarget),
      ),
    )
    assertEquals(parse("center"), Invocation.Center(unspecified, Command.Modifiers(None, WhenBusy.Refuse)))
    assertEquals(
      parse("center", "--speed", "1"),
      Invocation.Center(unspecified, Command.Modifiers(Some(scaleOf(1.0)), WhenBusy.Refuse)),
    )
    assert(message(parse("rel", "1")).contains("rel needs PAN TILT"))
    assert(message(parse("center", "0")).contains("center does not take an argument"))

  test("jog keeps a normalised vector and a non-negative duration"):
    assertEquals(
      parse("jog", "0.5", "-1", "2.5"),
      Invocation.Jog(unspecified, JogVector(jogOf(0.5), jogOf(-1.0)), 2.5),
    )
    assertEquals(parse("jog", "0", "0", "0"), Invocation.Jog(unspecified, JogVector.Zero, 0.0))
    assert(message(parse("jog", "0.01", "0", "1")).contains("jog pan is out of range"))
    assert(message(parse("jog", "0.5", "0", "-1")).contains("seconds is out of range"))
    assert(message(parse("jog", "0.5")).contains("jog needs PAN TILT SECONDS"))

  test("save and go take a slot, and go takes speed and retarget"):
    assertEquals(parse("save", "0"), Invocation.Save(unspecified, slotOf(0)))
    assertEquals(
      parse("go", "3", "--speed", "0.5", "--retarget"),
      Invocation.Go(unspecified, slotOf(3), Command.Modifiers(Some(scaleOf(0.5)), WhenBusy.Retarget)),
    )
    assert(message(parse("save", "8")).contains("slot is out of range"))
    assert(message(parse("go")).contains("go needs N"))
    assert(message(parse("--retarget", "save", "1")).contains("unexpected option --retarget"))

  test("set accepts every stored key and rejects a bad, duplicate, or empty patch"):
    assertEquals(parse("set", "pan_speed=12", "tilt_min=-30", "commissioned=true"), Invocation.Set(unspecified, stored))
    assertEquals(
      parse(
        "set",
        "pan_steps=4096",
        "tilt_steps=2000",
        "pan_min=-90",
        "tilt_min=-30",
        "pan_max=90",
        "tilt_max=50",
        "pan_speed=12",
        "tilt_speed=20",
        "pan_accel=8",
        "tilt_accel=8",
        "pan_jerk=80",
        "tilt_jerk=80",
        "pan_inverted=true",
        "tilt_inverted=false",
        "commissioned=TRUE",
      ),
      Invocation.Set(unspecified, fullSettings),
    )
    assert(message(parse("set")).contains("set needs KEY=VALUE"))
    assert(message(parse("set", "pan_speed=12", "pan_speed=13")).contains("duplicate key pan_speed"))
    assert(message(parse("set", "foo=1")).contains("unknown setting foo"))
    assert(message(parse("set", "pan_steps=1500")).contains("pan_steps is out of range"))
    assert(message(parse("set", "pan_steps=6001")).contains("pan_steps is out of range"))
    assert(message(parse("set", "tilt_max=60")).contains("tilt_max is out of range"))
    assertEquals(
      parse("set", "tilt_max=50"),
      Invocation.Set(unspecified, Command.emptySettings.copy(tiltMax = Some(50.0))),
    )
    assert(message(parse("set", "pan_min=0", "pan_max=0.5")).contains("pan range is under 1 deg"))
    assert(message(parse("set", "pan_speed")).contains("expected KEY=VALUE"))

  test("motion parses a scale and rejects an empty list or a scale of 0.01"):
    assertEquals(
      parse("motion", "speed=0.5"),
      Invocation.Motion(unspecified, Command.MotionPatch(Some(scaleOf(0.5)), None, None)),
    )
    assertEquals(
      parse("motion", "accel=0.05", "jerk=1"),
      Invocation.Motion(unspecified, Command.MotionPatch(None, Some(scaleOf(0.05)), Some(scaleOf(1.0)))),
    )
    assert(message(parse("motion")).contains("motion needs KEY=VALUE"))
    assert(message(parse("motion", "speed=0.01")).contains("speed is out of range"))
    assert(message(parse("motion", "foo=1")).contains("unknown motion key foo"))
    assert(message(parse("motion", "speed=0.5", "speed=0.25")).contains("duplicate key speed"))

  test("flags may follow the verb"):
    assertEquals(
      parse("move", "--retarget", "1", "2"),
      Invocation.Move(unspecified, Command.Angles(1.0, 2.0), Command.Modifiers(None, WhenBusy.Retarget)),
    )
    assert(message(parse("state", "--host", "127.0.0.1", "--host", "127.0.0.1")).contains("duplicate option --host"))
    assert(message(parse("move", "--retarget=true", "1", "2")).contains("retarget takes no value"))

  test("summary and config match the camx.py layout for the sample state"):
    val state = StateJson.parse(sample).fold(error => fail(error.toString), identity)
    assertEquals(Format.summary(state), "ok             pan   +0.00°  tilt   +0.00°  [released]")
    assertEquals(
      Format.config(state),
      """commissioned True  runtime scales: speed 1  accel 1  jerk 1
        |pan  steps 4096  x4  range -90..90 deg  speed 15 deg/s  accel 15  jerk 150  inverted False
        |tilt steps 4096  x1  range -30..50 deg  speed 20 deg/s  accel 20  jerk 200  inverted False""".stripMargin,
    )

  test("summary shows flags and a fault"):
    val state = StateJson.parse(sample).fold(error => fail(error.toString), identity)
    val shown = state.copy(isArmed = true, isMoving = true, fault = FaultCode.Stopped)
    assertEquals(Format.summary(shown), "ok             pan   +0.00°  tilt   +0.00°  [armed moving]  fault=stopped")

  private def parse(args: String*): Invocation =
    CommandLine.parse(Chunk(args*))

  private def message(parsed: Invocation): String =
    parsed match
      case Invocation.Usage(text) => text
      case other                  => fail(s"expected a usage error, got $other")

  private def portOf(raw: Int): Port =
    Port(raw).fold(error => fail(error.toString), identity)

  private def scaleOf(raw: Double): Scale =
    Scale(raw).fold(error => fail(error.toString), identity)

  private def jogOf(raw: Double): JogComponent =
    JogComponent(raw).fold(error => fail(error.toString), identity)

  private def slotOf(raw: Int): Slot =
    Slot(raw).fold(error => fail(error.toString), identity)

  private def stored: Command.SettingsPatch =
    Command.emptySettings.copy(panSpeed = Some(12.0), tiltMin = Some(-30.0), commissioned = Some(true))

  private def fullSettings: Command.SettingsPatch =
    Command.SettingsPatch(
      panSteps = Some(4096L),
      tiltSteps = Some(2000L),
      panMin = Some(-90.0),
      tiltMin = Some(-30.0),
      panMax = Some(90.0),
      tiltMax = Some(50.0),
      panSpeed = Some(12.0),
      tiltSpeed = Some(20.0),
      panAccel = Some(8.0),
      tiltAccel = Some(8.0),
      panJerk = Some(80.0),
      tiltJerk = Some(80.0),
      panInverted = Some(true),
      tiltInverted = Some(false),
      commissioned = Some(true),
    )

  private def sample: String =
    Files.readString(Path.of("docs", "research", "sample-state-1.2.0.json"))
