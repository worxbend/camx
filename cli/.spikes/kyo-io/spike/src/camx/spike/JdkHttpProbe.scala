package camx.spike

import java.net.URI
import java.net.http.HttpClient as JdkClient
import java.net.http.HttpRequest as JdkRequest
import java.net.http.HttpResponse as JdkResponse
import java.time.Duration as JavaDuration
import java.util.concurrent.CompletionException

import kyo.*

/** Camera calls through `java.net.http`, suspended in Kyo. HTTP/1.1 is forced: the default HTTP/2 upgrade adds an
  * `HTTP2-Settings` header, and the firmware rejects any header name containing a digit.
  */
final class JdkHttpProbe private (client: JdkClient):
  import JdkHttpProbe.RequestTimeout

  def fetchState(baseUrl: String, token: ApiToken)(using Frame): CameraState < (Async & Abort[ProbeError]) =
    exchange(authorized(s"$baseUrl/api/state", token).GET().build())

  def sendCommand(baseUrl: String, token: ApiToken, commandJson: String)(using
      Frame
  ): CameraState < (Async & Abort[ProbeError]) =
    exchange(
      authorized(s"$baseUrl/api/command", token)
        .header("Content-Type", "application/json")
        .POST(JdkRequest.BodyPublishers.ofString(commandJson))
        .build()
    )

  private def authorized(url: String, token: ApiToken): JdkRequest.Builder =
    JdkRequest.newBuilder(URI.create(url)).timeout(RequestTimeout).header("Authorization", s"Bearer ${token.secret}")

  private def exchange(request: JdkRequest)(using Frame): CameraState < (Async & Abort[ProbeError]) =
    Sync
      .defer(client.sendAsync(request, JdkResponse.BodyHandlers.ofString()).handle(JdkHttpProbe.settle))
      .map(Async.fromCompletionStage(_))
      .map {
        case Right(reply)  => StatusReply.interpret(reply.statusCode, reply.body)
        case Left(failure) => Abort.fail(failure)
      }
end JdkHttpProbe

object JdkHttpProbe:
  private val RequestTimeout: JavaDuration = JavaDuration.ofSeconds(2)

  /** A scoped client: `java.net.http.HttpClient` is `AutoCloseable` since JDK 21, so the scope owns its threads. */
  def init(using Frame): JdkHttpProbe < (Sync & Scope) =
    Scope
      .acquire(
        Sync.defer(
          JdkClient
            .newBuilder()
            .version(JdkClient.Version.HTTP_1_1)
            .connectTimeout(RequestTimeout)
            .followRedirects(JdkClient.Redirect.NEVER)
            .build()
        )
      )
      .map(JdkHttpProbe(_))

  /** `fromCompletionStage` turns a failed stage into a panic; settling it first keeps transport failures typed. */
  private def settle(
      reply: JdkResponse[String],
      failure: Throwable,
  ): Either[ProbeError, JdkResponse[String]] =
    Maybe(failure) match
      case Absent         => Right(reply)
      case Present(error) =>
        val cause = rootCause(error)
        Left(ProbeError.Transport(cause.getClass.getSimpleName, String.valueOf(cause.getMessage)))

  private def rootCause(error: Throwable): Throwable = error match
    case wrapped: CompletionException => Maybe(wrapped.getCause).getOrElse(wrapped)
    case direct                       => direct
end JdkHttpProbe
