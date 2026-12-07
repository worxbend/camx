package com.worxbend.camx.spike

import kyo.*

/** Ticks every 200 ms for one second, then shows a deadline turning into a typed error.
  *
  * Usage: `kyo-spike [expected-ticks]`. Exit 0 on success, 1 when a [[SpikeError]] reaches the edge.
  */
object Main extends KyoApp:

  private val TickPeriod: Duration      = 200.millis
  private val TickWindow: Duration      = 1.second
  private val DefaultExpectedTicks: Int = 5
  private val ReplyDeadline: Duration   = 300.millis
  private val SlowReplyDelay: Duration  = 2.seconds
  private val ExitFailure: Int          = 1

  run(Abort.recover[SpikeError](report)(program))

  private def program: Unit < (Async & Abort[SpikeError]) =
    for
      expected <- expectedTicks
      ticks    <- Ticker.countTicks(TickPeriod, TickWindow).map(Ticker.requireTicks(expected))
      _        <- Console.printLine(s"ticks in ${TickWindow.show}: $ticks")
      outcome  <- Abort.run[SpikeError](Reply.await(ReplyDeadline)(Async.sleep(SlowReplyDelay).andThen("late reply")))
      _        <- Console.printLine(describe(outcome))
    yield ()

  private def expectedTicks: Int < Abort[SpikeError] =
    args.headMaybe match
      case Absent       => DefaultExpectedTicks
      case Present(raw) => Abort.get(raw.toIntOption.toRight(SpikeError.InvalidArgument(raw)))

  private def describe(outcome: Result[SpikeError, String]): String = outcome match
    case Result.Success(reply) => s"reply: $reply"
    case Result.Failure(error) => s"typed failure: ${error.message}"
    case Result.Panic(cause)   => s"defect: ${cause.getMessage}"

  /** Prints the error for the operator and sets the exit code. A panic is not recovered here: it stays a defect and
    * KyoApp reports it with its stack.
    */
  private def report(error: SpikeError): Unit < Sync =
    Console.printLineErr(s"kyo-spike: ${error.message}").andThen {
      // Unsafe: the exit code is the CLI's contract with its shell, and KyoApp exposes `exit` only behind AllowUnsafe.
      Sync.Unsafe.defer(exit(ExitFailure))
    }
end Main
