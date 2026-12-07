package com.worxbend.camx.spike

import kyo.*

/** Periodic renewal: an action on a fixed cadence that lives exactly as long as the enclosing [[Scope]]. */
object Ticker:

  /** Starts `tick` every `period` on a background fiber. Closing the enclosing scope interrupts the fiber and waits
    * until it has stopped, so no tick runs after the scope ends.
    */
  def renewEvery(period: Duration)(tick: => Unit < Sync): Unit < (Sync & Scope) =
    Scope.acquireRelease(Clock.repeatAtInterval(period)(tick))(_.interruptAwait).unit

  /** Runs a counting tick every `period` for `window`, then answers how many ticks ran. */
  def countTicks(period: Duration, window: Duration): Int < Async =
    AtomicInt.init(0).map { ticks =>
      Scope.run(renewEvery(period)(ticks.incrementAndGet.unit).andThen(Async.sleep(window))).andThen(ticks.get)
    }

  /** Passes `observed` through, or fails with [[SpikeError.TooFewTicks]] when it is below `expected`. */
  def requireTicks(expected: Int)(observed: Int): Int < Abort[SpikeError] =
    Abort.when(observed < expected)(SpikeError.TooFewTicks(expected, observed)).andThen(observed)
end Ticker
