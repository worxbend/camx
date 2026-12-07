package com.worxbend.camx.session

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec

import com.worxbend.camx.protocol.Command
import com.worxbend.camx.protocol.Epoch
import com.worxbend.camx.protocol.JogComponent
import com.worxbend.camx.protocol.JogVector
import com.worxbend.camx.protocol.Messages
import com.worxbend.camx.protocol.Reply
import com.worxbend.camx.protocol.Seq as CamxSeq

import kyo.Async
import kyo.Duration
import kyo.KyoApp
import kyo.Latch
import kyo.Result
import kyo.Scope
import kyo.Sync
import kyo.`<`

/** Applies [[SessionStep]] to a [[FakeCamera]] on a clock that starts at the epoch. Latency is applied when `now`
  * reaches it.
  */
final class SessionHarness(val camera: FakeCamera, timing: SessionTiming):
  private val tickMillis = timing.tick.toMillis
  private val state      = AtomicReference(SessionHarness.World(Instant.EPOCH, SessionModel.initial, None, None))

  def now: Instant = state.get.now

  def snapshot: SessionState = state.get.model.project

  def start(): Unit =
    update { world =>
      if world.model.running then world
      else world.copy(model = SessionStep.begin(world.model), wakeAt = Some(world.now))
    }

  def step(): Unit =
    advance(now)

  def advanceMillis(millis: Long): Unit =
    advance(now.plusMillis(millis))

  def advance(deadline: Instant): Unit =
    pump(deadline)

  def setJog(vector: JogVector): Unit =
    update(world => world.copy(model = JogPolicy.replaceJog(world.model, vector, world.now)))

  def send(command: Command): Boolean =
    command match
      case Command.Stop | Command.Heartbeat(_, _) => sys.error(s"send(${command.op})")
      case other                                  => deliverUser(other)

  def stop(): Unit =
    update { world =>
      if world.model.stopInFlight then world
      else
        val prepared = SessionStep.prepareStop(world.model)
        val reply    = camera.submit(SessionStep.StopBody)
        val finished = SessionStep.finishStop(prepared, reply, prepared.stopGeneration, world.now)
        world.copy(model = finished)
    }

  def onBackground(): Unit =
    if SessionStep.backgroundStop(state.get.model) then stop()
    close()

  def close(): Unit =
    update(world => world.copy(model = SessionStep.close(world.model), wakeAt = None, inflight = None))

  @tailrec
  private def pump(deadline: Instant): Unit =
    val world = state.get
    if !world.model.running || world.model.link == Link.Unauthorized then
      state.set(world.copy(now = notBefore(world.now, deadline), wakeAt = None))
    else
      world.inflight match
        case Some(flight) if !flight.readyAt.isAfter(deadline) =>
          state.set(applyFlight(world, flight))
          pump(deadline)
        case Some(_)                                           =>
          state.set(world.copy(now = deadline))
        case None                                              =>
          world.wakeAt match
            case Some(at) if !at.isAfter(deadline) =>
              state.set(runStep(world.copy(now = at)))
              pump(deadline)
            case _                                 =>
              state.set(world.copy(now = notBefore(world.now, deadline)))

  private def deliverUser(command: Command): Boolean =
    drain()
    if !ensureFresh() then false
    else
      update(world => world.copy(model = SessionStep.withPending(world.model, command.op)))
      val accepted = post(command)
      update(world => world.copy(model = SessionStep.clearPending(world.model)))
      armWake()
      accepted

  private def ensureFresh(): Boolean =
    val model = state.get.model
    if model.link == Link.Unauthorized then false
    else if SessionStep.usable(model) then true
    else
      state.set(deliver(launchRead(state.get)))
      drain()
      val after = state.get.model
      if after.link == Link.Unauthorized then false
      else if SessionStep.usable(after) then true
      else
        update(world => world.copy(model = SessionStep.notice(world.model, Messages.Offline)))
        false

  private def post(command: Command): Boolean =
    val world = state.get
    SessionStep.plan(world.model, command, world.now) match
      case Left(reason)                                                 => sys.error(reason)
      case Right(Mutation.Skip(next))                                   =>
        state.set(world.copy(model = next))
        false
      case Right(Mutation.Post(body, stamped, sentAt, generation, seq)) =>
        val reply  = camera.submit(body)
        val armed  = world.model.copy(lastSentSeq = Some(seq))
        val flight = SessionHarness.Inflight(
          sentAt.plusMillis(camera.latencyMillis),
          reply,
          SessionHarness.Exchange.Post(stamped, sentAt, generation),
        )
        state.set(deliver(world.copy(model = armed, wakeAt = None, inflight = Some(flight))))
        drain()
        SessionStep.wasAccepted(state.get.model, reply, generation)

  private def runStep(world: SessionHarness.World): SessionHarness.World =
    if !world.model.running || world.model.link == Link.Unauthorized then world.copy(wakeAt = None)
    else
      SessionStep.decide(world.model, timing, world.now) match
        case LoopAct.Hold            => world.copy(wakeAt = Some(plusTick(world.now)))
        case LoopAct.Refresh         => deliver(launchRead(world))
        case LoopAct.SendJog(vector) =>
          deliver(launchPost(world, Command.Jog(SessionHarness.epoch1, SessionHarness.seq1, vector)))
        case LoopAct.SendHeartbeat   =>
          deliver(launchPost(world, Command.Heartbeat(SessionHarness.epoch1, SessionHarness.seq1)))

  private def launchRead(world: SessionHarness.World): SessionHarness.World =
    val marked = SessionStep.markRead(world.model, world.now)
    val reply  = camera.read()
    val flight = SessionHarness.Inflight(
      world.now.plusMillis(camera.latencyMillis),
      reply,
      SessionHarness.Exchange.Read(marked.stopGeneration),
    )
    world.copy(model = marked, wakeAt = None, inflight = Some(flight))

  private def launchPost(world: SessionHarness.World, command: Command): SessionHarness.World =
    SessionStep.plan(world.model, command, world.now) match
      case Left(reason)                                                 => sys.error(reason)
      case Right(Mutation.Skip(next))                                   =>
        world.copy(model = next, wakeAt = Some(plusTick(world.now)), inflight = None)
      case Right(Mutation.Post(body, stamped, sentAt, generation, seq)) =>
        val reply  = camera.submit(body)
        val flight = SessionHarness.Inflight(
          sentAt.plusMillis(camera.latencyMillis),
          reply,
          SessionHarness.Exchange.Post(stamped, sentAt, generation),
        )
        world.copy(model = world.model.copy(lastSentSeq = Some(seq)), wakeAt = None, inflight = Some(flight))

  private def deliver(world: SessionHarness.World): SessionHarness.World =
    world.inflight match
      case Some(flight) if !flight.readyAt.isAfter(world.now) => applyFlight(world, flight)
      case _                                                  => world

  private def applyFlight(world: SessionHarness.World, flight: SessionHarness.Inflight): SessionHarness.World =
    val at    = flight.readyAt
    val model = flight.exchange match
      case SessionHarness.Exchange.Read(generation)                  =>
        SessionStep.finishRead(world.model, flight.reply, at, generation)
      case SessionHarness.Exchange.Post(command, sentAt, generation) =>
        SessionStep.finishPost(world.model, flight.reply, Posted(command, sentAt, generation), at)
    world.copy(now = at, model = model, wakeAt = Some(plusTick(at)), inflight = None)

  @tailrec
  private def drain(): Unit =
    state.get.inflight match
      case None         => ()
      case Some(flight) =>
        state.set(applyFlight(state.get, flight))
        drain()

  private def armWake(): Unit =
    update { world =>
      if world.inflight.nonEmpty || !world.model.running || world.model.link == Link.Unauthorized then world
      else world.copy(wakeAt = Some(plusTick(world.now)))
    }

  private def plusTick(at: Instant): Instant =
    at.plusMillis(tickMillis)

  private def notBefore(at: Instant, deadline: Instant): Instant =
    if at.isAfter(deadline) then at else deadline

  private def update(f: SessionHarness.World => SessionHarness.World): Unit =
    val _ = state.updateAndGet(current => f(current))

end SessionHarness

object SessionHarness:
  def apply(camera: FakeCamera): SessionHarness =
    new SessionHarness(camera, SessionTiming.default)

  def epoch(raw: Long): Epoch =
    Epoch(raw).fold(error => sys.error(error.toString), identity)

  def seq(raw: Long): CamxSeq =
    CamxSeq(raw).fold(error => sys.error(error.toString), identity)

  def jog(pan: Double, tilt: Double): JogVector =
    JogVector(component(pan), component(tilt))

  def run[A](effect: A < (Async & Scope)): A =
    import kyo.AllowUnsafe.embrace.danger
    KyoApp.Unsafe.runAndBlock(Duration.fromJava(java.time.Duration.ofSeconds(30)))(effect) match
      case Result.Success(value) => value
      case Result.Failure(error) => sys.error(error.getClass.getName)
      case Result.Panic(defect)  => sys.error(defect.getClass.getName)

  private[session] val epoch1: Epoch = epoch(Epoch.Min)
  private[session] val seq1: CamxSeq = seq(1L)

  private def component(raw: Double): JogComponent =
    JogComponent(raw).fold(error => sys.error(error.toString), identity)

  private[session] final case class World(
      now: Instant,
      model: SessionModel,
      wakeAt: Option[Instant],
      inflight: Option[Inflight],
  )

  private[session] final case class Inflight(readyAt: Instant, reply: Reply, exchange: Exchange)

  private[session] enum Exchange:
    case Read(generation: Long)
    case Post(command: Command, sentAt: Instant, generation: Long)

end SessionHarness

/** Blocks one non-STOP exchange on a latch. STOP is never blocked. */
private[session] final class ExchangeGate(
    val transport: Transport,
    val entered: Latch,
    val unblock: Latch,
    val held: Latch,
    val resume: Latch,
    phase: java.util.concurrent.atomic.AtomicInteger,
):
  /** The next non-STOP exchange waits. A pass-through gate uses this after the session is armed. */
  def armTrap(): Unit =
    phase.set(ExchangeGate.Trap)

private[session] object ExchangeGate:
  private val Trap     = 1
  private val HoldRead = 2
  private val Open     = 0

  def trapExchange(camera: FakeCamera): ExchangeGate < Sync =
    open(camera, StopHook.Leave, afterTrap = Open, firstPhase = Trap)

  def trapExchangeThenHoldRead(camera: FakeCamera): ExchangeGate < Sync =
    open(camera, StopHook.Leave, afterTrap = HoldRead, firstPhase = Trap)

  def releaseWhenStop(camera: FakeCamera): ExchangeGate < Sync =
    open(camera, StopHook.ReleaseBlocked, afterTrap = Open, firstPhase = Trap)

  /** Lets the first reads through, then [[ExchangeGate.armTrap]] blocks one command. STOP releases it. */
  def passThenReleaseOnStop(camera: FakeCamera): ExchangeGate < Sync =
    open(camera, StopHook.ReleaseBlocked, afterTrap = Open, firstPhase = Open)

  private def open(
      camera: FakeCamera,
      hook: StopHook,
      afterTrap: Int,
      firstPhase: Int,
  ): ExchangeGate < Sync =
    Latch.init(1).flatMap { entered =>
      Latch.init(1).flatMap { unblock =>
        Latch.init(1).flatMap { held =>
          Latch.init(1).flatMap { resume =>
            val phase     = java.util.concurrent.atomic.AtomicInteger(firstPhase)
            val waits     = GateWait(entered, unblock, held, resume)
            val transport = GateTransport(camera, phase, waits, TrapPlan(hook, afterTrap))
            Sync.defer(new ExchangeGate(transport, entered, unblock, held, resume, phase))
          }
        }
      }
    }

  private enum StopHook derives CanEqual:
    case Leave
    case ReleaseBlocked

  private final case class GateWait(entered: Latch, unblock: Latch, held: Latch, resume: Latch)

  private final case class TrapPlan(hook: StopHook, afterTrap: Int)

  private final class GateTransport(
      camera: FakeCamera,
      phase: java.util.concurrent.atomic.AtomicInteger,
      waits: GateWait,
      plan: TrapPlan,
  ) extends Transport:
    def readState(): Reply < Async =
      Sync.defer(phase.get).flatMap {
        case Trap     => trap(camera.read())
        case HoldRead => parkRead()
        case _        => Sync.defer(camera.read())
      }

    def command(body: String): Reply < Async =
      if body == SessionStep.StopBody then stop(body)
      else
        Sync.defer(phase.get).flatMap {
          case Trap => trap(camera.submit(body))
          case _    => Sync.defer(camera.submit(body))
        }

    private def stop(body: String): Reply < Async =
      Sync.defer(camera.submit(body)).flatMap { reply =>
        plan.hook match
          case StopHook.Leave          => Sync.defer(reply)
          case StopHook.ReleaseBlocked => waits.unblock.release.map(_ => reply)
      }

    private def trap(reply: Reply): Reply < Async =
      Sync
        .defer {
          phase.set(plan.afterTrap)
          reply
        }
        .flatMap { snap =>
          waits.entered.release.flatMap(_ => waits.unblock.await.map(_ => snap))
        }

    private def parkRead(): Reply < Async =
      Sync
        .defer {
          phase.set(3)
        }
        .flatMap { _ =>
          waits.held.release.flatMap(_ => waits.resume.await).flatMap(_ => Sync.defer(camera.read()))
        }
end ExchangeGate
