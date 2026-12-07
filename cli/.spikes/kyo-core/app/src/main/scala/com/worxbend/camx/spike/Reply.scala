package com.worxbend.camx.spike

import kyo.*

/** Waiting on a remote answer with a deadline that fails as a domain error, not as a bare `Timeout`. */
object Reply:

  /** Answers `reply`, or fails with [[SpikeError.DeadlineExceeded]] once `deadline` passes. The late computation is
    * interrupted, not left running.
    */
  def await[A](deadline: Duration)(reply: => A < Async): A < (Async & Abort[SpikeError]) =
    Async.timeoutWithError(deadline, Result.Failure(SpikeError.DeadlineExceeded(deadline)))(reply)
end Reply
