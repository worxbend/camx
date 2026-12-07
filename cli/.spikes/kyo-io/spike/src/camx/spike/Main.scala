package camx.spike

import kyo.*

/** `state <url> kyo|jdk` reads the real camera (GET only); `beacons <seconds>` listens; `selftest` uses loopback. */
object Main extends KyoApp:
  private val DefaultCredentials = Path("..", "..", "..", "firmware", "include", "credentials.h")

  // kyo-net resolves its backend once, at first use. Naming NIO up front skips the io_uring/epoll probe, whose
  // fallback otherwise logs a WARN line to stderr on every start (it would land on top of a TUI frame).
  val _ = java.lang.System.setProperty("kyo.net.backend", "nio")

  run {
    args.toList match
      case List("state", url, "kyo") => readState(url, KyoHttpProbe.fetchState(url, _))
      case List("state", url, "jdk") => JdkHttpProbe.init.map(jdk => readState(url, jdk.fetchState(url, _)))
      case List("beacons", seconds)  => listen(seconds.toIntOption.getOrElse(0))
      case List("selftest")          => selfTest
      case _                         => Abort.fail("usage: state <url> kyo|jdk | beacons <seconds> | selftest")
  }

  private def readState(url: String, fetch: ApiToken => CameraState < (Async & Abort[ProbeError])) =
    for
      token <- ApiToken.load(DefaultCredentials)
      state <- fetch(token)
      _     <- Console.printLine(s"$url -> ${state.summary}")
    yield ()

  private def listen(seconds: Int) =
    BeaconListener.listen(seconds).map { sightings =>
      Console.printLine(s"${sightings.size} beacon(s) in ${seconds}s").andThen(
        Kyo.foreachDiscard(sightings)(seen =>
          Console.printLine(s"  ${seen.source} name=${seen.beacon.name} fw=${seen.beacon.fw} http=${seen.beacon.http}")
        )
      )
    }

  private def selfTest =
    SelfTest.run.map { checks =>
      Kyo.foreachDiscard(checks)(check => Console.printLine(check.line)).andThen {
        val failed = checks.count(!_.passed)
        if failed == 0 then Console.printLine(s"selftest: ${checks.size} checks passed")
        else Abort.fail(s"selftest: $failed of ${checks.size} checks failed")
      }
    }
end Main
