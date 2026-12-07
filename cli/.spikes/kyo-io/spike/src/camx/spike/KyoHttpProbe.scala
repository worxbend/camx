package camx.spike

import kyo.*

/** Camera calls through kyo-http: one 2 s budget for connect and for the whole exchange, no retry, no redirects. */
object KyoHttpProbe:
  private val RequestTimeout = 2.seconds

  def fetchState(baseUrl: String, token: ApiToken)(using Frame): CameraState < (Async & Abort[ProbeError]) =
    exchange(token)(HttpClient.getTextResponse(s"$baseUrl/api/state", failOnError = false))

  def sendCommand(baseUrl: String, token: ApiToken, commandJson: String)(using
      Frame
  ): CameraState < (Async & Abort[ProbeError]) =
    exchange(token)(
      HttpClient.postTextResponse(
        s"$baseUrl/api/command",
        commandJson,
        headers = Seq("Content-Type" -> "application/json"),
        failOnError = false,
      )
    )

  private def exchange(token: ApiToken)(
      call: HttpResponse["body" ~ String] < (Async & Abort[HttpException])
  )(using Frame): CameraState < (Async & Abort[ProbeError]) =
    Abort.run[HttpException](HttpClient.withConfig(config(token))(call)).map {
      case Result.Success(reply) => StatusReply.interpret(reply.status.code, reply.fields.body)
      case Result.Failure(error) => Abort.fail(ProbeError.Transport(error.getClass.getSimpleName, error.getMessage))
      case Result.Panic(defect)  => Abort.panic(defect)
    }

  private def config(token: ApiToken): HttpClientConfig =
    HttpClientConfig()
      .timeout(RequestTimeout)
      .connectTimeout(RequestTimeout)
      .followRedirects(false)
      .withoutAutoFilters
      .filter(HttpFilter.client.bearerAuth(token.secret))
end KyoHttpProbe
