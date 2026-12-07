package com.worxbend.camx.spike.glyphora

import io.worxbend.tui.core.Size
import io.worxbend.tui.testsupport.Pilot
import kyo.millis

class CounterSpikeAppSuite extends munit.FunSuite:

  private val screen = Size(40, 10)

  /** A feed that never ticks, so key-driven assertions see exact values. */
  private val silentFeed: TickFeed = (_, _) => () => ()

  test("a Kyo fiber feeds the counter through the render thread"):
    val app = CounterSpikeApp(KyoTicker(20L.millis))
    Pilot.using(screen)(backend => app.runWith(backend)) { pilot =>
      pilot.waitUntil("three Kyo ticks to render")(app.countNow >= 3L)
      pilot.waitUntil("the count to appear on screen")(pilot.screenText.contains("Count: "))
      pilot.press("q")
      assert(pilot.awaitTermination())
    }

  test("the + binding adds ten and q quits"):
    val app = CounterSpikeApp(silentFeed)
    Pilot.using(screen)(backend => app.runWith(backend)) { pilot =>
      pilot.waitForIdle().press("+").waitForIdle()
      assertEquals(app.countNow, CounterSpikeApp.Bump)
      assert(pilot.screenText.contains("Count: 10"), pilot.screenText)
      pilot.press("q")
      assert(pilot.awaitTermination())
    }

  test("j press holds and j release lets go"):
    val app = CounterSpikeApp(silentFeed)
    Pilot.using(screen)(backend => app.runWith(backend)) { pilot =>
      pilot.waitForIdle().press("j").waitForIdle()
      assert(app.isHeld, pilot.screenText)
      assert(pilot.screenText.contains("jog: HELD"), pilot.screenText)
      pilot.release("j").waitForIdle()
      assert(!app.isHeld, pilot.screenText)
      pilot.press("q")
      assert(pilot.awaitTermination())
    }
