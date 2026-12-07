package com.worxbend.camx.spike.glyphora

import io.worxbend.tui.runtime.RenderThread

import java.util.concurrent.RejectedExecutionException

/** Why an update from outside the render thread did not reach the UI. */
enum DispatchFailure:

  /** The runner that owned the captured loop has retired; nothing will ever drain it again. */
  case UiStopped

  /** The loop already holds its admission limit of pending callbacks; the update was not queued. */
  case UiOverloaded

/** The one door from a foreign thread (a Kyo fiber, a socket reader) into glyphora's render thread.
  *
  * Built from `RenderThread.capture()` called on the render thread itself (in `TuiApp.onStart`), so the destination is
  * this run's loop and never a guess. `RenderLoop.execute` signals retirement with `false` and overload with a thrown
  * `RejectedExecutionException`; both become a [[DispatchFailure]] the caller must handle.
  */
final class UiDispatch(owner: RenderThread.RenderLoop):

  def submit(update: () => Unit): Either[DispatchFailure, Unit] =
    try Either.cond(owner.execute(update()), (), DispatchFailure.UiStopped)
    catch case _: RejectedExecutionException => Left(DispatchFailure.UiOverloaded)
