package com.worxbend.camx.cli

import com.worxbend.camx.discovery.ManualAddress
import com.worxbend.camx.protocol.{Command, JogComponent, JogVector, Port, Scale, Slot, WhenBusy}

import kyo.{Chunk, Duration}

/** Parses argv into the frozen invocation cases. Does not open a socket.
  *
  * A hostname is a bad address (exit 5), not a usage error (exit 2). Omitted `ref` angles stay `None`; the sender turns
  * that into `0, 0`. An explicit pair stays `Some`, including `0 0`. `--token` and `--serial` are rejected and their
  * text is not copied into the message.
  */
object CommandLine:
  def parse(args: Chunk[String]): Invocation =
    val words = args.toList
    if requestsHelp(words) then Invocation.Help
    else
      scan(words) match
        case Left(message) => Invocation.Usage(message)
        case Right(argv)   => invocation(argv)

  /** Help and usage are finished. A parsed command still has to run, so it has no status yet. */
  def terminalStatus(invocation: Invocation): Option[Int] =
    invocation match
      case Invocation.Help           =>
        Some(ExitCode.Accepted)
      case Invocation.Usage(message) =>
        Some(statusOf(message))
      case Invocation.Discover(_) | Invocation.Tui(_) | Invocation.State(_) | Invocation.Config(_) | Invocation.Arm(_) |
          Invocation.Disarm(_) | Invocation.Stop(_) | Invocation.Reference(_, _) | Invocation.Move(_, _, _) |
          Invocation.Relative(_, _, _) | Invocation.Center(_, _) | Invocation.Jog(_, _, _) | Invocation.Save(_, _) |
          Invocation.Go(_, _, _) | Invocation.Set(_, _) | Invocation.Motion(_, _) =>
        None

  /** Three seconds. `--wait` defaults to this, and only `discover` stores it. */
  private val DefaultWait: Duration = Duration.fromNanos(3_000_000_000L)
  private val HostFlags             = Set("host", "port")
  private val MoveFlags             = Set("host", "port", "retarget")
  private val SpeedFlags            = Set("host", "port", "speed", "retarget")
  private val ValueNames            = Set("host", "port", "wait", "speed", "token", "serial")
  private val BannedNames           = Set("token", "serial")

  /** protocol.md 4.3. The step-rate cap depends on the camera's current config, so speed has only a floor here. */
  private val StepMinimum                      = 2000L
  private val StepMaximum                      = 6000L
  private val PanMinimumDegrees                = -170.0
  private val PanMaximumDegrees                = 170.0
  private val TiltMinimumDegrees               = -30.0
  private val TiltMaximumDegrees               = 50.0
  private val AxisSpeedMinDegreesPerSecond     = 0.1
  private val AccelMinDegreesPerSec2           = 0.1
  private val AccelMaxDegreesPerSec2           = 20.0
  private val JerkMinDegreesPerSec3            = 1.0
  private val JerkMaxDegreesPerSec3            = 500.0
  private val MinimumSpanDegrees               = 1.0
  private val EmptyMotion: Command.MotionPatch = Command.MotionPatch(None, None, None)

  private def statusOf(message: String): Int =
    if Usage.isBadAddress(message) then ExitCode.Config else ExitCode.Usage

  private def invocation(argv: Argv): Invocation =
    argv.positionals.headOption match
      case None       => Invocation.Usage(Usage.rejected("missing command"))
      case Some(name) => verb(name, argv.positionals.drop(1), argv).fold(text => Invocation.Usage(text), identity)

  private def verb(name: String, args: Vector[String], argv: Argv): Either[String, Invocation] =
    name match
      case "tui" | "state" | "config" | "arm" | "disarm" | "stop" => plain(name, args, argv)
      case "discover" | "ref"                                     => readVerb(name, args, argv)
      case _                                                      => writeVerb(name, args, argv)

  private def readVerb(name: String, args: Vector[String], argv: Argv): Either[String, Invocation] =
    name match
      case "discover" => discover(args, argv)
      case "ref"      => reference(args, argv)
      case other      => Left(Usage.rejected(s"unknown command $other"))

  private def writeVerb(name: String, args: Vector[String], argv: Argv): Either[String, Invocation] =
    name match
      case "move"   => move(args, argv)
      case "rel"    => relative(args, argv)
      case "center" => center(args, argv)
      case "jog"    => jog(args, argv)
      case "save"   => save(args, argv)
      case "go"     => go(args, argv)
      case "set"    => settings(args, argv)
      case "motion" => motion(args, argv)
      case other    => Left(Usage.rejected(s"unknown command $other"))

  private def plain(name: String, args: Vector[String], argv: Argv): Either[String, Invocation] =
    for
      _      <- only(argv, HostFlags)
      _      <- noArgs(name, args)
      target <- targetOf(argv)
    yield plainNamed(name, target)

  private def plainNamed(name: String, target: Invocation.Target): Invocation =
    name match
      case "tui"    => Invocation.Tui(target)
      case "state"  => Invocation.State(target)
      case "config" => Invocation.Config(target)
      case "arm"    => Invocation.Arm(target)
      case "disarm" => Invocation.Disarm(target)
      case "stop"   => Invocation.Stop(target)
      case other    => Invocation.Usage(Usage.rejected(s"unknown command $other"))

  private def discover(args: Vector[String], argv: Argv): Either[String, Invocation] =
    for
      _      <- only(argv, Set("wait"))
      _      <- noArgs("discover", args)
      window <- waitOf(argv.values.get("wait"))
    yield Invocation.Discover(window)

  private def reference(args: Vector[String], argv: Argv): Either[String, Invocation] =
    for
      _      <- only(argv, HostFlags)
      aim    <- optionalAngles(args)
      target <- targetOf(argv)
    yield Invocation.Reference(target, aim)

  private def move(args: Vector[String], argv: Argv): Either[String, Invocation] =
    args match
      case Vector(pan, tilt)        => moveAt(argv, pan, tilt, None)
      case Vector(pan, tilt, speed) => moveAt(argv, pan, tilt, Some(speed))
      case _                        => Left(Usage.rejected("move needs PAN TILT [SPEED]"))

  private def moveAt(argv: Argv, pan: String, tilt: String, speed: Option[String]): Either[String, Invocation] =
    for
      _      <- only(argv, MoveFlags)
      target <- targetOf(argv)
      angles <- anglesOf(pan, tilt)
      mods   <- modifiers(argv, speed)
    yield Invocation.Move(target, angles, mods)

  private def relative(args: Vector[String], argv: Argv): Either[String, Invocation] =
    args match
      case Vector(pan, tilt) => relativeAt(argv, pan, tilt)
      case _                 => Left(Usage.rejected("rel needs PAN TILT"))

  private def relativeAt(argv: Argv, pan: String, tilt: String): Either[String, Invocation] =
    for
      _      <- only(argv, SpeedFlags)
      target <- targetOf(argv)
      angles <- anglesOf(pan, tilt)
      mods   <- modifiers(argv, argv.values.get("speed"))
    yield Invocation.Relative(target, angles, mods)

  private def center(args: Vector[String], argv: Argv): Either[String, Invocation] =
    for
      _      <- only(argv, SpeedFlags)
      _      <- noArgs("center", args)
      target <- targetOf(argv)
      mods   <- modifiers(argv, argv.values.get("speed"))
    yield Invocation.Center(target, mods)

  private def jog(args: Vector[String], argv: Argv): Either[String, Invocation] =
    args match
      case Vector(pan, tilt, seconds) => jogAt(argv, pan, tilt, seconds)
      case _                          => Left(Usage.rejected("jog needs PAN TILT SECONDS"))

  private def jogAt(argv: Argv, pan: String, tilt: String, seconds: String): Either[String, Invocation] =
    for
      _      <- only(argv, HostFlags)
      target <- targetOf(argv)
      vector <- jogVector(pan, tilt)
      held   <- holdSeconds(seconds)
    yield Invocation.Jog(target, vector, held)

  private def save(args: Vector[String], argv: Argv): Either[String, Invocation] =
    args match
      case Vector(text) => saveSlot(argv, text)
      case _            => Left(Usage.rejected("save needs N"))

  private def saveSlot(argv: Argv, text: String): Either[String, Invocation] =
    for
      _      <- only(argv, HostFlags)
      target <- targetOf(argv)
      slot   <- slotOf(text)
    yield Invocation.Save(target, slot)

  private def go(args: Vector[String], argv: Argv): Either[String, Invocation] =
    args match
      case Vector(text) => goSlot(argv, text)
      case _            => Left(Usage.rejected("go needs N"))

  private def goSlot(argv: Argv, text: String): Either[String, Invocation] =
    for
      _      <- only(argv, SpeedFlags)
      target <- targetOf(argv)
      slot   <- slotOf(text)
      mods   <- modifiers(argv, argv.values.get("speed"))
    yield Invocation.Go(target, slot, mods)

  private def settings(args: Vector[String], argv: Argv): Either[String, Invocation] =
    for
      _      <- only(argv, HostFlags)
      _      <- nonEmpty(args, "set needs KEY=VALUE")
      target <- targetOf(argv)
      patch  <- foldSettings(args)
    yield Invocation.Set(target, patch)

  private def motion(args: Vector[String], argv: Argv): Either[String, Invocation] =
    for
      _      <- only(argv, HostFlags)
      _      <- nonEmpty(args, "motion needs KEY=VALUE")
      target <- targetOf(argv)
      patch  <- foldMotion(args)
    yield Invocation.Motion(target, patch)

  private def foldSettings(args: Vector[String]): Either[String, Command.SettingsPatch] =
    args
      .foldLeft[Either[String, Command.SettingsPatch]](Right(Command.emptySettings)) { (built, word) =>
        built.flatMap(patch => oneSetting(patch, word))
      }
      .flatMap(checkSpan)

  private def foldMotion(args: Vector[String]): Either[String, Command.MotionPatch] =
    args.foldLeft[Either[String, Command.MotionPatch]](Right(EmptyMotion)) { (built, word) =>
      built.flatMap(patch => oneMotion(patch, word))
    }

  private def oneSetting(patch: Command.SettingsPatch, word: String): Either[String, Command.SettingsPatch] =
    pair(word).flatMap { (key, text) =>
      key match
        case "pan_steps" | "tilt_steps"                        => steps(patch, key, text)
        case "pan_min" | "tilt_min" | "pan_max" | "tilt_max"   => limit(patch, key, text)
        case "pan_speed" | "tilt_speed"                        => axisSpeed(patch, key, text)
        case "pan_accel" | "tilt_accel"                        => accel(patch, key, text)
        case "pan_jerk" | "tilt_jerk"                          => jerk(patch, key, text)
        case "pan_inverted" | "tilt_inverted" | "commissioned" => switch(patch, key, text)
        case other                                             => Left(Usage.rejected(s"unknown setting $other"))
    }

  private def oneMotion(patch: Command.MotionPatch, word: String): Either[String, Command.MotionPatch] =
    pair(word).flatMap { (key, text) =>
      key match
        case "speed" | "accel" | "jerk" => motionScale(patch, key, text)
        case other                      => Left(Usage.rejected(s"unknown motion key $other"))
    }

  private def steps(patch: Command.SettingsPatch, key: String, text: String): Either[String, Command.SettingsPatch] =
    whole(text, key).flatMap { number =>
      if number < StepMinimum || number > StepMaximum then Left(Usage.rejected(s"$key is out of range: $text"))
      else placeSteps(patch, key, number)
    }

  private def placeSteps(
      patch: Command.SettingsPatch,
      key: String,
      number: Long,
  ): Either[String, Command.SettingsPatch] =
    key match
      case "pan_steps"  => unused(patch.panSteps, key, patch.copy(panSteps = Some(number)))
      case "tilt_steps" => unused(patch.tiltSteps, key, patch.copy(tiltSteps = Some(number)))
      case other        => Left(Usage.rejected(s"unknown setting $other"))

  private def limit(patch: Command.SettingsPatch, key: String, text: String): Either[String, Command.SettingsPatch] =
    bounded(text, key, limitLow(key), limitHigh(key)).flatMap(number => placeLimit(patch, key, number))

  private def limitLow(key: String): Double =
    key match
      case "pan_min"  => PanMinimumDegrees
      case "tilt_min" => TiltMinimumDegrees
      case _          => 0.0

  private def limitHigh(key: String): Double =
    key match
      case "pan_max"  => PanMaximumDegrees
      case "tilt_max" => TiltMaximumDegrees
      case _          => 0.0

  private def placeLimit(
      patch: Command.SettingsPatch,
      key: String,
      degrees: Double,
  ): Either[String, Command.SettingsPatch] =
    key match
      case "pan_min"  => unused(patch.panMin, key, patch.copy(panMin = Some(degrees)))
      case "tilt_min" => unused(patch.tiltMin, key, patch.copy(tiltMin = Some(degrees)))
      case "pan_max"  => unused(patch.panMax, key, patch.copy(panMax = Some(degrees)))
      case "tilt_max" => unused(patch.tiltMax, key, patch.copy(tiltMax = Some(degrees)))
      case other      => Left(Usage.rejected(s"unknown setting $other"))

  private def axisSpeed(
      patch: Command.SettingsPatch,
      key: String,
      text: String,
  ): Either[String, Command.SettingsPatch] =
    atLeast(text, key, AxisSpeedMinDegreesPerSecond).flatMap { degreesPerSecond =>
      key match
        case "pan_speed"  => unused(patch.panSpeed, key, patch.copy(panSpeed = Some(degreesPerSecond)))
        case "tilt_speed" => unused(patch.tiltSpeed, key, patch.copy(tiltSpeed = Some(degreesPerSecond)))
        case other        => Left(Usage.rejected(s"unknown setting $other"))
    }

  private def accel(patch: Command.SettingsPatch, key: String, text: String): Either[String, Command.SettingsPatch] =
    bounded(text, key, AccelMinDegreesPerSec2, AccelMaxDegreesPerSec2).flatMap { degrees =>
      key match
        case "pan_accel"  => unused(patch.panAccel, key, patch.copy(panAccel = Some(degrees)))
        case "tilt_accel" => unused(patch.tiltAccel, key, patch.copy(tiltAccel = Some(degrees)))
        case other        => Left(Usage.rejected(s"unknown setting $other"))
    }

  private def jerk(patch: Command.SettingsPatch, key: String, text: String): Either[String, Command.SettingsPatch] =
    bounded(text, key, JerkMinDegreesPerSec3, JerkMaxDegreesPerSec3).flatMap { degrees =>
      key match
        case "pan_jerk"  => unused(patch.panJerk, key, patch.copy(panJerk = Some(degrees)))
        case "tilt_jerk" => unused(patch.tiltJerk, key, patch.copy(tiltJerk = Some(degrees)))
        case other       => Left(Usage.rejected(s"unknown setting $other"))
    }

  private def switch(patch: Command.SettingsPatch, key: String, text: String): Either[String, Command.SettingsPatch] =
    enabled(text, key).flatMap { on =>
      key match
        case "pan_inverted"  => unused(patch.panInverted, key, patch.copy(panInverted = Some(on)))
        case "tilt_inverted" => unused(patch.tiltInverted, key, patch.copy(tiltInverted = Some(on)))
        case "commissioned"  => unused(patch.commissioned, key, patch.copy(commissioned = Some(on)))
        case other           => Left(Usage.rejected(s"unknown setting $other"))
    }

  private def motionScale(
      patch: Command.MotionPatch,
      key: String,
      text: String,
  ): Either[String, Command.MotionPatch] =
    scaleOf(text, key).flatMap { scale =>
      key match
        case "speed" => unused(patch.speed, key, patch.copy(speed = Some(scale)))
        case "accel" => unused(patch.accel, key, patch.copy(accel = Some(scale)))
        case "jerk"  => unused(patch.jerk, key, patch.copy(jerk = Some(scale)))
        case other   => Left(Usage.rejected(s"unknown motion key $other"))
    }

  private def checkSpan(patch: Command.SettingsPatch): Either[String, Command.SettingsPatch] =
    span("pan", patch.panMin, patch.panMax).flatMap(_ => span("tilt", patch.tiltMin, patch.tiltMax)).map(_ => patch)

  private def span(axis: String, low: Option[Double], high: Option[Double]): Either[String, Unit] =
    (low, high) match
      case (Some(minimum), Some(maximum)) if maximum - minimum < MinimumSpanDegrees =>
        Left(Usage.rejected(s"$axis range is under 1 deg"))
      case _                                                                        =>
        Right(())

  private def optionalAngles(args: Vector[String]): Either[String, Option[Command.Angles]] =
    args match
      case Vector()          => Right(None)
      case Vector(pan, tilt) => anglesOf(pan, tilt).map(Some(_))
      case _                 => Left(Usage.rejected("ref needs zero or two angles"))

  private def anglesOf(pan: String, tilt: String): Either[String, Command.Angles] =
    for
      panDegrees  <- finite(pan, "pan")
      tiltDegrees <- finite(tilt, "tilt")
    yield Command.Angles(panDegrees, tiltDegrees)

  private def modifiers(argv: Argv, speedText: Option[String]): Either[String, Command.Modifiers] =
    speedOf(speedText).map { speed =>
      val whenBusy = if argv.switches.contains("retarget") then WhenBusy.Retarget else WhenBusy.Refuse
      Command.Modifiers(speed, whenBusy)
    }

  private def speedOf(text: Option[String]): Either[String, Option[Scale]] =
    text match
      case None      => Right(None)
      case Some(raw) => scaleOf(raw, "speed").map(Some(_))

  private def jogVector(pan: String, tilt: String): Either[String, JogVector] =
    for
      panAxis  <- component("pan", pan)
      tiltAxis <- component("tilt", tilt)
    yield JogVector(panAxis, tiltAxis)

  private def component(axis: String, text: String): Either[String, JogComponent] =
    finite(text, s"jog $axis").flatMap { number =>
      JogComponent(number) match
        case Right(speed) => Right(speed)
        case Left(_)      => Left(Usage.rejected(s"jog $axis is out of range: $text"))
    }

  private def holdSeconds(text: String): Either[String, Double] =
    finite(text, "seconds").flatMap { number =>
      if number < 0 then Left(Usage.rejected(s"seconds is out of range: $text")) else Right(number)
    }

  private def slotOf(text: String): Either[String, Slot] =
    whole(text, "slot").flatMap { number =>
      if number < Int.MinValue || number > Int.MaxValue then Left(Usage.rejected(s"slot is out of range: $text"))
      else
        Slot(number.toInt) match
          case Right(slot) => Right(slot)
          case Left(_)     => Left(Usage.rejected(s"slot is out of range: $text"))
    }

  private def targetOf(argv: Argv): Either[String, Invocation.Target] =
    argv.values.get("host") match
      case None       => portOnly(argv.values.get("port")).map(port => Invocation.Target(None, port))
      case Some(text) => addressed(text, argv.values.get("port"))

  private def portOnly(text: Option[String]): Either[String, Port] =
    text match
      case None      => Right(Port.Http)
      case Some(raw) => portText(raw)

  private def addressed(text: String, portFlag: Option[String]): Either[String, Invocation.Target] =
    ManualAddress.parseManualAddress(text) match
      case None                 =>
        Left(Usage.badAddress(s"--host $text"))
      case Some((host, parsed)) =>
        if text.contains(':') then embedded(host, parsed, portFlag)
        else explicit(host, portFlag)

  private def embedded(host: String, parsed: Port, portFlag: Option[String]): Either[String, Invocation.Target] =
    portFlag match
      case None       => Right(Invocation.Target(Some(host), parsed))
      case Some(text) =>
        portText(text).flatMap { port =>
          if port == parsed then Right(Invocation.Target(Some(host), port))
          else Left(Usage.rejected("port does not match --host"))
        }

  private def explicit(host: String, portFlag: Option[String]): Either[String, Invocation.Target] =
    portOnly(portFlag).map(port => Invocation.Target(Some(host), port))

  private def portText(text: String): Either[String, Port] =
    if text.nonEmpty && text.forall(_.isDigit) then portDigits(text)
    else Left(Usage.rejected(s"port is not an integer: $text"))

  private def portDigits(text: String): Either[String, Port] =
    if text.length > 5 then Left(Usage.badAddress(s"--port $text"))
    else
      Port(text.toInt) match
        case Right(port) => Right(port)
        case Left(_)     => Left(Usage.badAddress(s"--port $text"))

  private def waitOf(text: Option[String]): Either[String, Duration] =
    text match
      case None      => Right(DefaultWait)
      case Some(raw) => waitSeconds(raw)

  private def waitSeconds(text: String): Either[String, Duration] =
    try durationOf(new java.math.BigDecimal(text.trim))
    catch case _: NumberFormatException => Left(Usage.rejected(s"wait is not a number: $text"))

  private def durationOf(seconds: java.math.BigDecimal): Either[String, Duration] =
    if seconds.signum < 0 then Left(Usage.rejected(s"wait is out of range: $seconds"))
    else nanos(seconds)

  private def nanos(seconds: java.math.BigDecimal): Either[String, Duration] =
    try
      val whole = seconds.movePointRight(9).setScale(0, java.math.RoundingMode.HALF_UP)
      Right(Duration.fromNanos(whole.longValueExact))
    catch case _: ArithmeticException => Left(Usage.rejected(s"wait is out of range: $seconds"))

  private def only(argv: Argv, allowed: Set[String]): Either[String, Unit] =
    val extra = (argv.values.keySet ++ argv.switches -- allowed).toList.sorted
    extra match
      case Nil       => Right(())
      case name :: _ => Left(Usage.rejected(s"unexpected option --$name"))

  private def noArgs(name: String, args: Vector[String]): Either[String, Unit] =
    if args.isEmpty then Right(()) else Left(Usage.rejected(s"$name does not take an argument"))

  private def nonEmpty(args: Vector[String], detail: String): Either[String, Unit] =
    if args.nonEmpty then Right(()) else Left(Usage.rejected(detail))

  private def pair(word: String): Either[String, (String, String)] =
    val split = word.indexOf('=')
    if split <= 0 then Left(Usage.rejected(s"expected KEY=VALUE, got $word"))
    else
      val key  = word.take(split).trim
      val text = word.drop(split + 1).trim
      if key.isEmpty || text.isEmpty then Left(Usage.rejected(s"expected KEY=VALUE, got $word"))
      else Right((key, text))

  private def unused[A, B](current: Option[A], key: String, updated: B): Either[String, B] =
    if current.isDefined then Left(Usage.rejected(s"duplicate key $key")) else Right(updated)

  private def finite(text: String, key: String): Either[String, Double] =
    try
      val number = text.trim.toDouble
      if number.isFinite then Right(number) else Left(Usage.rejected(s"$key is not a number: $text"))
    catch case _: NumberFormatException => Left(Usage.rejected(s"$key is not a number: $text"))

  private def whole(text: String, key: String): Either[String, Long] =
    finite(text, key).flatMap { number =>
      if number.isWhole && number >= Long.MinValue.toDouble && number <= Long.MaxValue.toDouble then
        Right(number.toLong)
      else Left(Usage.rejected(s"$key is not a whole number: $text"))
    }

  private def bounded(text: String, key: String, low: Double, high: Double): Either[String, Double] =
    finite(text, key).flatMap { number =>
      if number >= low && number <= high then Right(number)
      else Left(Usage.rejected(s"$key is out of range: $text"))
    }

  private def atLeast(text: String, key: String, low: Double): Either[String, Double] =
    finite(text, key).flatMap { number =>
      if number >= low then Right(number) else Left(Usage.rejected(s"$key is out of range: $text"))
    }

  private def scaleOf(text: String, key: String): Either[String, Scale] =
    finite(text, key).flatMap { number =>
      Scale(number) match
        case Right(scale) => Right(scale)
        case Left(_)      => Left(Usage.rejected(s"$key is out of range: $text"))
    }

  private def enabled(text: String, key: String): Either[String, Boolean] =
    text.toLowerCase match
      case "true"  => Right(true)
      case "false" => Right(false)
      case _       => Left(Usage.rejected(s"$key is not true or false: $text"))

  private def scan(words: List[String]): Either[String, Argv] =
    scanFrom(words, Argv(Set.empty, Map.empty, Vector.empty))

  private def scanFrom(words: List[String], argv: Argv): Either[String, Argv] =
    words match
      case Nil                                   => Right(argv)
      case word :: tail if word.startsWith("--") =>
        readFlag(word, tail, argv).flatMap { (rest, updated) =>
          scanFrom(rest, updated)
        }
      case word :: tail                          =>
        scanFrom(tail, argv.copy(positionals = argv.positionals :+ word))

  private def readFlag(word: String, tail: List[String], argv: Argv): Either[String, (List[String], Argv)] =
    val body  = word.drop(2)
    val split = body.indexOf('=')
    if split == 0 || body.isEmpty then Left(Usage.rejected(s"unknown option --$body"))
    else if split < 0 then flagBare(body, tail, argv)
    else flagAttached(body.take(split), body.drop(split + 1), tail, argv)

  private def flagBare(name: String, tail: List[String], argv: Argv): Either[String, (List[String], Argv)] =
    if BannedNames.contains(name) then Left(Usage.rejected(s"--$name is not a camx option"))
    else if ValueNames.contains(name) then takeValue(name, tail, argv)
    else if name == "retarget" then putSwitch(argv, name).map(updated => (tail, updated))
    else Left(Usage.rejected(s"unknown option --$name"))

  private def flagAttached(
      name: String,
      text: String,
      tail: List[String],
      argv: Argv,
  ): Either[String, (List[String], Argv)] =
    if BannedNames.contains(name) then Left(Usage.rejected(s"--$name is not a camx option"))
    else if name == "retarget" then Left(Usage.rejected("retarget takes no value"))
    else if ValueNames.contains(name) then putValue(argv, name, text).map(updated => (tail, updated))
    else Left(Usage.rejected(s"unknown option --$name"))

  private def takeValue(name: String, tail: List[String], argv: Argv): Either[String, (List[String], Argv)] =
    tail match
      case Nil          => Left(Usage.rejected(s"--$name needs a value"))
      case text :: rest => putValue(argv, name, text).map(updated => (rest, updated))

  private def putValue(argv: Argv, name: String, text: String): Either[String, Argv] =
    if argv.values.contains(name) then Left(Usage.rejected(s"duplicate option --$name"))
    else Right(argv.copy(values = argv.values.updated(name, text)))

  private def putSwitch(argv: Argv, name: String): Either[String, Argv] =
    if argv.switches.contains(name) then Left(Usage.rejected(s"duplicate option --$name"))
    else Right(argv.copy(switches = argv.switches + name))

  private def requestsHelp(words: List[String]): Boolean =
    helpBeforeVerb(words)

  private def helpBeforeVerb(words: List[String]): Boolean =
    words match
      case Nil                                     => false
      case ("-h" | "--help") :: _                  => true
      case word :: _ if word.startsWith("--help=") => true
      case word :: tail if word.startsWith("--")   => skipFlag(word, tail, helpBeforeVerb)
      case "help" :: _                             => true
      case _ :: tail                               => helpAfterVerb(tail)

  private def helpAfterVerb(words: List[String]): Boolean =
    words match
      case Nil                                     => false
      case ("-h" | "--help") :: _                  => true
      case word :: _ if word.startsWith("--help=") => true
      case word :: tail if word.startsWith("--")   => skipFlag(word, tail, helpAfterVerb)
      case _ :: tail                               => helpAfterVerb(tail)

  private def skipFlag(word: String, tail: List[String], continueScan: List[String] => Boolean): Boolean =
    val body     = word.drop(2)
    val attached = body.contains('=')
    val name     = if attached then body.takeWhile(_ != '=') else body
    if !attached && ValueNames.contains(name) then skipValue(tail, continueScan)
    else continueScan(tail)

  private def skipValue(tail: List[String], continueScan: List[String] => Boolean): Boolean =
    tail match
      case Nil       => false
      case _ :: rest => continueScan(rest)

  private final case class Argv(switches: Set[String], values: Map[String, String], positionals: Vector[String])
