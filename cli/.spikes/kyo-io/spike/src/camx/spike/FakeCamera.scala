package camx.spike

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

import kyo.*

/** What the fake saw: enough to prove the wire shape the firmware's strict parser demands. */
final case class RecordedRequest(method: String, path: String, contentTypes: List[String], headerNames: Set[String], body: String)

/** A loopback stand-in for the firmware: same codes, same bodies, same token check, and `Connection: close` on every
  * reply like the ESP32. Every mutating test targets it.
  */
final class FakeCamera private (server: HttpServer, recorded: AtomicReference[Chunk[RecordedRequest]]):
  def baseUrl: String = s"http://127.0.0.1:${server.getAddress.getPort}"

  def requests(using Frame): Chunk[RecordedRequest] < Sync = Sync.defer(recorded.get)

object FakeCamera:
  private val Backlog = 8

  private val StateJson =
    """{"result":"%s","epoch":7,"seq":1,"armed":false,"referenced":true,"stopped":false,"moving":false,""" +
      """"axes":[{"steps":0,"degrees":12.5,"target":12.5},{"steps":0,"degrees":-3.0,"target":-3.0}],"presets":[]}"""

  def init(expectedToken: ApiToken)(using Frame): FakeCamera < (Sync & Scope & Abort[IOException]) =
    val recorded = AtomicReference(Chunk.empty[RecordedRequest])
    Scope
      .acquireRelease(Abort.catching[IOException](Sync.defer {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, 0), Backlog)
        server.createContext("/", exchange => respond(exchange, expectedToken, recorded))
        server.start()
        server
      }))(server => Sync.defer(server.stop(0)))
      .map(FakeCamera(_, recorded))

  private def respond(exchange: HttpExchange, token: ApiToken, recorded: AtomicReference[Chunk[RecordedRequest]]): Unit =
    val request = record(exchange)
    val _ = recorded.updateAndGet(_.append(request))
    val (code, body) = reply(request, exchange.getRequestHeaders.getFirst("Authorization") == s"Bearer ${token.secret}")
    val bytes        = body.getBytes(StandardCharsets.UTF_8)
    exchange.getResponseHeaders.set("Content-Type", "application/json")
    exchange.getResponseHeaders.set("Connection", "close")
    exchange.sendResponseHeaders(code, bytes.length.toLong)
    exchange.getResponseBody.write(bytes)
    exchange.close()

  private def record(exchange: HttpExchange): RecordedRequest =
    val headers = exchange.getRequestHeaders
    RecordedRequest(
      method = exchange.getRequestMethod,
      path = exchange.getRequestURI.getPath,
      contentTypes = Maybe(headers.get("Content-Type")).fold(List.empty[String])(_.asScala.toList),
      headerNames = headers.keySet.asScala.toSet,
      body = String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8),
    )

  private def reply(request: RecordedRequest, isAuthorized: Boolean): (Int, String) =
    (request.method, request.path) match
      case _ if !isAuthorized                                                    => (401, """{"error":"unauthorized"}""")
      case ("GET", "/api/state")                                                 => (200, StateJson.format("ok"))
      case ("POST", "/api/command") if request.contentTypes != List("application/json") => (400, StateJson.format("invalid"))
      case ("POST", "/api/command") if request.body.contains("\"op\":\"arm\"")   => (409, StateJson.format("not_referenced"))
      case ("POST", "/api/command")                                              => (200, StateJson.format("ok"))
      case _                                                                     => (404, """{"error":"not_found"}""")
end FakeCamera
