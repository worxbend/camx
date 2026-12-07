package com.worxbend.camx.protocol

// Kyo's `Maybe`, `Json`, and `Chunk` are package-level names. A single-name import does not bring them.
import kyo.*
import kyo.schema.*

/** Parses a state body. Unknown keys are ignored. Defaults from protocol.md 3.4 live only here. */
object StateJson:
  def parse(body: String): Either[ProtocolError, DeviceState] =
    Json.decode[WireState](body) match
      case Result.Success(wire) => device(wire)
      case Result.Failure(_)    => Left(ProtocolError.NotAState)
      case Result.Panic(defect) => ProtocolError.bug(defect)

  private def device(wire: WireState): Either[ProtocolError, DeviceState] =
    if wire.axes.size != 2 then Left(ProtocolError.AxesLength(wire.axes.size))
    else
      for
        epoch   <- Epoch(wire.epoch)
        seq     <- Seq(wire.seq)
        presets <- presetList(wire.presets)
      yield assemble(wire, epoch, seq, presets)

  private def assemble(wire: WireState, epoch: Epoch, seq: Seq, presets: Presets): DeviceState =
    DeviceState(
      firmware = fallback(wire.firmware, ""),
      api = fallback(wire.api, 1),
      apiMinor = fallback(wire.apiMinor, 0),
      result = ResultCode.fromWire(fallback(wire.result, "ok")),
      epoch = epoch,
      seq = seq,
      isArmed = wire.armed,
      isReferenced = wire.referenced,
      isStopped = wire.stopped,
      isMoving = wire.moving,
      isJogging = fallback(wire.jogging, false),
      isQueued = fallback(wire.queued, false),
      fault = FaultCode.fromWire(fallback(wire.fault, "ok")),
      isCommissioned = fallback(wire.commissioned, false),
      isStorageOk = fallback(wire.storageOk, true),
      isSettingsDirty = fallback(wire.settingsDirty, false),
      etaSeconds = fallback(wire.eta, 0.0),
      motion = motion(wire.motion),
      axes = Axes(axis(wire.axes(0)), axis(wire.axes(1))),
      maxTickGapMicros = fallback(wire.maxTickGapUs, 0L),
      maxTickCostMicros = fallback(wire.maxTickCostUs, 0L),
      timingFaults = fallback(wire.timingFaults, 0L),
      lastPose = pose(wire.lastPose),
      presets = presets,
    )

  private def axis(wire: WireAxis): Axis =
    Axis(
      degrees = wire.degrees,
      target = fallback(wire.target, wire.degrees),
      steps = fallback(wire.steps, 0),
      velocity = fallback(wire.velocity, 0.0),
      accelNow = fallback(wire.accelNow, 0.0),
      motorSteps = fallback(wire.motorSteps, 0.0),
      reduction = fallback(wire.reduction, 0.0),
      minimum = wire.minimum,
      maximum = wire.maximum,
      speed = fallback(wire.speed, 0.0),
      acceleration = fallback(wire.acceleration, 0.0),
      jerk = fallback(wire.jerk, 0.0),
      inverted = fallback(wire.inverted, false),
    )

  private def motion(parsed: Maybe[WireMotion]): MotionScales =
    parsed match
      case Absent          =>
        MotionScales(1.0, 1.0, 1.0)
      case Present(scales) =>
        MotionScales(fallback(scales.speed, 1.0), fallback(scales.accel, 1.0), fallback(scales.jerk, 1.0))

  private def pose(parsed: Maybe[WirePose]): Pose =
    parsed match
      case Absent        =>
        Pose(isValid = false, pan = 0.0, tilt = 0.0)
      case Present(wire) =>
        Pose(fallback(wire.valid, false), fallback(wire.pan, 0.0), fallback(wire.tilt, 0.0))

  private def presetList(parsed: Maybe[Chunk[WirePreset]]): Either[ProtocolError, Presets] =
    parsed match
      case Absent           => Presets.from(Chunk.empty)
      case Present(presets) => Presets.from(presets.map(preset))

  private def preset(wire: WirePreset): Preset =
    Preset(fallback(wire.valid, false), fallback(wire.pan, 0.0), fallback(wire.tilt, 0.0), fallback(wire.name, ""))

  private def fallback[A](parsed: Maybe[A], default: A): A =
    parsed match
      case Present(found) => found
      case Absent         => default

  private final case class WireAxis(
      degrees: Double,
      target: Maybe[Double],
      steps: Maybe[Int],
      velocity: Maybe[Double],
      @rename("accel_now") accelNow: Maybe[Double],
      @rename("motor_steps") motorSteps: Maybe[Double],
      reduction: Maybe[Double],
      minimum: Double,
      maximum: Double,
      speed: Maybe[Double],
      acceleration: Maybe[Double],
      jerk: Maybe[Double],
      inverted: Maybe[Boolean],
  ) derives Schema,
        CanEqual

  private final case class WireMotion(speed: Maybe[Double], accel: Maybe[Double], jerk: Maybe[Double])
      derives Schema,
        CanEqual

  private final case class WirePose(valid: Maybe[Boolean], pan: Maybe[Double], tilt: Maybe[Double])
      derives Schema,
        CanEqual

  private final case class WirePreset(
      valid: Maybe[Boolean],
      pan: Maybe[Double],
      tilt: Maybe[Double],
      name: Maybe[String],
  ) derives Schema,
        CanEqual

  private final case class WireState(
      firmware: Maybe[String],
      api: Maybe[Int],
      @rename("api_minor") apiMinor: Maybe[Int],
      result: Maybe[String],
      epoch: Long,
      seq: Long,
      armed: Boolean,
      referenced: Boolean,
      stopped: Boolean,
      moving: Boolean,
      jogging: Maybe[Boolean],
      queued: Maybe[Boolean],
      fault: Maybe[String],
      commissioned: Maybe[Boolean],
      @rename("storage_ok") storageOk: Maybe[Boolean],
      @rename("settings_dirty") settingsDirty: Maybe[Boolean],
      eta: Maybe[Double],
      motion: Maybe[WireMotion],
      axes: Chunk[WireAxis],
      @rename("max_tick_gap_us") maxTickGapUs: Maybe[Long],
      @rename("max_tick_cost_us") maxTickCostUs: Maybe[Long],
      @rename("timing_faults") timingFaults: Maybe[Long],
      @rename("last_pose") lastPose: Maybe[WirePose],
      presets: Maybe[Chunk[WirePreset]],
  ) derives Schema,
        CanEqual
