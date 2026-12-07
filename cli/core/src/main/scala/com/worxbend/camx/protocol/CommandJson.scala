package com.worxbend.camx.protocol

// `Maybe`, `Json`, and `Schema` are package-level names. `kyo.*` also defines `kyo.Command`, which would hide this package's `Command`.
import kyo.schema.*
import kyo.{Absent, Json, Maybe, Present, Schema}

/** Encodes one command. Field order is `op`, `epoch`, `seq`, then the op fields. Refusals happen before any socket. */
object CommandJson:
  def encode(command: Command): Either[ProtocolError, String] =
    wireOf(command).map(render)

  private def render(wire: Wire): String =
    val json = Json.encode[Wire](wire)
    wire match
      case _: WireMotion => wholeMotionScale(json)
      case _             => json

  /** Scale's only whole value is 1. Kyo writes that double as `1.0`; the motion oracle uses `1`. */
  private def wholeMotionScale(json: String): String =
    json
      .replace("\"speed\":1.0", "\"speed\":1")
      .replace("\"accel\":1.0", "\"accel\":1")
      .replace("\"jerk\":1.0", "\"jerk\":1")

  private def wireOf(command: Command): Either[ProtocolError, Wire] =
    command match
      case Command.Stop                                      => Right(WireStop())
      case Command.Heartbeat(epoch, seq)                     => plain(WireHeartbeat.apply, epoch, seq)
      case Command.Arm(epoch, seq)                           => plain(WireArm.apply, epoch, seq)
      case Command.Disarm(epoch, seq)                        => plain(WireDisarm.apply, epoch, seq)
      case Command.Reference(epoch, seq, angles)             =>
        reference(epoch, seq, angles)
      case Command.Move(epoch, seq, angles, modifiers)       =>
        aimed(WireMove.apply, epoch, seq, angles, modifiers)
      case Command.Relative(epoch, seq, angles, modifiers)   =>
        aimed(WireRelative.apply, epoch, seq, angles, modifiers)
      case Command.Center(epoch, seq, modifiers)             =>
        center(epoch, seq, modifiers)
      case Command.PresetMove(epoch, seq, slot, modifiers)   =>
        presetMove(epoch, seq, slot, modifiers)
      case Command.Jog(epoch, seq, vector)                   =>
        jog(epoch, seq, vector)
      case Command.Motion(epoch, seq, patch)                 =>
        motion(epoch, seq, patch)
      case Command.Settings(epoch, seq, patch)               =>
        settings(epoch, seq, patch)
      case Command.PresetSet(epoch, seq, slot, angles, name) =>
        presetSet(epoch, seq, slot, angles, name)
      case Command.PresetSave(epoch, seq, slot, name)        =>
        presetSave(epoch, seq, slot, name)
      case Command.PresetClear(epoch, seq, slot)             =>
        plain((epochNumber, seqNumber) => WirePresetClear(epochNumber, seqNumber, slot.toInt), epoch, seq)

  private def plain(
      build: (Long, Long) => Wire,
      epoch: Epoch,
      seq: Seq,
  ): Either[ProtocolError, Wire] =
    numbers(epoch, seq).map((epochNumber, seqNumber) => build(epochNumber, seqNumber))

  private def reference(epoch: Epoch, seq: Seq, angles: Command.Angles): Either[ProtocolError, Wire] =
    for
      session <- numbers(epoch, seq)
      aim     <- finiteAngles(angles)
    yield WireReference(session._1, session._2, aim._1, aim._2)

  private def aimed(
      build: (Long, Long, Double, Double, Maybe[Double], Maybe[Boolean]) => Wire,
      epoch: Epoch,
      seq: Seq,
      angles: Command.Angles,
      modifiers: Command.Modifiers,
  ): Either[ProtocolError, Wire] =
    for
      session <- numbers(epoch, seq)
      aim     <- finiteAngles(angles)
    yield build(session._1, session._2, aim._1, aim._2, maybeScale(modifiers.speed), maybeRetarget(modifiers.whenBusy))

  private def center(epoch: Epoch, seq: Seq, modifiers: Command.Modifiers): Either[ProtocolError, Wire] =
    numbers(epoch, seq).map: (epochNumber, seqNumber) =>
      WireCenter(epochNumber, seqNumber, maybeScale(modifiers.speed), maybeRetarget(modifiers.whenBusy))

  private def presetMove(
      epoch: Epoch,
      seq: Seq,
      slot: Slot,
      modifiers: Command.Modifiers,
  ): Either[ProtocolError, Wire] =
    numbers(epoch, seq).map: (epochNumber, seqNumber) =>
      WirePresetMove(
        epochNumber,
        seqNumber,
        slot.toInt,
        maybeScale(modifiers.speed),
        maybeRetarget(modifiers.whenBusy),
      )

  private def jog(epoch: Epoch, seq: Seq, vector: JogVector): Either[ProtocolError, Wire] =
    numbers(epoch, seq).map: (epochNumber, seqNumber) =>
      WireJog(epochNumber, seqNumber, vector.pan.toDouble, vector.tilt.toDouble)

  private def motion(epoch: Epoch, seq: Seq, patch: Command.MotionPatch): Either[ProtocolError, Wire] =
    if patch.speed.isEmpty && patch.accel.isEmpty && patch.jerk.isEmpty then Left(ProtocolError.EmptyMotion)
    else
      numbers(epoch, seq).map: (epochNumber, seqNumber) =>
        WireMotion(
          epochNumber,
          seqNumber,
          maybeScale(patch.speed),
          maybeScale(patch.accel),
          maybeScale(patch.jerk),
        )

  private def settings(epoch: Epoch, seq: Seq, patch: Command.SettingsPatch): Either[ProtocolError, Wire] =
    for
      _       <- if occupied(patch) == 0 then Left(ProtocolError.EmptySettings) else Right(())
      _       <- finiteSettings(patch)
      session <- numbers(epoch, seq)
    yield wireSettings(session._1, session._2, patch)

  private def presetSet(
      epoch: Epoch,
      seq: Seq,
      slot: Slot,
      angles: Command.Angles,
      name: Option[PresetName],
  ): Either[ProtocolError, Wire] =
    for
      session <- numbers(epoch, seq)
      aim     <- finiteAngles(angles)
    yield WirePresetSet(session._1, session._2, slot.toInt, aim._1, aim._2, maybeName(name))

  private def presetSave(
      epoch: Epoch,
      seq: Seq,
      slot: Slot,
      name: Option[PresetName],
  ): Either[ProtocolError, Wire] =
    numbers(epoch, seq).map: (epochNumber, seqNumber) =>
      WirePresetSave(epochNumber, seqNumber, slot.toInt, maybeName(name))

  private def numbers(epoch: Epoch, seq: Seq): Either[ProtocolError, (Long, Long)] =
    if seq.toLong <= 0L then Left(ProtocolError.SeqOutOfRange(seq.toLong))
    else Right((epoch.toLong, seq.toLong))

  private def finiteAngles(angles: Command.Angles): Either[ProtocolError, (Double, Double)] =
    for
      pan  <- finite("pan", angles.pan)
      tilt <- finite("tilt", angles.tilt)
    yield (pan, tilt)

  private def finite(field: String, number: Double): Either[ProtocolError, Double] =
    if number.isFinite then Right(number) else Left(ProtocolError.NonFinite(field))

  private def finiteOption(field: String, number: Option[Double]): Either[ProtocolError, Unit] =
    number match
      case Some(raw) if !raw.isFinite => Left(ProtocolError.NonFinite(field))
      case Some(_) | None             => Right(())

  private def finiteSettings(patch: Command.SettingsPatch): Either[ProtocolError, Unit] =
    for
      _ <- finiteOption("pan_min", patch.panMin)
      _ <- finiteOption("tilt_min", patch.tiltMin)
      _ <- finiteOption("pan_max", patch.panMax)
      _ <- finiteOption("tilt_max", patch.tiltMax)
      _ <- finiteOption("pan_speed", patch.panSpeed)
      _ <- finiteOption("tilt_speed", patch.tiltSpeed)
      _ <- finiteOption("pan_accel", patch.panAccel)
      _ <- finiteOption("tilt_accel", patch.tiltAccel)
      _ <- finiteOption("pan_jerk", patch.panJerk)
      _ <- finiteOption("tilt_jerk", patch.tiltJerk)
    yield ()

  private def occupied(patch: Command.SettingsPatch): Int =
    count(patch.panSteps) + count(patch.tiltSteps) + count(patch.panMin) + count(patch.tiltMin) +
      count(patch.panMax) + count(patch.tiltMax) + count(patch.panSpeed) + count(patch.tiltSpeed) +
      count(patch.panAccel) + count(patch.tiltAccel) + count(patch.panJerk) + count(patch.tiltJerk) +
      count(patch.panInverted) + count(patch.tiltInverted) + count(patch.commissioned)

  private def count[A](present: Option[A]): Int =
    if present.isEmpty then 0 else 1

  private def maybeScale(speed: Option[Scale]): Maybe[Double] =
    speed match
      case Some(scale) => Present(scale.toDouble)
      case None        => Absent

  private def maybeRetarget(whenBusy: WhenBusy): Maybe[Boolean] =
    whenBusy match
      case WhenBusy.Retarget => Present(true)
      case WhenBusy.Refuse   => Absent

  private def maybeName(name: Option[PresetName]): Maybe[String] =
    name match
      case Some(preset) => Present(preset.text)
      case None         => Absent

  private def maybeLong(number: Option[Long]): Maybe[Long] =
    number match
      case Some(raw) => Present(raw)
      case None      => Absent

  private def maybeDouble(number: Option[Double]): Maybe[Double] =
    number match
      case Some(raw) => Present(raw)
      case None      => Absent

  private def maybeBool(flag: Option[Boolean]): Maybe[Boolean] =
    flag match
      case Some(raw) => Present(raw)
      case None      => Absent

  private def wireSettings(epoch: Long, seq: Long, patch: Command.SettingsPatch): WireSettings =
    WireSettings(
      epoch,
      seq,
      maybeLong(patch.panSteps),
      maybeLong(patch.tiltSteps),
      maybeDouble(patch.panMin),
      maybeDouble(patch.tiltMin),
      maybeDouble(patch.panMax),
      maybeDouble(patch.tiltMax),
      maybeDouble(patch.panSpeed),
      maybeDouble(patch.tiltSpeed),
      maybeDouble(patch.panAccel),
      maybeDouble(patch.tiltAccel),
      maybeDouble(patch.panJerk),
      maybeDouble(patch.tiltJerk),
      maybeBool(patch.panInverted),
      maybeBool(patch.tiltInverted),
      maybeBool(patch.commissioned),
    )

  @discriminator("op")
  private sealed trait Wire derives Schema

  @rename("stop")
  private final case class WireStop() extends Wire derives Schema

  @rename("heartbeat")
  private final case class WireHeartbeat(epoch: Long, seq: Long) extends Wire derives Schema

  @rename("arm")
  private final case class WireArm(epoch: Long, seq: Long) extends Wire derives Schema

  @rename("disarm")
  private final case class WireDisarm(epoch: Long, seq: Long) extends Wire derives Schema

  @rename("reference")
  private final case class WireReference(epoch: Long, seq: Long, pan: Double, tilt: Double) extends Wire derives Schema

  @rename("move")
  private final case class WireMove(
      epoch: Long,
      seq: Long,
      pan: Double,
      tilt: Double,
      @omit speed: Maybe[Double],
      @omit retarget: Maybe[Boolean],
  ) extends Wire derives Schema

  @rename("relative")
  private final case class WireRelative(
      epoch: Long,
      seq: Long,
      pan: Double,
      tilt: Double,
      @omit speed: Maybe[Double],
      @omit retarget: Maybe[Boolean],
  ) extends Wire derives Schema

  @rename("center")
  private final case class WireCenter(
      epoch: Long,
      seq: Long,
      @omit speed: Maybe[Double],
      @omit retarget: Maybe[Boolean],
  ) extends Wire derives Schema

  @rename("preset_move")
  private final case class WirePresetMove(
      epoch: Long,
      seq: Long,
      slot: Int,
      @omit speed: Maybe[Double],
      @omit retarget: Maybe[Boolean],
  ) extends Wire derives Schema

  @rename("jog")
  private final case class WireJog(epoch: Long, seq: Long, pan: Double, tilt: Double) extends Wire derives Schema

  @rename("motion")
  private final case class WireMotion(
      epoch: Long,
      seq: Long,
      @omit speed: Maybe[Double],
      @omit accel: Maybe[Double],
      @omit jerk: Maybe[Double],
  ) extends Wire derives Schema

  // Field names are the wire names. The sum writer emits Scala names and ignores field `@rename`, and a product encode reorders renamed keys.
  @rename("settings")
  private final case class WireSettings(
      epoch: Long,
      seq: Long,
      @omit `pan_steps`: Maybe[Long],
      @omit `tilt_steps`: Maybe[Long],
      @omit `pan_min`: Maybe[Double],
      @omit `tilt_min`: Maybe[Double],
      @omit `pan_max`: Maybe[Double],
      @omit `tilt_max`: Maybe[Double],
      @omit `pan_speed`: Maybe[Double],
      @omit `tilt_speed`: Maybe[Double],
      @omit `pan_accel`: Maybe[Double],
      @omit `tilt_accel`: Maybe[Double],
      @omit `pan_jerk`: Maybe[Double],
      @omit `tilt_jerk`: Maybe[Double],
      @omit `pan_inverted`: Maybe[Boolean],
      @omit `tilt_inverted`: Maybe[Boolean],
      @omit commissioned: Maybe[Boolean],
  ) extends Wire derives Schema

  @rename("preset_set")
  private final case class WirePresetSet(
      epoch: Long,
      seq: Long,
      slot: Int,
      pan: Double,
      tilt: Double,
      @omit name: Maybe[String],
  ) extends Wire derives Schema

  @rename("preset_save")
  private final case class WirePresetSave(epoch: Long, seq: Long, slot: Int, @omit name: Maybe[String]) extends Wire
      derives Schema

  @rename("preset_clear")
  private final case class WirePresetClear(epoch: Long, seq: Long, slot: Int) extends Wire derives Schema
