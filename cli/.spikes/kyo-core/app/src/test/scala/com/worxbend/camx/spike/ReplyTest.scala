package com.worxbend.camx.spike

import kyo.*
import kyo.test.*

class ReplyTest extends Test[Any]:

  private val Deadline: Duration = 300.millis

  "await" - {
    "answers a reply that arrives before the deadline" in {
      Abort.run(Reply.await(Deadline)("ok")).map(outcome => assert(outcome == Result.succeed("ok")))
    }

    "fails with DeadlineExceeded when no reply arrives" in {
      Clock.withTimeControl { control =>
        Fiber.init(Abort.run(Reply.await(Deadline)(Async.never[String]))).map { pending =>
          control
            .awaitPendingSleepers(1)
            .andThen(control.advance(Deadline))
            .andThen(pending.get)
            .map(outcome => assert(outcome == Result.fail(SpikeError.DeadlineExceeded(Deadline))))
        }
      }
    }
  }
end ReplyTest
