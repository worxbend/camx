package com.worxbend.camx.spike.glyphora

import kyo.millis

/** Own `main` rather than `TuiApp.main`, which discards `args`: a real CLI parses them before deciding to open a TUI.
  */
object Main:

  private val TickPeriodMillis: Long = 200L

  def main(args: Array[String]): Unit =
    val _   = args
    val app = CounterSpikeApp(KyoTicker(TickPeriodMillis.millis))
    app.run() match
      case Right(())   => ()
      case Left(error) =>
        System.err.println(s"camx-spike: ${error.message}")
        sys.exit(1)
