package com.worxbend.camx.spike

import kyo.*

/** Why a spike step failed. A closed set, so every caller handles each case by name. */
enum SpikeError derives CanEqual:

  /** The expected-tick argument was not a whole number. */
  case InvalidArgument(raw: String)

  /** The reply did not arrive within `deadline`. */
  case DeadlineExceeded(deadline: Duration)

  /** The renewal fiber ran `observed` times where the window needs at least `expected`. */
  case TooFewTicks(expected: Int, observed: Int)

  /** One line for an operator. */
  def message: String = this match
    case InvalidArgument(raw)            => s"expected ticks must be a whole number, got '$raw'"
    case DeadlineExceeded(deadline)      => s"no reply within ${deadline.show}"
    case TooFewTicks(expected, observed) => s"expected at least $expected ticks, saw $observed"
end SpikeError
