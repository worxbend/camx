package com.worxbend.camx.tui

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters.*

import com.worxbend.camx.protocol.Axes
import com.worxbend.camx.protocol.Axis
import com.worxbend.camx.protocol.Command
import com.worxbend.camx.protocol.DeviceState
import com.worxbend.camx.protocol.Epoch
import com.worxbend.camx.protocol.FaultCode
import com.worxbend.camx.protocol.JogComponent
import com.worxbend.camx.protocol.JogVector
import com.worxbend.camx.protocol.Messages
import com.worxbend.camx.protocol.MotionScales
import com.worxbend.camx.protocol.Pose
import com.worxbend.camx.protocol.Preset
import com.worxbend.camx.protocol.Presets
import com.worxbend.camx.protocol.ResultCode
import com.worxbend.camx.protocol.Seq as CamxSeq
import com.worxbend.camx.protocol.WhenBusy
import com.worxbend.camx.session.CamxSession
import com.worxbend.camx.session.Link
import com.worxbend.camx.session.Notice
import com.worxbend.camx.session.SessionState
import com.worxbend.camx.session.SessionTiming

import kyo.Async
import kyo.Duration
import kyo.Scope
import kyo.Sync
import kyo.`<`

import io.worxbend.tui.core.Size
import io.worxbend.tui.testsupport.Pilot

import munit.FunSuite

/** Headless pilot against a fake session. No TTY and no real camera. */
final class CamxTuiTest extends FunSuite:

  test("the runner tick is set and shorter than the repeat grace"):
    val app = new CamxTui(new FakeSession(SendPace.Immediate), Host, () => 0L, Keys.ReleaseReports.Absent)
    app.config.tickRate match
      case Some(rate) =>
        assert(rate.toNanos < Keys.AfterRepeatNanos)
        assertEquals(rate.toNanos, SessionTiming.default.tick.toNanos)
      case None       =>
        fail("tick rate is unset")

  test("layout shows the header, axes, speed, presets, hold-to-jog, STOP, and auto-stop"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Absent) { (session, pilot, _) =>
      session.publish(online(camera(12.5, -4.0), None))
      use(pilot.waitUntil("degrees")(pilot.screenText.contains("12.5°")))
      val screen = pilot.screenText
      assert(screen.contains("camx"))
      assert(screen.contains(Host))
      assert(screen.contains("STOP"))
      assert(screen.contains(Keys.HoldToJog))
      assert(screen.contains(Keys.AutoStop))
      assert(screen.contains("Pan"))
      assert(screen.contains("Tilt"))
      assert(screen.contains("speed 0.50"))
      assert(screen.contains("presets"))
      assert(screen.contains("-4.0°"))
      quit(pilot)
    }

  test("auto-stop stays hidden when the terminal reports releases"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Reported) { (_, pilot, _) =>
      use(pilot.waitForIdle())
      assert(!pilot.screenText.contains(Keys.AutoStop))
      quit(pilot)
    }

  test("a refused arm's friendly sentence is on screen"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Reported) { (session, pilot, _) =>
      val sentence = Messages.friendlyResult(ResultCode.NotArmed)
      session.publish(online(camera(0.0, 0.0), Some(Notice(4L, sentence))))
      use(pilot.waitUntil("not armed")(pilot.screenText.contains(sentence)))
      quit(pilot)
    }

  test("mode words are offline, online, armed, stopped, and fault"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Reported) { (session, pilot, _) =>
      use(pilot.waitUntil("offline")(pilot.screenText.contains("offline")))
      session.publish(online(camera(1.0, 2.0), None))
      use(pilot.waitUntil("online")(shown(pilot, "online")))
      assert(!pilot.screenText.contains("offline"))
      session.publish(online(camera(1.0, 2.0).copy(isArmed = true), None))
      use(pilot.waitUntil("armed")(shown(pilot, "armed")))
      session.publish(online(camera(1.0, 2.0).copy(isStopped = true), None))
      use(pilot.waitUntil("stopped")(shown(pilot, "stopped")))
      session.publish(online(camera(1.0, 2.0).copy(fault = FaultCode.TimingFault), None))
      use(pilot.waitUntil("fault")(shown(pilot, "fault")))
      quit(pilot)
    }

  test("press then release ends at zero when the command channel is full"):
    withPilot(SendPace.Parked, Keys.ReleaseReports.Absent) { (session, pilot, _) =>
      use(pilot.waitForIdle().press("a").waitForIdle())
      use(pilot.waitUntil("arm in flight")(session.commandCount >= 1))
      (1 to 4).foreach { _ =>
        if !pilot.screenText.contains(CommandSink.NotSent) then use(pilot.press("a").waitForIdle())
      }
      assert(pilot.screenText.contains(CommandSink.NotSent))
      use(pilot.press("right").waitForIdle().release("right").waitForIdle())
      val log = session.jogLog
      assert(log.sizeIs > 1)
      assert(!log.head.isZero)
      assert(log.last.isZero)
      assertEquals(session.stopRequests, 0)
      assertEquals(session.stops, 0)
      assertEquals(session.backgrounds, 0)
      quit(pilot)
    }

  test("left and right cancel"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Absent) { (session, pilot, _) =>
      use(pilot.waitForIdle().press("left").waitForIdle().press("right").waitForIdle())
      assertEquals(session.jogLog, Vector(jog(-0.5, 0.0), JogVector.Zero))
      quit(pilot)
    }

  test("up and down cancel"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Absent) { (session, pilot, _) =>
      use(pilot.waitForIdle().press("up").waitForIdle().press("down").waitForIdle())
      assertEquals(session.jogLog, Vector(jog(0.0, 0.5), JogVector.Zero))
      quit(pilot)
    }

  test("a release is not applied before its press"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Absent) { (session, pilot, _) =>
      use(pilot.waitForIdle().release("right").waitForIdle())
      assert(session.jogLog.isEmpty)
      use(pilot.press("right").waitForIdle().release("right").waitForIdle())
      assertEquals(session.jogLog, Vector(jog(0.5, 0.0), JogVector.Zero))
      quit(pilot)
    }

  test("no key-up by 600ms calls setJog zero and does not stop"):
    withPilot(SendPace.Parked, Keys.ReleaseReports.Absent) { (session, pilot, nanos) =>
      nanos.set(0L)
      use(pilot.waitForIdle().press("right").waitForIdle())
      val heldVector = session.jogLog.last
      nanos.set(Keys.BeforeRepeatNanos)
      use(pilot.tick().waitForIdle())
      assertEquals(session.jogLog.last, heldVector)
      nanos.set(Keys.BeforeRepeatNanos + 1L)
      use(pilot.tick().waitForIdle())
      assertEquals(session.jogLog.last, JogVector.Zero)
      assertEquals(session.stopRequests, 0)
      assertEquals(session.stops, 0)
      assertEquals(session.backgrounds, 0)
      quit(pilot)
    }

  test("a repeat shortens the deadman to 150ms"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Absent) { (session, pilot, nanos) =>
      nanos.set(0L)
      use(pilot.waitForIdle().press("right").waitForIdle())
      nanos.set(100_000_000L)
      use(pilot.press("right").waitForIdle())
      val heldVector = session.jogLog.last
      nanos.set(100_000_000L + Keys.AfterRepeatNanos)
      use(pilot.tick().waitForIdle())
      assertEquals(session.jogLog.last, heldVector)
      nanos.set(100_000_000L + Keys.AfterRepeatNanos + 1L)
      use(pilot.tick().waitForIdle())
      assertEquals(session.jogLog.last, JogVector.Zero)
      assertEquals(session.stopRequests, 0)
      assertEquals(session.stops, 0)
      quit(pilot)
    }

  test("space and esc call requestStop and do not wait on HTTP"):
    withPilot(SendPace.Parked, Keys.ReleaseReports.Absent) { (session, pilot, _) =>
      use(pilot.waitForIdle().press("space").waitForIdle())
      assertEquals(session.stopRequests, 1)
      use(pilot.press("esc").waitForIdle())
      assertEquals(session.stopRequests, 2)
      assertEquals(session.stops, 0)
      assertEquals(session.backgrounds, 0)
      assertEquals(session.commandCount, 0)
      quit(pilot)
    }

  test("q quits with no HTTP and onStop does not call onBackground"):
    withPilot(SendPace.Parked, Keys.ReleaseReports.Absent) { (session, pilot, _) =>
      use(pilot.waitForIdle().press("q"))
      assert(pilot.awaitTermination())
      assertEquals(session.stopRequests, 0)
      assertEquals(session.stops, 0)
      assertEquals(session.backgrounds, 0)
      assertEquals(session.commandCount, 0)
    }

  test("arm, disarm, center, reference, preset move, and preset save keep their bodies"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Absent) { (session, pilot, _) =>
      session.publish(online(camera(12.5, -4.0), None))
      use(pilot.waitUntil("degrees")(pilot.screenText.contains("12.5°")))
      pressCommand(pilot, session, "a", 1)
      pressCommand(pilot, session, "d", 2)
      pressCommand(pilot, session, "c", 3)
      pressCommand(pilot, session, "r", 4)
      pressCommand(pilot, session, "1", 5)
      use(pilot.press("s").waitForIdle())
      pressCommand(pilot, session, "2", 6)
      val log = session.commandLog
      assertEquals(log.map(_.op), Vector("arm", "disarm", "center", "reference", "preset_move", "preset_save"))
      assertCenter(log)
      assertReference(log)
      assertMove(log)
      assertSave(log)
      quit(pilot)
    }

  test("reference with no pose does not send angles"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Absent) { (session, pilot, _) =>
      use(pilot.waitUntil("polled")(session.snapshotCount >= 1))
      val seen = session.snapshotCount
      use(pilot.press("r").waitForIdle())
      use(pilot.waitUntil("no pose")(pilot.screenText.contains(Keys.NoPose)))
      use(pilot.waitUntil("next poll")(session.snapshotCount > seen))
      assertEquals(session.commandCount, 0)
      quit(pilot)
    }

  test("help overlay toggles"):
    withPilot(SendPace.Immediate, Keys.ReleaseReports.Reported) { (_, pilot, _) =>
      use(pilot.waitForIdle().press("?").waitForIdle())
      assert(pilot.screenText.contains("camx keys"))
      use(pilot.press("?").waitForIdle())
      assert(!pilot.screenText.contains("camx keys"))
      quit(pilot)
    }

  private def withPilot(pace: SendPace, releases: Keys.ReleaseReports)(
      body: (FakeSession, Pilot, AtomicLong) => Unit
  ): Unit =
    val session = new FakeSession(pace)
    val nanos   = new AtomicLong(0L)
    val app     = new CamxTui(session, Host, () => nanos.get(), releases)
    Pilot.using(Screen)(backend => app.runWith(backend)) { pilot =>
      body(session, pilot, nanos)
    }

  private def pressCommand(pilot: Pilot, session: FakeSession, key: String, count: Int): Unit =
    use(pilot.press(key).waitForIdle())
    use(pilot.waitUntil(s"$key recorded")(session.commandCount >= count))

  private def quit(pilot: Pilot): Unit =
    use(pilot.press("q"))
    assert(pilot.awaitTermination())

  private def use(pilot: Pilot): Unit =
    val _ = pilot

  private def shown(pilot: Pilot, word: String): Boolean =
    pilot.screenText.contains(word)

  private def assertCenter(log: Vector[Command]): Unit =
    findOp(log, "center") match
      case Command.Center(_, _, modifiers) =>
        assertSpeedAbsent(modifiers)
        assertEquals(modifiers.whenBusy, WhenBusy.Refuse)
      case other                           => fail(other.op)

  private def assertReference(log: Vector[Command]): Unit =
    findOp(log, "reference") match
      case Command.Reference(_, _, angles) =>
        assertEquals(angles.pan, 12.5)
        assertEquals(angles.tilt, -4.0)
      case other                           => fail(other.op)

  private def assertMove(log: Vector[Command]): Unit =
    findOp(log, "preset_move") match
      case Command.PresetMove(_, _, slot, modifiers) =>
        assertEquals(slot.toInt, 1)
        assertSpeedAbsent(modifiers)
        assertEquals(modifiers.whenBusy, WhenBusy.Refuse)
      case other                                     => fail(other.op)

  private def assertSave(log: Vector[Command]): Unit =
    findOp(log, "preset_save") match
      case Command.PresetSave(_, _, slot, name) =>
        assertEquals(slot.toInt, 2)
        name match
          case None    => ()
          case Some(_) => fail("preset save has a name")
      case other                                => fail(other.op)

  private def assertSpeedAbsent(modifiers: Command.Modifiers): Unit =
    modifiers.speed match
      case None    => ()
      case Some(_) => fail("command has a speed")

  private def findOp(log: Vector[Command], op: String): Command =
    log.find(_.op == op).getOrElse(fail(s"missing $op"))

  private def jog(pan: Double, tilt: Double): JogVector =
    JogVector(component(pan), component(tilt))

  private def component(raw: Double): JogComponent =
    JogComponent(raw).fold(error => fail(error.toString), identity)

  private def online(device: DeviceState, notice: Option[Notice]): SessionState =
    SessionState(Link.Online, Some(device), false, false, None, notice)

  private def camera(panDegrees: Double, tiltDegrees: Double): DeviceState =
    DeviceState(
      firmware = "camx-test",
      api = 1,
      apiMinor = 0,
      result = ResultCode.Ok,
      epoch = EpochStamp,
      seq = SeqStamp,
      isArmed = false,
      isReferenced = true,
      isStopped = false,
      isMoving = false,
      isJogging = false,
      isQueued = false,
      fault = FaultCode.Ok,
      isCommissioned = true,
      isStorageOk = true,
      isSettingsDirty = false,
      etaSeconds = 0.0,
      motion = MotionScales(0.5, 1.0, 1.0),
      axes = Axes(axis(panDegrees, -170.0, 170.0), axis(tiltDegrees, -30.0, 50.0)),
      maxTickGapMicros = 0L,
      maxTickCostMicros = 0L,
      timingFaults = 0L,
      lastPose = Pose(isValid = true, pan = panDegrees, tilt = tiltDegrees),
      presets = EmptyPresets,
    )

  private def axis(degrees: Double, minimum: Double, maximum: Double): Axis =
    Axis(degrees, degrees, 0, 0.0, 0.0, 0.0, 1.0, minimum, maximum, 0.0, 0.0, 0.0, inverted = false)

  private val Host   = "127.0.0.1"
  private val Screen = Size(100, 30)

  private val EpochStamp: Epoch =
    Epoch(Epoch.Min).fold(error => sys.error(error.toString), identity)

  private val SeqStamp: CamxSeq =
    CamxSeq(1L).fold(error => sys.error(error.toString), identity)

  private val EmptySlot = Preset(isValid = false, pan = 0.0, tilt = 0.0, name = "")

  private val EmptyPresets =
    Presets(EmptySlot, EmptySlot, EmptySlot, EmptySlot, EmptySlot, EmptySlot, EmptySlot, EmptySlot)

private enum SendPace derives CanEqual:
  case Immediate
  case Parked

private final class FakeSession(pace: SendPace) extends CamxSession:
  private val state           = new AtomicReference(SessionState(Link.Connecting, None, false, false, None, None))
  private val jogs            = new ConcurrentLinkedQueue[JogVector]()
  private val commands        = new ConcurrentLinkedQueue[Command]()
  private val sends           = new AtomicInteger(0)
  private val snapshots       = new AtomicInteger(0)
  private val stopsAsked      = new AtomicInteger(0)
  private val stopCalls       = new AtomicInteger(0)
  private val backgroundCalls = new AtomicInteger(0)
  private val Park            = Duration.fromJava(java.time.Duration.ofHours(1))

  def publish(next: SessionState): Unit =
    state.set(next)

  def jogLog: Vector[JogVector] =
    copyQueue(jogs)

  def commandLog: Vector[Command] =
    copyQueue(commands)

  def commandCount: Int =
    sends.get()

  def snapshotCount: Int =
    snapshots.get()

  def stopRequests: Int =
    stopsAsked.get()

  def stops: Int =
    stopCalls.get()

  def backgrounds: Int =
    backgroundCalls.get()

  override def backgroundStopDue: Boolean < Sync =
    false

  override def snapshot: SessionState < Sync =
    Sync.defer {
      val _ = snapshots.incrementAndGet()
      state.get()
    }

  override def setJog(vector: JogVector): Unit < Sync =
    Sync.defer {
      val _ = jogs.add(vector)
    }

  override def requestStop(): Unit < Sync =
    Sync.defer {
      val _ = stopsAsked.incrementAndGet()
    }

  override def send(command: Command): Boolean < Async =
    record(command).flatMap { (accepted: Boolean) =>
      pace match
        case SendPace.Immediate => accepted
        case SendPace.Parked    => Async.sleep(Park).map { (_: Unit) => accepted }
    }

  override def stop(): Unit < Async =
    Sync
      .defer {
        val _ = stopCalls.incrementAndGet()
      }
      .flatMap { (_: Unit) => Async.sleep(Park) }

  override def onBackground(): Unit < Async =
    Sync
      .defer {
        val _ = backgroundCalls.incrementAndGet()
      }
      .flatMap { (_: Unit) => Async.sleep(Park) }

  override def start(): Unit < (Async & Scope) =
    ()

  override def close(): Unit < Sync =
    ()

  private def record(command: Command): Boolean < Sync =
    Sync.defer {
      val _ = commands.add(command)
      val _ = sends.incrementAndGet()
      true
    }

  private def copyQueue[A](queue: ConcurrentLinkedQueue[A]): Vector[A] =
    queue.asScala.toVector
