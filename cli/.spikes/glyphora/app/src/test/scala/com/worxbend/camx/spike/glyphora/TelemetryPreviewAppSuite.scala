package com.worxbend.camx.spike.glyphora

import io.worxbend.tui.core.Size
import io.worxbend.tui.testsupport.Pilot

class TelemetryPreviewAppSuite extends munit.FunSuite:

  private val snapshot = TelemetryPreviewApp.Snapshot(
    host = "127.0.0.1",
    panDegrees = 12.5,
    tiltDegrees = -3.0,
    rssiHistory = Seq(40L, 42L, 45L, 41L),
    fields = Seq("state" -> "ARMED", "fw" -> "1.3.0"),
  )

  test("the dashboard shows gauges, table rows and key hints"):
    val app = TelemetryPreviewApp(snapshot)
    Pilot.using(Size(80, 14))(backend => app.runWith(backend)) { pilot =>
      val screen = pilot.waitForIdle().screenText
      Seq("12.5°", "-3.0°", "ARMED", "1.3.0", "motors armed", "pan -", "127.0.0.1").foreach { expected =>
        assert(screen.contains(expected), s"missing '$expected' in:\n$screen")
      }
      pilot.press("q")
      assert(pilot.awaitTermination())
    }
