package com.worxbend.camx.protocol

/** A command the session can encode. `Stop` has no epoch. `Heartbeat` is built by the loop, not by a user verb. `Jog`,
  * `Move`, `Relative`, `Center`, and `PresetMove` need this client to own the arm.
  */
enum Command derives CanEqual:
  case Stop
  case Heartbeat(epoch: Epoch, seq: Seq)
  case Arm(epoch: Epoch, seq: Seq)
  case Disarm(epoch: Epoch, seq: Seq)
  case Reference(epoch: Epoch, seq: Seq, angles: Command.Angles)
  case Move(epoch: Epoch, seq: Seq, angles: Command.Angles, modifiers: Command.Modifiers)
  case Relative(epoch: Epoch, seq: Seq, angles: Command.Angles, modifiers: Command.Modifiers)
  case Center(epoch: Epoch, seq: Seq, modifiers: Command.Modifiers)
  case PresetMove(epoch: Epoch, seq: Seq, slot: Slot, modifiers: Command.Modifiers)
  case Jog(epoch: Epoch, seq: Seq, vector: JogVector)
  case Motion(epoch: Epoch, seq: Seq, patch: Command.MotionPatch)
  case Settings(epoch: Epoch, seq: Seq, patch: Command.SettingsPatch)
  case PresetSet(epoch: Epoch, seq: Seq, slot: Slot, angles: Command.Angles, name: Option[PresetName])
  case PresetSave(epoch: Epoch, seq: Seq, slot: Slot, name: Option[PresetName])
  case PresetClear(epoch: Epoch, seq: Seq, slot: Slot)

  def op: String =
    this match
      case Stop                     => "stop"
      case Heartbeat(_, _)          => "heartbeat"
      case Arm(_, _)                => "arm"
      case Disarm(_, _)             => "disarm"
      case Reference(_, _, _)       => "reference"
      case Move(_, _, _, _)         => "move"
      case Relative(_, _, _, _)     => "relative"
      case Center(_, _, _)          => "center"
      case PresetMove(_, _, _, _)   => "preset_move"
      case Jog(_, _, _)             => "jog"
      case Motion(_, _, _)          => "motion"
      case Settings(_, _, _)        => "settings"
      case PresetSet(_, _, _, _, _) => "preset_set"
      case PresetSave(_, _, _, _)   => "preset_save"
      case PresetClear(_, _, _)     => "preset_clear"

  def needsOwnership: Boolean =
    this match
      case Jog(_, _, _) | Move(_, _, _, _) | Relative(_, _, _, _) | Center(_, _, _) | PresetMove(_, _, _, _) =>
        true
      case Stop | Heartbeat(_, _) | Arm(_, _) | Disarm(_, _) | Reference(_, _, _) | Motion(_, _, _) |
          Settings(_, _, _) | PresetSet(_, _, _, _, _) | PresetSave(_, _, _, _) | PresetClear(_, _, _) =>
        false

object Command:

  /** Degrees for a reference or a move. Not a scale. */
  final case class Angles(pan: Double, tilt: Double) derives CanEqual

  /** Optional per-move speed, and whether a running move may be replaced. */
  final case class Modifiers(speed: Option[Scale], whenBusy: WhenBusy) derives CanEqual

  /** At least one of the three scales. Omitted fields stay as they are on the camera. */
  final case class MotionPatch(speed: Option[Scale], accel: Option[Scale], jerk: Option[Scale]) derives CanEqual

  /** Stored settings. Absent fields are omitted. An empty patch is refused before send. */
  final case class SettingsPatch(
      panSteps: Option[Long],
      tiltSteps: Option[Long],
      panMin: Option[Double],
      tiltMin: Option[Double],
      panMax: Option[Double],
      tiltMax: Option[Double],
      panSpeed: Option[Double],
      tiltSpeed: Option[Double],
      panAccel: Option[Double],
      tiltAccel: Option[Double],
      panJerk: Option[Double],
      tiltJerk: Option[Double],
      panInverted: Option[Boolean],
      tiltInverted: Option[Boolean],
      commissioned: Option[Boolean],
  ) derives CanEqual

  def emptySettings: SettingsPatch =
    SettingsPatch(
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      None,
    )
