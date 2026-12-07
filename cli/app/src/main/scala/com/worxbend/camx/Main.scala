package com.worxbend.camx

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec

import com.worxbend.camx.cli.CommandLine
import com.worxbend.camx.cli.ExitCode
import com.worxbend.camx.cli.Format
import com.worxbend.camx.cli.Invocation
import com.worxbend.camx.cli.Usage
import com.worxbend.camx.config.ConfigError
import com.worxbend.camx.config.TokenLoader
import com.worxbend.camx.discovery.Beacon
import com.worxbend.camx.discovery.Datagram
import com.worxbend.camx.discovery.DeviceRegistry
import com.worxbend.camx.discovery.FoundDevice
import com.worxbend.camx.discovery.UdpBeaconListener
import com.worxbend.camx.protocol.ApiToken
import com.worxbend.camx.protocol.Command
import com.worxbend.camx.protocol.DeviceState
import com.worxbend.camx.protocol.Epoch
import com.worxbend.camx.protocol.Messages
import com.worxbend.camx.protocol.Port
import com.worxbend.camx.protocol.ProtocolError
import com.worxbend.camx.protocol.ResultCode
import com.worxbend.camx.protocol.Seq as CamxSeq
import com.worxbend.camx.session.CamxSession
import com.worxbend.camx.session.Link
import com.worxbend.camx.session.SessionFactory
import com.worxbend.camx.session.SessionState
import com.worxbend.camx.session.SessionTiming
import com.worxbend.camx.transport.KyoHttpTransport
import com.worxbend.camx.tui.CamxTui
import com.worxbend.camx.tui.Keys

import kyo.*

/** Process entry. The only `sys.exit`. Help never opens a socket.
  *
  * A normal arm calls `sys.exit` before scope release. `start` registers `onBackground`, and that hook would send STOP.
  * A one-shot arm must not: the camera latches STOP about 5 s after the process is gone.
  */
object Main:
  private val CredentialsRelative          = "firmware/include/credentials.h"
  private val BeaconPort                   = 47800
  private val SignalBase                   = 128
  private val FallbackSignal               = 130
  private val DefaultWait: Duration        = Duration.fromNanos(3_000_000_000L)
  private val LinkPoll: Duration           = 10.millis
  private val CommandBound: Duration       = 30.seconds
  private val BoundMargin: Duration        = 5.seconds
  private val StopJoinBound: Duration      = 5.seconds
  private val SignalReclaim: Duration      = 200.millis
  private val SignalReclaimNext: Duration  = 400.millis
  private val SignalReclaimLast: Duration  = 800.millis
  private val SignalReclaimBound: Duration = 2.seconds
  private val TokenMissingText: String     =
    "camx: no API token. Set CAMX_TOKEN or firmware/include/credentials.h."
  private val NoCameraText: String         = "camx: no camera found. Pass --host."
  private val WatchdogWarning: String      =
    "camx: an armed camera latches STOP about 5 s after this process exits, " +
      "because a one-shot process does not heartbeat and does not send STOP."

  private val mainThread    = new AtomicReference[Thread](Thread.currentThread())
  private val signalNumber  = new AtomicReference[Option[Int]](None)
  private val activeSession = new AtomicReference[Option[CamxSession]](None)
  private val runningTui    = new AtomicReference[Option[CamxTui]](None)

  def main(args: Array[String]): Unit =
    val _ = mainThread.set(Thread.currentThread())
    useNio()
    installSignals()
    dispatch(CommandLine.parse(Chunk.from(args.toList)))

  private def useNio(): Unit =
    val _ = java.lang.System.setProperty("kyo.net.backend", "nio")

  private def dispatch(invocation: Invocation): Unit =
    CommandLine.terminalStatus(invocation) match
      case Some(code) =>
        printFinished(invocation)
        halt(code)
      case None       =>
        invocation match
          case Invocation.Tui(target) => runTui(target)
          case other                  =>
            react(block(bound(other))(run(other))) { code =>
              halt(exitAfterSignal(code))
            }

  private def printFinished(invocation: Invocation): Unit =
    invocation match
      case Invocation.Help           => java.lang.System.out.println(Usage.Synopsis)
      case Invocation.Usage(message) => java.lang.System.err.println(message)
      case Invocation.Discover(_) | Invocation.Tui(_) | Invocation.State(_) | Invocation.Config(_) | Invocation.Arm(_) |
          Invocation.Disarm(_) | Invocation.Stop(_) | Invocation.Reference(_, _) | Invocation.Move(_, _, _) |
          Invocation.Relative(_, _, _) | Invocation.Center(_, _) | Invocation.Jog(_, _, _) | Invocation.Save(_, _) |
          Invocation.Go(_, _, _) | Invocation.Set(_, _) | Invocation.Motion(_, _) =>
        ()

  private def bound(invocation: Invocation): Duration =
    invocation match
      case Invocation.Discover(window) => Duration.fromNanos(window.toNanos + BoundMargin.toNanos)
      case Invocation.Help | Invocation.Usage(_) | Invocation.Tui(_) | Invocation.State(_) | Invocation.Config(_) |
          Invocation.Arm(_) | Invocation.Disarm(_) | Invocation.Stop(_) | Invocation.Reference(_, _) |
          Invocation.Move(_, _, _) | Invocation.Relative(_, _, _) | Invocation.Center(_, _) | Invocation.Jog(_, _, _) |
          Invocation.Save(_, _) | Invocation.Go(_, _, _) | Invocation.Set(_, _) | Invocation.Motion(_, _) =>
        CommandBound

  private def run(invocation: Invocation): Int < (Async & Scope & Abort[Startup]) =
    invocation match
      case Invocation.Discover(window)                               => discover(window)
      case Invocation.Help | Invocation.Usage(_) | Invocation.Tui(_) =>
        Abort.panic(new IllegalStateException("finished before the session"))
      case Invocation.Move(_, _, _) | Invocation.Relative(_, _, _) | Invocation.Center(_, _) | Invocation.Jog(_, _, _) |
          Invocation.Go(_, _, _) =>
        refuseMotion(invocation)
      case Invocation.State(_) | Invocation.Config(_) | Invocation.Arm(_) | Invocation.Disarm(_) | Invocation.Stop(_) |
          Invocation.Reference(_, _) | Invocation.Save(_, _) | Invocation.Set(_, _) | Invocation.Motion(_, _) =>
        connected(invocation)

  private def discover(window: Duration): Int < Async =
    heard(window).map { devices =>
      if devices.isEmpty then java.lang.System.out.println(emptyScan(window))
      else devices.foreach(device => java.lang.System.out.println(beaconLine(device)))
      ExitCode.Accepted
    }

  private def emptyScan(window: Duration): String =
    s"no camera heard on UDP $BeaconPort in ${secondsText(window)} s"

  private def secondsText(window: Duration): String =
    java.math.BigDecimal.valueOf(window.toMillis).movePointLeft(3).stripTrailingZeros.toPlainString

  private def beaconLine(device: FoundDevice): String =
    val host = f"${device.host}%-16s"
    s"$host ${device.name}  id ${device.key}  ${device.firmware}  http ${device.port.toInt.toString}"

  private def refuseMotion(invocation: Invocation): Int < (Async & Abort[Startup]) =
    loadToken.flatMap { _ =>
      requireTarget(invocation).flatMap { target =>
        resolve(target).map { _ =>
          java.lang.System.err.println(Messages.NotOwned)
          ExitCode.Refused
        }
      }
    }

  private def connected(invocation: Invocation): Int < (Async & Scope & Abort[Startup]) =
    loadToken.flatMap { token =>
      requireTarget(invocation).flatMap { target =>
        resolve(target).flatMap { device =>
          withSession(token, device)(session => perform(invocation, session))
        }
      }
    }

  private def perform(invocation: Invocation, session: CamxSession): Int < Async =
    invocation match
      case Invocation.State(_)  => read(TextKind.Summary, session)
      case Invocation.Config(_) => read(TextKind.Config, session)
      case Invocation.Stop(_)   => session.stop().flatMap(_ => session.snapshot.map(afterStop))
      case Invocation.Arm(_)    => arm(session)
      case other                => exchange(other, session)

  private def read(kind: TextKind, session: CamxSession): Int < Async =
    awaitReady(session).map(state => show(kind, state, acceptedRead(state)))

  private def awaitReady(session: CamxSession): SessionState < Async =
    session.snapshot.flatMap { state =>
      if state.link != Link.Connecting || signalNumber.get.nonEmpty then state
      else Async.sleep(LinkPoll).flatMap(_ => awaitReady(session))
    }

  private def acceptedRead(state: SessionState): Boolean =
    state.link == Link.Online && state.device.exists(_.result == ResultCode.Ok)

  private def arm(session: CamxSession): Int < Async =
    freshStamp.flatMap { (epoch, seq) =>
      session.send(Command.Arm(epoch, seq)).flatMap { accepted =>
        session.snapshot.map(state => armedExit(state, accepted))
      }
    }

  /** Leaves the scope open. Release would run `onBackground` and send STOP. */
  private def armedExit(state: SessionState, accepted: Boolean): Int =
    val armedHere = accepted && state.owned && state.device.exists(device => device.isArmed && !device.isStopped)
    state.device match
      case Some(device) if armedHere && signalNumber.get.isEmpty =>
        java.lang.System.out.println(Format.summary(device))
        java.lang.System.err.println(WatchdogWarning)
        halt(ExitCode.Accepted)
      case _                                                     =>
        show(TextKind.Summary, state, accepted)

  private def exchange(invocation: Invocation, session: CamxSession): Int < Async =
    commandFor(invocation).flatMap { command =>
      session.send(command).flatMap { accepted =>
        session.snapshot.map(state => show(TextKind.Summary, state, accepted))
      }
    }

  private def afterStop(state: SessionState): Int =
    state.notice match
      case Some(notice) if notice.text == Messages.StopUnconfirmed =>
        java.lang.System.err.println(notice.text)
        ExitCode.Unreachable
      case Some(_) | None                                          =>
        show(TextKind.Summary, state, acceptedRead(state))

  private def show(kind: TextKind, state: SessionState, accepted: Boolean): Int =
    state.link match
      case Link.Unauthorized              =>
        java.lang.System.err.println(Messages.Unauthorized)
        ExitCode.Unauthorized
      case Link.Offline | Link.Connecting =>
        java.lang.System.err.println(noticeText(state, Messages.Offline))
        ExitCode.Unreachable
      case Link.Online                    =>
        online(kind, state, accepted)

  private def online(kind: TextKind, state: SessionState, accepted: Boolean): Int =
    state.device match
      case Some(device) if accepted =>
        java.lang.System.out.println(render(kind, device))
        ExitCode.Accepted
      case Some(device)             =>
        java.lang.System.out.println(render(kind, device))
        java.lang.System.err.println(noticeText(state, Messages.friendlyResult(device.result)))
        ExitCode.Refused
      case None                     =>
        java.lang.System.err.println(noticeText(state, Messages.Offline))
        ExitCode.Unreachable

  private def render(kind: TextKind, device: DeviceState): String =
    kind match
      case TextKind.Summary => Format.summary(device)
      case TextKind.Config  => Format.config(device)

  private def noticeText(state: SessionState, fallback: String): String =
    state.notice match
      case Some(notice) => notice.text
      case None         => fallback

  private def commandFor(invocation: Invocation): Command < Sync =
    freshStamp.flatMap { (epoch, seq) =>
      oneShot(invocation, epoch, seq)
    }

  private def oneShot(invocation: Invocation, epoch: Epoch, seq: CamxSeq): Command < Sync =
    invocation match
      case Invocation.Disarm(_)            => Command.Disarm(epoch, seq)
      case Invocation.Reference(_, angles) =>
        Command.Reference(epoch, seq, angles.getOrElse(Command.Angles(0.0, 0.0)))
      case Invocation.Save(_, slot)        => Command.PresetSave(epoch, seq, slot, None)
      case Invocation.Set(_, patch)        => Command.Settings(epoch, seq, patch)
      case Invocation.Motion(_, patch)     => Command.Motion(epoch, seq, patch)
      case Invocation.Help | Invocation.Usage(_) | Invocation.Discover(_) | Invocation.Tui(_) | Invocation.State(_) |
          Invocation.Config(_) | Invocation.Arm(_) | Invocation.Stop(_) | Invocation.Move(_, _, _) |
          Invocation.Relative(_, _, _) | Invocation.Center(_, _) | Invocation.Jog(_, _, _) | Invocation.Go(_, _, _) =>
        Abort.panic(new IllegalStateException(s"not a one-shot exchange: ${invocation.productPrefix}"))

  private def freshStamp: (Epoch, CamxSeq) < Sync =
    must(Epoch(Epoch.Min)).flatMap { epoch =>
      must(CamxSeq(1L)).map(seq => (epoch, seq))
    }

  private def must[A](parsed: Either[ProtocolError, A]): A < Sync =
    parsed match
      case Right(value) => value
      case Left(error)  => Abort.panic(new IllegalStateException(error.toString))

  private def withSession[A](token: ApiToken, device: FoundDevice)(
      use: CamxSession => A < Async
  ): A < (Async & Abort[Startup]) =
    openParked(token, device).flatMap { parked =>
      Abort.run[Startup](use(parked.session)).flatMap { outcome =>
        parked.release.flatMap { _ =>
          outcome match
            case Result.Success(value) => value
            case Result.Failure(error) => Abort.fail(error)
            case Result.Panic(defect)  => Abort.panic(defect)
        }
      }
    }

  private def openParked(token: ApiToken, device: FoundDevice): Parked < (Async & Abort[Startup]) =
    Latch.init(1).flatMap { published =>
      Latch.init(1).flatMap { park =>
        val cell = new AtomicReference[Option[Opened]](None)
        // Unscoped: the scope stays open while `CamxTui.run` blocks the main thread, outside `runAndBlock`.
        Fiber.initUnscoped(sessionFiber(token, device, cell, published, park)).flatMap { fiber =>
          published.await.flatMap(_ => parkedFrom(cell, device, park, fiber))
        }
      }
    }

  private def sessionFiber(
      token: ApiToken,
      device: FoundDevice,
      cell: AtomicReference[Option[Opened]],
      published: Latch,
      park: Latch,
  ): Unit < Async =
    Scope.run {
      Abort.run[Startup](startSession(token, device)).flatMap {
        case Result.Success(session) =>
          publish(cell, published, Opened.Ready(session)).flatMap(_ => park.await)
        case Result.Failure(error)   =>
          publish(cell, published, Opened.Failed(error))
        case Result.Panic(defect)    =>
          publish(cell, published, Opened.Broken(defect))
      }
    }

  private def publish(cell: AtomicReference[Option[Opened]], published: Latch, opened: Opened): Unit < Sync =
    Sync.defer(cell.set(Some(opened))).flatMap(_ => published.release)

  private def parkedFrom(
      cell: AtomicReference[Option[Opened]],
      device: FoundDevice,
      park: Latch,
      fiber: Fiber[Unit, Any],
  ): Parked < (Async & Abort[Startup]) =
    cell.get match
      case Some(Opened.Ready(session)) =>
        Parked(session, hostText(device), releaseSession(park, fiber))
      case Some(Opened.Failed(error))  =>
        park.release.flatMap(_ => fiber.get.flatMap(_ => Abort.fail(error)))
      case Some(Opened.Broken(defect)) =>
        park.release.flatMap(_ => fiber.get.flatMap(_ => Abort.panic(defect)))
      case None                        =>
        Abort.panic(new IllegalStateException("session was not published"))

  private def startSession(token: ApiToken, device: FoundDevice): CamxSession < (Async & Scope) =
    KyoHttpTransport.open(device.baseUrl, token).flatMap { transport =>
      val clock = () => java.time.Instant.now()
      SessionFactory.open(transport, SessionTiming.default, clock).flatMap { session =>
        session.start().map { _ =>
          val _ = activeSession.set(Some(session))
          session
        }
      }
    }

  private def releaseSession(park: Latch, fiber: Fiber[Unit, Any]): Unit < Async =
    park.release.flatMap { _ =>
      fiber.get.unit
    }

  private def runTui(target: Invocation.Target): Unit =
    react(block(CommandBound)(prepareTui(target)))(driveTui)

  private def prepareTui(target: Invocation.Target): Parked < (Async & Scope & Abort[Startup]) =
    loadToken.flatMap { token =>
      resolve(target).flatMap(device => openParked(token, device))
    }

  private def driveTui(parked: Parked): Unit =
    val tui  = new CamxTui(parked.session, parked.host, () => java.lang.System.nanoTime(), Keys.ReleaseReports.Absent)
    val _    = runningTui.set(Some(tui))
    holdPilotSignals()
    val ran  = tui.run()
    val _    = runningTui.set(None)
    if signalNumber.get.isEmpty then
      ran match
        case Left(error) => java.lang.System.err.println(error.message)
        case Right(_)    => ()
    val code =
      if signalNumber.get.nonEmpty then ExitCode.Accepted
      else
        ran match
          case Left(_)  => ExitCode.Config
          case Right(_) => ExitCode.Accepted
    react(block(StopJoinBound)(parked.release.map(_ => code))) { status =>
      halt(exitAfterSignal(status))
    }

  /** JLine replaces SIGINT when the terminal opens, and that open can land after the first install. Install again so
    * Ctrl+C still records INT and exits 130. WINCH stays with JLine.
    */
  private def holdPilotSignals(): Unit =
    import AllowUnsafe.embrace.danger
    val spawned = KyoApp.Unsafe.runAndBlock(SignalReclaimBound) {
      Fiber.initUnscoped(reclaimPilotSignals()).unit
    }
    spawned match
      case Result.Success(_)     => ()
      case Result.Panic(defect)  =>
        defect.printStackTrace(java.lang.System.err)
        halt(1)
      case Result.Failure(error) =>
        java.lang.System.err.println(error.getClass.getName)
        halt(ExitCode.Unreachable)

  private def reclaimPilotSignals(): Unit < Async =
    reclaimAfter(SignalReclaim)
      .flatMap(_ => reclaimAfter(SignalReclaimNext))
      .flatMap(_ => reclaimAfter(SignalReclaimLast))

  private def reclaimAfter(pause: Duration): Unit < Async =
    Async.sleep(pause).map { _ =>
      if runningTui.get.nonEmpty then installSignals()
    }

  private def heard(window: Duration): Chunk[FoundDevice] < Async =
    UdpBeaconListener.listen(window).map(register)

  private def register(datagrams: Chunk[Datagram]): Chunk[FoundDevice] =
    val now = java.time.Instant.now()
    datagrams.foldLeft(DeviceRegistry.empty)(ingest(now)).devices

  private def ingest(now: java.time.Instant)(registry: DeviceRegistry, datagram: Datagram): DeviceRegistry =
    Beacon.parseBeacon(datagram.payload, datagram.sourceHost) match
      case Some(beacon) => registry.onBeacon(beacon, now)
      case None         => registry

  private def resolve(target: Invocation.Target): FoundDevice < (Async & Abort[Startup]) =
    target.host match
      case Some(host) => manual(host, target.port)
      case None       =>
        heard(DefaultWait).flatMap { devices =>
          devices.headMaybe match
            case Present(device) => device
            case Absent          => Abort.fail(Startup.NoCamera)
        }

  private def manual(host: String, port: Port): FoundDevice < Sync =
    DeviceRegistry.empty.addManual(host, port).devices.headMaybe match
      case Present(device) => device
      case Absent          => Abort.panic(new IllegalStateException("manual device missing"))

  private def hostText(device: FoundDevice): String =
    if device.port == Port.Http then device.host
    else s"${device.host}:${device.port.toInt.toString}"

  private def requireTarget(invocation: Invocation): Invocation.Target < Sync =
    targetOf(invocation) match
      case Some(target) => target
      case None         => Abort.panic(new IllegalStateException("command has no target"))

  private def targetOf(invocation: Invocation): Option[Invocation.Target] =
    invocation match
      case Invocation.Help | Invocation.Usage(_) | Invocation.Discover(_) => None
      case Invocation.Tui(target)                                         => Some(target)
      case Invocation.State(target)                                       => Some(target)
      case Invocation.Config(target)                                      => Some(target)
      case Invocation.Arm(target)                                         => Some(target)
      case Invocation.Disarm(target)                                      => Some(target)
      case Invocation.Stop(target)                                        => Some(target)
      case Invocation.Reference(target, _)                                => Some(target)
      case Invocation.Move(target, _, _)                                  => Some(target)
      case Invocation.Relative(target, _, _)                              => Some(target)
      case Invocation.Center(target, _)                                   => Some(target)
      case Invocation.Jog(target, _, _)                                   => Some(target)
      case Invocation.Save(target, _)                                     => Some(target)
      case Invocation.Go(target, _, _)                                    => Some(target)
      case Invocation.Set(target, _)                                      => Some(target)
      case Invocation.Motion(target, _)                                   => Some(target)

  private def loadToken: ApiToken < (Sync & Abort[Startup]) =
    readCredentials.flatMap { text =>
      TokenLoader.fromSources(envToken, text) match
        case Right(token) => token
        case Left(error)  => Abort.fail(Startup.Config(error))
    }

  private def envToken: Option[String] =
    Maybe(java.lang.System.getenv("CAMX_TOKEN")) match
      case Present(text) => Some(text)
      case Absent        => None

  private def readCredentials: Option[String] < (Sync & Abort[Startup]) =
    walk(Path.of("").toAbsolutePath)

  private def walk(dir: Path): Option[String] < (Sync & Abort[Startup]) =
    TokenLoader.readText(dir.resolve(CredentialsRelative)).flatMap {
      case Left(error)       => Abort.fail(Startup.Config(error))
      case Right(Some(text)) => Some(text)
      case Right(None)       =>
        Maybe(dir.getParent) match
          case Present(parent) => walk(parent)
          case Absent          => None
    }

  /** Direct `sun.misc.Signal` calls. No proxy, so the image needs no reflect-config. Installed again inside each
    * `runAndBlock` so a Kyo install cannot keep SIGINT or SIGTERM, and SIGHUP is covered too.
    */
  private def installSignals(): Unit =
    val handler = new sun.misc.SignalHandler:
      def handle(signal: sun.misc.Signal): Unit =
        noteSignal(signal.getNumber)
    val _       = sun.misc.Signal.handle(new sun.misc.Signal("HUP"), handler)
    val _       = sun.misc.Signal.handle(new sun.misc.Signal("INT"), handler)
    val _       = sun.misc.Signal.handle(new sun.misc.Signal("TERM"), handler)

  private def noteSignal(number: Int): Unit =
    if signalNumber.compareAndSet(None, Some(number)) then
      runningTui.get match
        case Some(tui) => TuiControl.quit(tui)
        case None      => ()
      mainThread.get.interrupt()

  private def block[A](timeout: Duration)(
      program: A < (Async & Scope & Abort[Startup])
  ): Result[Throwable, Either[Startup, A]] =
    import AllowUnsafe.embrace.danger
    KyoApp.Unsafe.runAndBlock(timeout) {
      installSignals()
      Abort.run[Startup](program).map {
        case Result.Success(value) => Right(value)
        case Result.Failure(error) => Left(error)
        case Result.Panic(defect)  => Abort.panic(defect)
      }
    }

  private def react[A](outcome: Result[Throwable, Either[Startup, A]])(use: A => Unit): Unit =
    outcome match
      case Result.Success(Left(error))                   =>
        java.lang.System.err.println(explain(error))
        halt(exitAfterSignal(codeOf(error)))
      case Result.Success(Right(value))                  =>
        use(value)
      case Result.Panic(defect) if isInterrupted(defect) =>
        finishSignal()
      case Result.Failure(error) if isInterrupted(error) =>
        finishSignal()
      case Result.Panic(defect)                          =>
        defect.printStackTrace(java.lang.System.err)
        halt(1)
      case Result.Failure(error)                         =>
        java.lang.System.err.println(error.getClass.getName)
        halt(ExitCode.Unreachable)

  /** One waited STOP, then the signal status. */
  private def finishSignal(): Unit =
    joinInFlight()
    halt(currentSignal)

  /** Graal joins its signal thread from the shutdown hook. That join aborts the process while this thread is
    * interrupted, so the flag is cleared before `sys.exit`.
    */
  private def halt(code: Int): Nothing =
    val _ = Thread.interrupted()
    sys.exit(code)

  /** Test seam. Production reaches the same join from [[finishSignal]]. */
  private[camx] def joinSignaled(session: CamxSession): Unit =
    val previous = activeSession.getAndSet(Some(session))
    try joinInFlight()
    finally
      val _ = activeSession.set(previous)

  private def joinInFlight(): Unit =
    activeSession.get match
      case None          => ()
      case Some(session) => waitForStop(session)

  /** The signal already interrupted this thread. Clear that flag, or `runAndBlock` returns before `stop` waits. An
    * interrupt of the wait is not a state, timeout, failure, or unauthorized reply.
    */
  @tailrec
  private def waitForStop(session: CamxSession): Unit =
    val _      = Thread.interrupted()
    val joined = block(StopJoinBound)(stopIfDue(session))
    joined match
      case Result.Success(_)                             => ()
      case Result.Panic(defect) if isInterrupted(defect) => waitForStop(session)
      case Result.Failure(error) if isInterrupted(error) => waitForStop(session)
      case Result.Panic(defect)                          =>
        defect.printStackTrace(java.lang.System.err)
      case Result.Failure(error)                         =>
        java.lang.System.err.println(error.getClass.getName)

  private def stopIfDue(session: CamxSession): Unit < Async =
    session.backgroundStopDue.flatMap { due =>
      if due then session.stop() else ()
    }

  private def isInterrupted(defect: Throwable): Boolean =
    interruptedType(defect) || causeInterrupted(defect)

  private def interruptedType(defect: Throwable): Boolean =
    classOf[Interrupted].isAssignableFrom(defect.getClass) ||
      classOf[InterruptedException].isAssignableFrom(defect.getClass)

  private def causeInterrupted(defect: Throwable): Boolean =
    Maybe(defect.getCause) match
      case Present(cause) => interruptedType(cause)
      case Absent         => false

  private def exitAfterSignal(code: Int): Int =
    signalNumber.get match
      case Some(number) => SignalBase + number
      case None         => code

  private def currentSignal: Int =
    signalNumber.get match
      case Some(number) => SignalBase + number
      case None         => FallbackSignal

  private def explain(failure: Startup): String =
    failure match
      case Startup.NoCamera                                                        => NoCameraText
      case Startup.Config(ConfigError.TokenMissing)                                => TokenMissingText
      case Startup.Config(ConfigError.NoCamera)                                    => NoCameraText
      case Startup.Config(ConfigError.CredentialsUnreadable(path, exceptionClass)) =>
        s"camx: cannot read $path ($exceptionClass)"
      case Startup.Config(ConfigError.BadAddress(text))                            => Usage.badAddress(text)
      case Startup.Config(ConfigError.NoTerminal(message))                         => message

  private def codeOf(failure: Startup): Int =
    failure match
      case Startup.NoCamera | Startup.Config(_) => ExitCode.Config

  private enum Startup derives CanEqual:
    case Config(error: ConfigError)
    case NoCamera

  private enum Opened derives CanEqual:
    case Ready(session: CamxSession)
    case Failed(error: Startup)
    case Broken(defect: Throwable)

  private enum TextKind derives CanEqual:
    case Summary
    case Config

  private final case class Parked(session: CamxSession, host: String, release: Unit < Async)
end Main
