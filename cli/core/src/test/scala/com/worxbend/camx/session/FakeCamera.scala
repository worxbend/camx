package com.worxbend.camx.session

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.util.matching.Regex

import com.worxbend.camx.protocol.Axes
import com.worxbend.camx.protocol.Axis
import com.worxbend.camx.protocol.DeviceState
import com.worxbend.camx.protocol.Epoch
import com.worxbend.camx.protocol.FaultCode
import com.worxbend.camx.protocol.MotionScales
import com.worxbend.camx.protocol.Pose
import com.worxbend.camx.protocol.Preset
import com.worxbend.camx.protocol.Presets
import com.worxbend.camx.protocol.Reply
import com.worxbend.camx.protocol.ResultCode

/** In-memory camera from protocol.md 13.5. No socket. Scripted replies are consumed by commands, not by GET. */
final class FakeCamera private (initial: FakeCamera.Memory):
  private val cell = AtomicReference(initial)

  def read(): Reply =
    alter { memory =>
      val logged = memory.copy(log = memory.log :+ "GET")
      if logged.unauthorized then (logged, Reply.Unauthorized)
      else (logged, Reply.State(200, render(logged, ResultCode.Ok)))
    }

  def submit(body: String): Reply =
    alter { memory =>
      val logged = memory.copy(log = memory.log :+ body)
      if logged.unauthorized then (logged, Reply.Unauthorized)
      else
        logged.scripts match
          case reply :: rest => (logged.copy(scripts = rest), reply)
          case Nil           => handle(logged, body)
    }

  def state(result: ResultCode): DeviceState =
    render(cell.get, result)

  def log: Vector[String] =
    cell.get.log

  def commands(op: String): Vector[String] =
    log.filter(line => FakeCamera.opOf(line).contains(op))

  def latencyMillis: Long =
    cell.get.latencyMillis

  def setLatency(millis: Long): Unit =
    alter(memory => (memory.copy(latencyMillis = millis), ()))

  def script(reply: Reply): Unit =
    alter(memory => (memory.copy(scripts = memory.scripts :+ reply), ()))

  def clearLog(): Unit =
    alter(memory => (memory.copy(log = Vector.empty), ()))

  def expireJogLease(): Unit =
    alter(memory => (memory.copy(jogPan = 0.0, jogTilt = 0.0, moving = true), ()))

  def setMoving(moving: Boolean): Unit =
    alter(memory => (memory.copy(moving = moving), ()))

  def bumpSeq(delta: Long): Unit =
    alter { memory =>
      (memory.copy(seq = memory.seq + delta), ())
    }

  def setSeq(seq: Long): Unit =
    alter(memory => (memory.copy(seq = seq), ()))

  def isStopped: Boolean =
    cell.get.stopped

  def epoch: Long =
    cell.get.epoch

  def seq: Long =
    cell.get.seq

  @tailrec
  private def alter[A](f: FakeCamera.Memory => (FakeCamera.Memory, A)): A =
    val current        = cell.get
    val (next, result) = f(current)
    if cell.compareAndSet(current, next) then result else alter(f)

  private def handle(memory: FakeCamera.Memory, body: String): (FakeCamera.Memory, Reply) =
    FakeCamera.opOf(body) match
      case None         => (memory, Reply.Failed("unreadable command"))
      case Some("stop") => stop(memory)
      case Some(op)     => command(memory, op, body)

  private def stop(memory: FakeCamera.Memory): (FakeCamera.Memory, Reply) =
    rotate(memory) match
      case None        => (memory, Reply.Failed("epoch exhausted"))
      case Some(epoch) =>
        val next = memory.copy(stopped = true, epoch = epoch, seq = 0L, jogPan = 0.0, jogTilt = 0.0, moving = false)
        (next, Reply.State(200, render(next, ResultCode.Ok)))

  private def command(memory: FakeCamera.Memory, op: String, body: String): (FakeCamera.Memory, Reply) =
    parsed(body) match
      case None => (memory, Reply.Failed("unreadable command"))
      case Some(wire) if wire.epoch != memory.epoch || wire.seq <= memory.seq =>
        (memory, Reply.State(409, render(memory, ResultCode.Stale)))
      case Some(wire)                                                         =>
        val consumed = memory.copy(seq = wire.seq)
        applyOp(consumed, op, wire)

  private def applyOp(memory: FakeCamera.Memory, op: String, wire: FakeCamera.Wire): (FakeCamera.Memory, Reply) =
    op match
      case "arm"       =>
        if !memory.referenced || memory.stopped then
          (memory, Reply.State(409, render(memory, ResultCode.NotReferenced)))
        else
          val next = memory.copy(armed = true)
          (next, Reply.State(200, render(next, ResultCode.Ok)))
      case "disarm"    => disarm(memory)
      case "heartbeat" => (memory, Reply.State(200, render(memory, ResultCode.Ok)))
      case "jog"       => jog(memory, wire)
      case "reference" =>
        val next = memory.copy(referenced = true, stopped = false)
        (next, Reply.State(200, render(next, ResultCode.Ok)))
      case _           => (memory, Reply.State(200, render(memory, ResultCode.Ok)))

  private def disarm(memory: FakeCamera.Memory): (FakeCamera.Memory, Reply) =
    rotate(memory) match
      case None        => (memory, Reply.Failed("epoch exhausted"))
      case Some(epoch) =>
        val next = memory.copy(armed = false, referenced = false, epoch = epoch, seq = 0L, jogPan = 0.0, jogTilt = 0.0)
        (next, Reply.State(200, render(next, ResultCode.Ok)))

  private def jog(memory: FakeCamera.Memory, wire: FakeCamera.Wire): (FakeCamera.Memory, Reply) =
    if !memory.armed then (memory, Reply.State(409, render(memory, ResultCode.NotArmed)))
    else
      val next = memory.copy(jogPan = wire.pan, jogTilt = wire.tilt)
      (next, Reply.State(200, render(next, ResultCode.Ok)))

  private def rotate(memory: FakeCamera.Memory): Option[Long] =
    if memory.epoch >= Epoch.Max then None else Some(memory.epoch + 1L)

  private def parsed(body: String): Option[FakeCamera.Wire] =
    for
      epoch <- FakeCamera.longField(FakeCamera.EpochField, body)
      seq   <- FakeCamera.longField(FakeCamera.SeqField, body)
      if epoch >= Epoch.Min && epoch <= Epoch.Max && seq >= 0L && seq <= com.worxbend.camx.protocol.Seq.Max
    yield FakeCamera.Wire(
      epoch,
      seq,
      FakeCamera.doubleField(FakeCamera.PanField, body),
      FakeCamera.doubleField(FakeCamera.TiltField, body),
    )

  private def render(memory: FakeCamera.Memory, result: ResultCode): DeviceState =
    val epoch = Epoch(memory.epoch).fold(error => sys.error(error.toString), identity)
    val seq   = com.worxbend.camx.protocol.Seq(memory.seq).fold(error => sys.error(error.toString), identity)
    DeviceState(
      firmware = "camx-test",
      api = 1,
      apiMinor = 0,
      result = result,
      epoch = epoch,
      seq = seq,
      isArmed = memory.armed,
      isReferenced = memory.referenced,
      isStopped = memory.stopped,
      isMoving = memory.moving,
      isJogging = memory.jogPan != 0.0 || memory.jogTilt != 0.0,
      isQueued = false,
      fault = FaultCode.Ok,
      isCommissioned = true,
      isStorageOk = true,
      isSettingsDirty = false,
      etaSeconds = 0.0,
      motion = MotionScales(1.0, 1.0, 1.0),
      axes = Axes(FakeCamera.panAxis, FakeCamera.tiltAxis),
      maxTickGapMicros = 0L,
      maxTickCostMicros = 0L,
      timingFaults = 0L,
      lastPose = Pose(isValid = false, pan = 0.0, tilt = 0.0),
      presets = FakeCamera.emptyPresets,
    )

end FakeCamera

object FakeCamera:
  private val OpField    = """"op"\s*:\s*"([^"]+)"""".r
  private val EpochField = """"epoch"\s*:\s*(\d+)""".r
  private val SeqField   = """"seq"\s*:\s*(\d+)""".r
  private val PanField   = """"pan"\s*:\s*(-?\d+(?:\.\d+)?)""".r
  private val TiltField  = """"tilt"\s*:\s*(-?\d+(?:\.\d+)?)""".r

  def standard(): FakeCamera =
    at(1000L, 0L)

  def at(epoch: Long, seq: Long): FakeCamera =
    create(epoch, seq, armed = false, referenced = true, stopped = false, moving = false, unauthorized = false)

  def alreadyArmed(seq: Long): FakeCamera =
    create(1000L, seq, armed = true, referenced = true, stopped = false, moving = false, unauthorized = false)

  def unreferenced(): FakeCamera =
    create(1000L, 0L, armed = false, referenced = false, stopped = false, moving = false, unauthorized = false)

  def wrongToken(): FakeCamera =
    create(1000L, 0L, armed = false, referenced = true, stopped = false, moving = false, unauthorized = true)

  private[session] final case class Memory(
      epoch: Long,
      seq: Long,
      armed: Boolean,
      referenced: Boolean,
      stopped: Boolean,
      moving: Boolean,
      unauthorized: Boolean,
      jogPan: Double,
      jogTilt: Double,
      latencyMillis: Long,
      log: Vector[String],
      scripts: List[Reply],
  ) derives CanEqual

  private final case class Wire(epoch: Long, seq: Long, pan: Double, tilt: Double) derives CanEqual

  private def create(
      epoch: Long,
      seq: Long,
      armed: Boolean,
      referenced: Boolean,
      stopped: Boolean,
      moving: Boolean,
      unauthorized: Boolean,
  ): FakeCamera =
    new FakeCamera(
      Memory(
        epoch,
        seq,
        armed,
        referenced,
        stopped,
        moving,
        unauthorized,
        jogPan = 0.0,
        jogTilt = 0.0,
        latencyMillis = 0L,
        log = Vector.empty,
        scripts = Nil,
      )
    )

  private def opOf(line: String): Option[String] =
    if line == "GET" then Some("GET")
    else OpField.findFirstMatchIn(line).map(_.group(1))

  private def longField(pattern: Regex, body: String): Option[Long] =
    pattern.findFirstMatchIn(body).map(_.group(1).toLong)

  private def doubleField(pattern: Regex, body: String): Double =
    pattern.findFirstMatchIn(body).map(_.group(1).toDouble).getOrElse(0.0)

  private val panAxis  = axis(-170.0, 170.0)
  private val tiltAxis = axis(-30.0, 50.0)

  private def axis(minimum: Double, maximum: Double): Axis =
    Axis(0.0, 0.0, 0, 0.0, 0.0, 0.0, 1.0, minimum, maximum, 0.0, 0.0, 0.0, inverted = false)

  private val emptySlot = Preset(isValid = false, pan = 0.0, tilt = 0.0, name = "")

  private val emptyPresets =
    Presets(emptySlot, emptySlot, emptySlot, emptySlot, emptySlot, emptySlot, emptySlot, emptySlot)
