package com.worxbend.camx.transport

import com.worxbend.camx.protocol.{ApiToken, Reply}
import com.worxbend.camx.session.Transport

import kyo.*

/** One scoped client. Connect and request budgets are 2 seconds. Redirects, auto filters, and retries stay off. The
  * bearer is read only in this file. A timeout is `Reply.Timeout`. Any other HTTP failure is `Reply.Failed` with the
  * exception class name: the message contains the request.
  */
object KyoHttpTransport:
  private val RequestTimeout = 2.seconds
  private val Json           = "application/json"
  private val ContentType    = "Content-Type"

  private type TextResponse = HttpResponse["body" ~ String]

  def open(baseUrl: String, token: ApiToken): Transport < (Async & Scope) =
    for
      _      <- useNio
      client <- HttpClient.init()
    yield Live(baseUrl, token, client)

  /** `kyo.net.backend` is read once, at first net use. Setting it here covers a test JVM that has no `Main`. */
  private def useNio: Unit < Sync =
    Sync.defer {
      val _ = java.lang.System.setProperty("kyo.net.backend", "nio")
    }

  private final class Live(baseUrl: String, token: ApiToken, client: HttpClient) extends Transport:
    def readState(): Reply < Async =
      exchange(HttpClient.getTextResponse(s"$baseUrl/api/state", failOnError = false))

    def command(body: String): Reply < Async =
      exchange(post(body))

    override def toString: String = "KyoHttpTransport"

    private def post(body: String): TextResponse < (Async & Abort[HttpException]) =
      HttpClient.postTextResponse(
        s"$baseUrl/api/command",
        body,
        headers = Seq(ContentType -> Json),
        failOnError = false,
      )

    private def exchange(call: TextResponse < (Async & Abort[HttpException])): Reply < Async =
      Abort.run[HttpException](HttpClient.let(client)(HttpClient.withConfig(config)(call))).map(asReply)

    private def config: HttpClientConfig =
      HttpClientConfig()
        .timeout(RequestTimeout)
        .connectTimeout(RequestTimeout)
        .followRedirects(false)
        .withoutAutoFilters
        .filter(HttpFilter.client.bearerAuth(token.secret))

    private def asReply(outcome: Result[HttpException, TextResponse]): Reply < Async =
      outcome match
        case Result.Success(response) => Reply.parse(response.status.code, response.fields.body)
        case Result.Failure(error)    => classify(error)
        case Result.Panic(defect)     => Abort.panic(defect)

    private def classify(error: HttpException): Reply =
      error match
        case _: HttpTimeoutException | _: HttpConnectTimeoutException => Reply.Timeout
        case other                                                    => Reply.Failed(other.getClass.getName)
