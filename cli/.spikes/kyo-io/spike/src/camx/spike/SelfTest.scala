package camx.spike

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

import kyo.*

/** Everything mutating, against [[FakeCamera]] on loopback only: both HTTP clients, the command codec, the 2 s budget. */
object SelfTest:
  private val FakeToken   = ApiToken.unsafeFromString("spike-fake-token-0123456789")
  private val WrongToken  = ApiToken.unsafeFromString("spike-wrong-token-0000000000")
  private val OkState     = CameraState("ok", armed = false, referenced = true, Chunk(AxisState(12.5), AxisState(-3.0)))
  private val DeadlineMs  = 3000L
  private val ListenQueue = 1

  def run(using Frame): Chunk[SelfCheck] < (Async & Scope & Abort[IOException]) =
    for
      fake    <- FakeCamera.init(FakeToken)
      jdk     <- JdkHttpProbe.init
      codec   <- Sync.defer(encodingChecks)
      reads   <- readChecks(fake.baseUrl, jdk)
      writes  <- writeChecks(fake, jdk)
      serial  <- sequentialPostChecks(fake.baseUrl, jdk)
      silence <- silentServerChecks(jdk)
      upgrade <- http2UpgradeCheck(fake)
    yield codec ++ reads ++ writes ++ serial ++ silence ++ Chunk(upgrade)

  private def encodingChecks(using Frame): Chunk[SelfCheck] =
    Chunk(
      expectJson(CameraCommand.Stop(), """{"op":"stop"}"""),
      expectJson(CameraCommand.Arm(12346, 1), """{"op":"arm","epoch":12346,"seq":1}"""),
      expectJson(CameraCommand.Relative(12346, 2, 1.0, 0.0, Absent), """{"op":"relative","epoch":12346,"seq":2,"pan":1.0,"tilt":0.0}"""),
      expectJson(CameraCommand.Relative(1, 3, -0.25, 2.0, Present(0.5)), """{"op":"relative","epoch":1,"seq":3,"pan":-0.25,"tilt":2.0,"speed":0.5}"""),
    )

  private def expectJson(command: CameraCommand, expected: String)(using Frame): SelfCheck =
    val actual = Json.encode[CameraCommand](command)
    SelfCheck(s"encode $expected", actual == expected, actual)

  private def readChecks(baseUrl: String, jdk: JdkHttpProbe)(using Frame): Chunk[SelfCheck] < Async =
    for
      kyoOk   <- attempt(KyoHttpProbe.fetchState(baseUrl, FakeToken))
      jdkOk   <- attempt(jdk.fetchState(baseUrl, FakeToken))
      kyoDeny <- attempt(KyoHttpProbe.fetchState(baseUrl, WrongToken))
      jdkDeny <- attempt(jdk.fetchState(baseUrl, WrongToken))
    yield Chunk(
      SelfCheck("kyo-http GET state", kyoOk == Result.succeed(OkState), kyoOk.toString),
      SelfCheck("jdk GET state", jdkOk == Result.succeed(OkState), jdkOk.toString),
      SelfCheck("kyo-http wrong token -> Unauthorized", kyoDeny == Result.fail(ProbeError.Unauthorized), kyoDeny.toString),
      SelfCheck("jdk wrong token -> Unauthorized", jdkDeny == Result.fail(ProbeError.Unauthorized), jdkDeny.toString),
    )

  private def writeChecks(fake: FakeCamera, jdk: JdkHttpProbe)(using Frame): Chunk[SelfCheck] < Async =
    val relative = Json.encode[CameraCommand](CameraCommand.Relative(7, 2, 1.0, 0.0, Absent))
    val arm      = Json.encode[CameraCommand](CameraCommand.Arm(7, 3))
    for
      kyoPost  <- attempt(KyoHttpProbe.sendCommand(fake.baseUrl, FakeToken, relative))
      jdkPost  <- attempt(jdk.sendCommand(fake.baseUrl, FakeToken, arm))
      requests <- fake.requests
    yield
      val posts = requests.filter(_.method == "POST")
      Chunk(
        SelfCheck("kyo-http POST 200 ok", kyoPost.map(_.result) == Result.succeed("ok"), kyoPost.toString),
        SelfCheck("jdk POST 409 -> not_referenced", jdkPost.map(_.result) == Result.succeed("not_referenced"), jdkPost.toString),
        SelfCheck("POST bodies verbatim", posts.map(_.body) == Chunk(relative, arm), posts.map(_.body).toString),
        SelfCheck("exactly one Content-Type: application/json", posts.forall(_.contentTypes == List("application/json")), posts.map(_.contentTypes).toString),
        SelfCheck("no header name has a digit", requests.forall(_.headerNames.forall(!_.exists(_.isDigit))), requests.map(_.headerNames).toString),
      )
    end for
  end writeChecks

  /** The firmware closes after every reply; a pooled client must not hand a closed connection to the next POST. */
  private def sequentialPostChecks(baseUrl: String, jdk: JdkHttpProbe)(using Frame): Chunk[SelfCheck] < Async =
    val seqs = Chunk.from(10L to 14L)
    for
      kyoResults <- Kyo.foreach(seqs)(_ =>
        attempt(KyoHttpProbe.sendCommand(baseUrl, FakeToken, Json.encode[CameraCommand](CameraCommand.Stop())))
      )
      jdkResults <- Kyo.foreach(seqs)(_ =>
        attempt(jdk.sendCommand(baseUrl, FakeToken, Json.encode[CameraCommand](CameraCommand.Stop())))
      )
    yield Chunk(
      SelfCheck("kyo-http 5 sequential POSTs over Connection: close", kyoResults.forall(_.isSuccess), kyoResults.toString),
      SelfCheck("jdk 5 sequential POSTs over Connection: close", jdkResults.forall(_.isSuccess), jdkResults.toString),
    )

  /** Evidence for forcing HTTP/1.1: what a default `java.net.http` client puts on a plain-http request. */
  private def http2UpgradeCheck(fake: FakeCamera)(using Frame): SelfCheck < (Async & Scope) =
    for
      client   <- Scope.acquire(Sync.defer(java.net.http.HttpClient.newHttpClient()))
      request   = java.net.http.HttpRequest.newBuilder(java.net.URI.create(s"${fake.baseUrl}/probe-default")).build()
      _        <- Async.fromCompletionStage(client.sendAsync(request, java.net.http.HttpResponse.BodyHandlers.discarding()))
      requests <- fake.requests
    yield
      val names = requests.filter(_.path == "/probe-default").flatMap(_.headerNames)
      SelfCheck("default jdk client sends a digit header (HTTP2-Settings)", names.exists(_.exists(_.isDigit)), names.toString)

  /** A listener that completes the TCP handshake and never answers: only the request timeout can end the call. */
  private def silentServerChecks(jdk: JdkHttpProbe)(using Frame): Chunk[SelfCheck] < (Async & Scope & Abort[IOException]) =
    Scope.acquire(Abort.catching[IOException](Sync.defer(ServerSocket(0, ListenQueue, InetAddress.getLoopbackAddress)))).map {
      silent =>
        val url = s"http://127.0.0.1:${silent.getLocalPort}"
        for
          kyoTimed <- timed(KyoHttpProbe.fetchState(url, FakeToken))
          jdkTimed <- timed(jdk.fetchState(url, FakeToken))
        yield Chunk(timeoutCheck("kyo-http", kyoTimed), timeoutCheck("jdk", jdkTimed))
    }

  private def timeoutCheck(client: String, outcome: (Result[ProbeError, CameraState], Long)): SelfCheck =
    val (result, elapsedMs) = outcome
    val isTransport         = result match
      case Result.Failure(ProbeError.Transport(_, _)) => true
      case _                                          => false
    SelfCheck(s"$client silent server -> Transport within ${DeadlineMs}ms", isTransport && elapsedMs < DeadlineMs, s"$result after ${elapsedMs}ms")

  private def timed(call: CameraState < (Async & Abort[ProbeError]))(using
      Frame
  ): (Result[ProbeError, CameraState], Long) < Async =
    for
      stopwatch <- Clock.stopwatch
      result    <- attempt(call)
      elapsed   <- stopwatch.elapsed
    yield (result, elapsed.toMillis)

  private def attempt(call: CameraState < (Async & Abort[ProbeError]))(using
      Frame
  ): Result[ProbeError, CameraState] < Async =
    Abort.run[ProbeError](call)
end SelfTest
