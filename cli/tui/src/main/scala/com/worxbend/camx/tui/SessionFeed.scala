package com.worxbend.camx.tui

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import com.worxbend.camx.session.CamxSession
import com.worxbend.camx.session.SessionState
import com.worxbend.camx.session.SessionTiming

import kyo.Async
import kyo.Fiber
import kyo.Sync
import kyo.`<`

/** One fiber. The first snapshot is immediate, then [[SessionTiming.default]] poll. Posts through [[UiDispatch]]. */
final class SessionFeed(session: CamxSession):
  private val stopped       = new AtomicBoolean(false)
  private val interruptPoll = new AtomicReference[() => Unit](() => ())

  def start(dispatch: UiDispatch, publish: SessionState => Unit): Unit =
    import kyo.AllowUnsafe.embrace.danger
    val fiber = Fiber.Unsafe.init(poll(dispatch, publish))
    interruptPoll.set { () =>
      import kyo.AllowUnsafe.embrace.danger
      val _ = fiber.interrupt()
    }

  /** Safe when the feed never started, including after a handler crash before `onStart`. */
  def stop(): Unit =
    val _ = stopped.set(true)
    interruptPoll.get()()

  private def poll(dispatch: UiDispatch, publish: SessionState => Unit): Unit < Async =
    if stopped.get() then ()
    else
      read(dispatch, publish).flatMap { (again: Boolean) =>
        if again then sleep(dispatch, publish) else ()
      }

  private def sleep(dispatch: UiDispatch, publish: SessionState => Unit): Unit < Async =
    Async.sleep(SessionTiming.default.poll).flatMap { (_: Unit) =>
      poll(dispatch, publish)
    }

  private def read(dispatch: UiDispatch, publish: SessionState => Unit): Boolean < Sync =
    session.snapshot.map(state => posted(dispatch, publish, state))

  private def posted(dispatch: UiDispatch, publish: SessionState => Unit, state: SessionState): Boolean =
    dispatch.submit(() => publish(state)) match
      case Right(_)      => true
      case Left(failure) => overloaded(failure)

  private def overloaded(failure: DispatchFailure): Boolean =
    java.lang.System.err.println(failure.toString)
    failure match
      case DispatchFailure.UiOverloaded => true
      case DispatchFailure.UiStopped    =>
        val _ = stopped.set(true)
        false
