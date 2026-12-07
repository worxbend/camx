package com.worxbend.camx.session

import java.time.Instant

import com.worxbend.camx.protocol.Command
import com.worxbend.camx.protocol.Epoch
import com.worxbend.camx.protocol.JogVector
import com.worxbend.camx.protocol.Messages
import com.worxbend.camx.protocol.Seq as CamxSeq

import kyo.Abort
import kyo.Async
import kyo.AtomicRef
import kyo.Channel
import kyo.Closed
import kyo.Duration
import kyo.Fiber
import kyo.Latch
import kyo.Result
import kyo.Scope
import kyo.Sync
import kyo.`<`

/** The Kyo shell around [[SessionStep]]. [[open]] keeps the frozen clock. The sleep overload is the test seam. */
object LiveSession:
  def open(transport: Transport, timing: SessionTiming, now: () => Instant): CamxSession < Sync =
    open(transport, timing, now, sleep = duration => Async.sleep(duration))

  def open(
      transport: Transport,
      timing: SessionTiming,
      now: () => Instant,
      sleep: Duration => Unit < Async,
  ): CamxSession < Sync =
    Channel.initUnscoped[Unit](1).flatMap { permit =>
      Channel.initUnscoped[Unit](1).flatMap { wakes =>
        AtomicRef.init(SessionModel.initial).flatMap { cell =>
          AtomicRef.init(Option.empty[Latch]).flatMap { stops =>
            seed(permit).map { _ =>
              Running(transport, timing, now, sleep, cell, stops, permit, wakes, new Object)
            }
          }
        }
      }
    }

  private def seed(permit: Channel[Unit]): Unit < Sync =
    Abort.run[Closed](permit.offer(())).map {
      case Result.Success(true)  => ()
      case Result.Success(false) => Abort.panic(new IllegalStateException("permit was not accepted"))
      case Result.Failure(_)     => Abort.panic(new IllegalStateException("permit closed"))
      case Result.Panic(defect)  => Abort.panic(defect)
    }

  private def placeholderEpoch: Epoch =
    Epoch(Epoch.Min).fold(_ => sys.error("epoch"), identity)

  private def placeholderSeq: CamxSeq =
    CamxSeq(1L).fold(_ => sys.error("seq"), identity)

  private final class Running(
      transport: Transport,
      timing: SessionTiming,
      now: () => Instant,
      sleep: Duration => Unit < Async,
      cell: AtomicRef[SessionModel],
      stops: AtomicRef[Option[Latch]],
      permit: Channel[Unit],
      wakes: Channel[Unit],
      cellLock: Object,
  ) extends CamxSession:
    def snapshot: SessionState < Sync =
      view.map(_.project)

    def backgroundStopDue: Boolean < Sync =
      view.map(SessionStep.backgroundStop)

    def start(): Unit < (Async & Scope) =
      modify(SessionStep.begin).flatMap { previous =>
        if previous.running then ()
        else
          Fiber.init(writeStops).flatMap { _ =>
            Fiber.init(guarded).flatMap { _ =>
              Scope.ensure(onBackground())
            }
          }
      }

    def close(): Unit < Sync =
      modify(SessionStep.close).map(_ => ())

    def onBackground(): Unit < Async =
      view.flatMap { model =>
        val stopping: Unit < Async =
          if SessionStep.backgroundStop(model) then stop() else ()
        stopping.flatMap(_ => close())
      }

    def setJog(vector: JogVector): Unit < Sync =
      modify(model => JogPolicy.replaceJog(model, vector, now())).map(_ => ())

    def requestStop(): Unit < Sync =
      Latch.init(1).flatMap { fresh =>
        claim(fresh).flatMap { started =>
          if started then offerWake else ()
        }
      }

    def stop(): Unit < Async =
      requestStop().flatMap { _ =>
        viewLatch.flatMap {
          case Some(latch) => latch.await
          case None        => Abort.panic(new IllegalStateException("stop has no latch"))
        }
      }

    def send(command: Command): Boolean < Async =
      command match
        case Command.Stop | Command.Heartbeat(_, _) =>
          Abort.panic(new IllegalStateException(s"send(${command.op})"))
        case other                                  =>
          withPermit {
            prepare.flatMap { ready =>
              if !ready then false
              else
                modify(model => SessionStep.withPending(model, other.op)).flatMap { _ =>
                  mutate(other).flatMap { accepted =>
                    modify(SessionStep.clearPending).map(_ => accepted)
                  }
                }
            }
          }

    override def toString: String = "LiveSession"

    private def guarded: Unit < Async =
      Abort.run[Throwable](loop).flatMap {
        case Result.Success(_)    => stopIfDangerous
        case Result.Failure(_)    => stopIfDangerous
        case Result.Panic(defect) => stopIfDangerous.flatMap(_ => Abort.panic(defect))
      }

    private def loop: Unit < Async =
      view.flatMap { model =>
        if !model.running || model.link == Link.Unauthorized then ()
        else act(SessionStep.decide(model, timing, now())).flatMap(_ => sleep(timing.tick)).flatMap(_ => loop)
      }

    private def act(decision: LoopAct): Unit < Async =
      decision match
        case LoopAct.Hold            => ()
        case LoopAct.Refresh         => withPermit(refresh)
        case LoopAct.SendJog(vector) =>
          withPermit(mutate(Command.Jog(placeholderEpoch, placeholderSeq, vector)).map(_ => ()))
        case LoopAct.SendHeartbeat   =>
          withPermit(mutate(Command.Heartbeat(placeholderEpoch, placeholderSeq)).map(_ => ()))

    private def refresh: Unit < Async =
      val generation = modify(model => SessionStep.markRead(model, now())).map(_.stopGeneration)
      generation.flatMap { gen =>
        transport.readState().flatMap { reply =>
          modify(model => SessionStep.finishRead(model, reply, now(), gen)).map(_ => ())
        }
      }

    private def prepare: Boolean < Async =
      view.flatMap { model =>
        if model.link == Link.Unauthorized then false
        else if SessionStep.usable(model) then true
        else
          refresh.flatMap { _ =>
            view.flatMap { after =>
              if SessionStep.usable(after) then true
              else if after.link == Link.Unauthorized then false
              else modify(model => SessionStep.notice(model, Messages.Offline)).map(_ => false)
            }
          }
      }

    private def mutate(command: Command): Boolean < Async =
      planUnderLock(command).flatMap {
        case Planned.Broken(reason) => Abort.panic(new IllegalStateException(reason))
        case Planned.Skip           => false
        case ready: Planned.Ready   => commit(ready)
      }

    private def commit(ready: Planned.Ready): Boolean < Async =
      commitSend(ready).flatMap { open =>
        if !open then false
        else
          transport.command(ready.body).flatMap { reply =>
            val posted = Posted(ready.command, ready.sentAt, ready.generation)
            modify(model => SessionStep.finishPost(model, reply, posted, now())).map { updated =>
              SessionStep.wasAccepted(updated, reply, ready.generation)
            }
          }
      }

    private def writeStops: Unit < Async =
      Abort.run[Closed](wakes.take).flatMap {
        case Result.Success(_)    => oneStop.flatMap(_ => writeStops)
        case Result.Failure(_)    => ()
        case Result.Panic(defect) => Abort.panic(defect)
      }

    private def oneStop: Unit < Async =
      view.flatMap { seen =>
        viewLatch.flatMap {
          case None        => Abort.panic(new IllegalStateException("stop has no latch"))
          case Some(latch) => protectedStop(seen.stopGeneration, latch)
        }
      }

    private def protectedStop(generation: Long, latch: Latch): Unit < Async =
      Async.uninterruptible {
        transport.command(SessionStep.StopBody).flatMap { reply =>
          modify(model => SessionStep.finishStop(model, reply, generation, now())).flatMap { _ =>
            latch.release
          }
        }
      }

    private def stopIfDangerous: Unit < Async =
      view.flatMap { model =>
        if SessionStep.backgroundStop(model) then stop() else ()
      }

    private def withPermit[A](body: => A < Async): A < Async =
      Abort.run[Closed](permit.take).flatMap {
        case Result.Success(_)    => Sync.ensure(giveBack)(body)
        case Result.Failure(_)    => Abort.panic(new IllegalStateException("permit closed"))
        case Result.Panic(defect) => Abort.panic(defect)
      }

    private def giveBack: Unit < (Sync & Abort[Throwable]) =
      Abort.run[Closed](permit.offer(())).map {
        case Result.Success(true)  => ()
        case Result.Success(false) => Abort.panic(new IllegalStateException("permit full"))
        case Result.Failure(_)     => Abort.panic(new IllegalStateException("permit closed"))
        case Result.Panic(defect)  => Abort.panic(defect)
      }

    private def offerWake: Unit < Sync =
      Abort.run[Closed](wakes.offer(())).map {
        case Result.Success(_)    => ()
        case Result.Failure(_)    => Abort.panic(new IllegalStateException("wake channel closed"))
        case Result.Panic(defect) => Abort.panic(defect)
      }

    private def claim(fresh: Latch): Boolean < Sync =
      Sync.Unsafe.defer {
        cellLock.synchronized {
          val current = cell.unsafe.get()
          if current.stopInFlight then false
          else
            cell.unsafe.set(SessionStep.prepareStop(current))
            stops.unsafe.set(Some(fresh))
            true
        }
      }

    private def commitSend(ready: Planned.Ready): Boolean < Sync =
      Sync.Unsafe.defer {
        cellLock.synchronized {
          val current = cell.unsafe.get()
          if current.stopGeneration != ready.generation then false
          else
            cell.unsafe.set(current.copy(lastSentSeq = Some(ready.seq)))
            true
        }
      }

    private def planUnderLock(command: Command): Planned < Sync =
      Sync.Unsafe.defer {
        cellLock.synchronized {
          val current = cell.unsafe.get()
          SessionStep.plan(current, command, now()) match
            case Left(reason)                                                 => Planned.Broken(reason)
            case Right(Mutation.Skip(next))                                   =>
              cell.unsafe.set(next)
              Planned.Skip
            case Right(Mutation.Post(body, stamped, sentAt, generation, seq)) =>
              Planned.Ready(body, stamped, sentAt, generation, seq)
        }
      }

    /** `getAndUpdate` returns the previous cell. `begin` on a running session must not launch a second loop. */
    private def modify(f: SessionModel => SessionModel): SessionModel < Sync =
      Sync.Unsafe.defer {
        cellLock.synchronized {
          val previous = cell.unsafe.get()
          cell.unsafe.set(f(previous))
          previous
        }
      }

    private def view: SessionModel < Sync =
      Sync.Unsafe.defer(cellLock.synchronized(cell.unsafe.get()))

    private def viewLatch: Option[Latch] < Sync =
      Sync.Unsafe.defer(cellLock.synchronized(stops.unsafe.get()))

  end Running

  private enum Planned derives CanEqual:
    case Skip
    case Broken(reason: String)
    case Ready(body: String, command: Command, sentAt: Instant, generation: Long, seq: CamxSeq)
end LiveSession
