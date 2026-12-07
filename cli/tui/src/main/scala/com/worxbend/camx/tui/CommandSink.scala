package com.worxbend.camx.tui

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import com.worxbend.camx.protocol.Command
import com.worxbend.camx.protocol.Epoch
import com.worxbend.camx.protocol.JogVector
import com.worxbend.camx.protocol.ProtocolError
import com.worxbend.camx.protocol.Seq as CamxSeq
import com.worxbend.camx.protocol.Slot
import com.worxbend.camx.protocol.WhenBusy
import com.worxbend.camx.session.CamxSession

import kyo.Abort
import kyo.Async
import kyo.Channel
import kyo.Closed
import kyo.Fiber
import kyo.Result
import kyo.Sync
import kyo.`<`

/** Render-thread door for commands. Jog and STOP are direct `Sync` writes so a full queue cannot drop them and a press
  * cannot be applied after its release. Other commands share one channel and one drain fiber.
  */
final class CommandSink(session: CamxSession, onRejected: String => Unit):
  private val stopped        = new AtomicBoolean(false)
  private val commands       = openCommands()
  private val interruptDrain = new AtomicReference[() => Unit](() => ())

  def setJog(vector: JogVector): Unit =
    sync(session.setJog(vector))

  def requestStop(): Unit =
    sync(session.requestStop())

  def arm(): Unit =
    offer(Pending.Arm)

  def disarm(): Unit =
    offer(Pending.Disarm)

  def center(): Unit =
    offer(Pending.Center)

  def reference(pan: Double, tilt: Double): Unit =
    offer(Pending.Reference(pan, tilt))

  def presetMove(slot: Slot): Unit =
    offer(Pending.Move(slot))

  def presetSave(slot: Slot): Unit =
    offer(Pending.Save(slot))

  def start(): Unit =
    import kyo.AllowUnsafe.embrace.danger
    val fiber = Fiber.Unsafe.init(drain())
    interruptDrain.set { () =>
      import kyo.AllowUnsafe.embrace.danger
      val _ = fiber.interrupt()
    }

  def stop(): Unit =
    val _ = stopped.set(true)
    interruptDrain.get()()

  private def offer(command: Pending): Unit =
    if stopped.get() then reject()
    else accept(sync(Abort.run[Closed](commands.offer(command))))

  private def accept(offered: Result[Closed, Boolean]): Unit =
    offered match
      case Result.Success(true)  => ()
      case Result.Success(false) => reject()
      case Result.Failure(_)     => reject()
      case Result.Panic(defect)  => sys.error(defect.toString)

  private def reject(): Unit =
    onRejected(CommandSink.NotSent)

  private def drain(): Unit < Async =
    if stopped.get() then ()
    else
      taken().flatMap { (command: Option[Pending]) =>
        command match
          case None          => ()
          case Some(pending) => send(pending)
      }

  private def taken(): Option[Pending] < Async =
    Abort.run[Closed](commands.take).map(acceptedTake)

  private def acceptedTake(taken: Result[Closed, Pending]): Option[Pending] =
    taken match
      case Result.Success(command) => Some(command)
      case Result.Failure(_)       => None
      case Result.Panic(defect)    => sys.error(defect.toString)

  /** A `false` reply is the session's refusal. The sentence arrives on the next snapshot, not as
    * [[CommandSink.NotSent]].
    */
  private def send(command: Pending): Unit < Async =
    session.send(encode(command)).flatMap { (_: Boolean) =>
      if stopped.get() then () else drain()
    }

  private def encode(command: Pending): Command =
    command match
      case Pending.Arm    => Command.Arm(CommandSink.stampEpoch, CommandSink.stampSeq)
      case Pending.Disarm => Command.Disarm(CommandSink.stampEpoch, CommandSink.stampSeq)
      case Pending.Center => Command.Center(CommandSink.stampEpoch, CommandSink.stampSeq, CommandSink.refuse)
      case Pending.Reference(pan, tilt) =>
        Command.Reference(CommandSink.stampEpoch, CommandSink.stampSeq, Command.Angles(pan, tilt))
      case Pending.Move(slot)           =>
        Command.PresetMove(CommandSink.stampEpoch, CommandSink.stampSeq, slot, CommandSink.refuse)
      case Pending.Save(slot)           =>
        Command.PresetSave(CommandSink.stampEpoch, CommandSink.stampSeq, slot, None)

  private def openCommands(): Channel[Pending] =
    sync(Channel.initUnscoped[Pending](CommandSink.Capacity))

  private def sync[A](effect: A < Sync): A =
    import kyo.AllowUnsafe.embrace.danger
    Sync.Unsafe.evalOrThrow(effect)

  /** Placeholder epoch and seq. `SessionStep.plan` restamps before the body is encoded. */
  private enum Pending derives CanEqual:
    case Arm
    case Disarm
    case Center
    case Reference(pan: Double, tilt: Double)
    case Move(slot: Slot)
    case Save(slot: Slot)

object CommandSink:
  val NotSent: String = "command was not sent"

  private val Capacity: Int = 1

  private[tui] val stampEpoch: Epoch =
    must(Epoch(Epoch.Min))

  private[tui] val stampSeq: CamxSeq =
    must(CamxSeq(1L))

  private[tui] val refuse: Command.Modifiers =
    Command.Modifiers(speed = None, whenBusy = WhenBusy.Refuse)

  private def must[A](parsed: Either[ProtocolError, A]): A =
    parsed match
      case Right(value) => value
      case Left(error)  => sys.error(error.toString)
