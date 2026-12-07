package com.worxbend.camx.session

// The duration units (`millis`, `second`) are extensions on `kyo`'s package.
import kyo.*

/** Cadence of the session loop. There is no default argument; [[SessionTiming.default]] is the protocol's set. */
final case class SessionTiming(
    tick: Duration,
    poll: Duration,
    heartbeat: Duration,
    jogRenew: Duration,
    jogSettle: Duration,
    jogSettleMax: Duration,
    idlePoll: Duration,
    reaim: Double,
) derives CanEqual

object SessionTiming:
  val default: SessionTiming =
    SessionTiming(
      tick = 50.millis,
      poll = 700.millis,
      heartbeat = 1.second,
      jogRenew = 200.millis,
      jogSettle = 120.millis,
      jogSettleMax = 400.millis,
      idlePoll = 150.millis,
      reaim = 0.5,
    )
