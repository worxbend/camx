package com.worxbend.camx.spike.glyphora

import kyo.{<, Abort, AllowUnsafe, Async, Duration, Fiber, Loop, Sync}

/** A running background feed; [[stop]] is idempotent and safe from any thread. */
trait RunningFeed:
  def stop(): Unit

/** Something outside glyphora that pushes ticks into the UI. */
trait TickFeed:
  def start(dispatch: UiDispatch, onTick: () => Unit): RunningFeed

/** A Kyo fiber that sleeps `period` and then hands `onTick` to the render thread, forever.
  *
  * The fiber ends on its own with `Abort[DispatchFailure]` the first time the UI refuses an update, so a feed whose app
  * has quit never spins. `stop()` interrupts it; Kyo honours that at the next `Async.sleep` safepoint.
  */
final class KyoTicker(period: Duration) extends TickFeed:

  def start(dispatch: UiDispatch, onTick: () => Unit): RunningFeed =
    import AllowUnsafe.embrace.danger // integration seam: glyphora's onStart is the unsafe edge of the Kyo world
    val fiber = Fiber.Unsafe.init(ticks(dispatch, onTick))
    () =>
      val _ = fiber.interrupt()

  private def ticks(dispatch: UiDispatch, onTick: () => Unit): Nothing < (Async & Abort[DispatchFailure]) =
    Loop.forever {
      Async.sleep(period).andThen(Sync.defer(dispatch.submit(onTick))).map(delivered => Abort.get(delivered))
    }
