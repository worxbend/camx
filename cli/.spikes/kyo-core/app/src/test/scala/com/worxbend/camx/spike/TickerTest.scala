package com.worxbend.camx.spike

import kyo.*
import kyo.test.*

class TickerTest extends Test[Any]:

  private val Period: Duration = 200.millis

  /** Advances virtual time one period at a time, fencing on the re-armed sleeper so each step runs exactly one tick. */
  private def stepPeriods(control: Clock.TimeControl, periods: Int): Unit < Async =
    Kyo.foreachDiscard(1 to periods)(_ => control.advance(Period).andThen(control.awaitPendingSleepers(1)))

  "renewEvery" - {
    "ticks once per period while its scope is open" in {
      Clock.withTimeControl { control =>
        AtomicInt.init(0).map { ticks =>
          Scope
            .run {
              Ticker
                .renewEvery(Period)(ticks.incrementAndGet.unit)
                .andThen(control.awaitPendingSleepers(1))
                .andThen(stepPeriods(control, 4))
            }
            .andThen(ticks.get)
            .map(count => assert(count == 5))
        }
      }
    }

    "stops ticking once its scope closes" in {
      Clock.withTimeControl { control =>
        AtomicInt.init(0).map { ticks =>
          Scope
            .run(Ticker.renewEvery(Period)(ticks.incrementAndGet.unit).andThen(control.awaitPendingSleepers(1)))
            .andThen(ticks.get)
            .map { atClose =>
              control.advance(Period * 5).andThen(ticks.get).map(later => assert(later == atClose))
            }
        }
      }
    }
  }

  "requireTicks" - {
    "passes the count through when it meets the expectation" in {
      assert(Abort.run(Ticker.requireTicks(5)(6)).eval == Result.succeed(6))
    }

    "fails with TooFewTicks below the expectation" in {
      assert(Abort.run(Ticker.requireTicks(5)(3)).eval == Result.fail(SpikeError.TooFewTicks(5, 3)))
    }
  }
end TickerTest
