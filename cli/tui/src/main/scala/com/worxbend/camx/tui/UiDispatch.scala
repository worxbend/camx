package com.worxbend.camx.tui

import java.util.concurrent.RejectedExecutionException

import io.worxbend.tui.runtime.RenderThread

/** Why a snapshot from the feed did not reach the render thread. */
enum DispatchFailure derives CanEqual:

  /** The run has retired. Further posts will not be drawn. */
  case UiStopped

  /** The render queue is at its admission limit. The update was not queued. */
  case UiOverloaded

/** The door from the feed fiber onto this run's render thread.
  *
  * `RenderLoop.execute` returns false when the loop has retired and throws `RejectedExecutionException` at capacity.
  * Both become a [[DispatchFailure]]. Any other failure propagates.
  */
final class UiDispatch(owner: RenderThread.RenderLoop):

  def submit(update: () => Unit): Either[DispatchFailure, Unit] =
    try Either.cond(owner.execute(update()), (), DispatchFailure.UiStopped)
    catch case _: RejectedExecutionException => Left(DispatchFailure.UiOverloaded)
