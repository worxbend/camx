package com.worxbend.camx.transport

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer

import scala.jdk.CollectionConverters.*

import kyo.*

/** One request the fake accepted on the socket. The bearer value is not stored. */
final case class SeenRequest(
    method: String,
    path: String,
    headerNames: Chunk[String],
    contentTypes: Chunk[String],
    contentLengths: Chunk[String],
    body: String,
) derives CanEqual

/** Loopback stand-in. Binds `127.0.0.1` and an ephemeral port. Bad framing is `400`, a wrong bearer is `401`, and every
  * reply sends `Connection: close`.
  */
final class FakeHttpCamera private (
    server: HttpServer,
    recorded: AtomicReference[Chunk[SeenRequest]],
):
  def baseUrl: String = s"http://127.0.0.1:${server.getAddress.getPort.toString}"

  def seen: Chunk[SeenRequest] < Sync = Sync.defer(recorded.get)

object FakeHttpCamera:
  private val Backlog      = 8
  private val MaxBodyBytes = 768

  private val BadRequest   = """{"error":"bad_request"}"""
  private val Unauthorized = """{"error":"unauthorized"}"""
  private val NotFound     = """{"error":"not_found"}"""

  def open(expected: String): FakeHttpCamera < (Sync & Scope) =
    Abort.run[IOException](bind(expected)).map(opened)

  private def bind(expected: String): FakeHttpCamera < (Sync & Scope & Abort[IOException]) =
    val recorded = AtomicReference(Chunk.empty[SeenRequest])
    Scope
      .acquireRelease(Abort.catching[IOException](Sync.defer(start(expected, recorded))))(stop)
      .map(server => FakeHttpCamera(server, recorded))

  private def opened(result: Result[IOException, FakeHttpCamera]): FakeHttpCamera < Abort[Nothing] =
    result match
      case Result.Success(camera) => camera
      case Result.Failure(error)  => Abort.panic(error)
      case Result.Panic(defect)   => Abort.panic(defect)

  private def start(expected: String, recorded: AtomicReference[Chunk[SeenRequest]]): HttpServer =
    val server  = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, 0), Backlog)
    val context = server.createContext("/", exchange => answer(exchange, expected, recorded))
    val _       = context
    server.start()
    server

  private def stop(server: HttpServer): Unit < Sync =
    Sync.defer(server.stop(0))

  private def answer(
      exchange: HttpExchange,
      expected: String,
      recorded: AtomicReference[Chunk[SeenRequest]],
  ): Unit =
    val request        = record(exchange)
    val stored         = recorded.updateAndGet(_.append(request))
    val _              = stored
    val (status, body) = decide(request, bearerMatches(exchange.getRequestHeaders, expected))
    write(exchange, status, body)

  private def record(exchange: HttpExchange): SeenRequest =
    val headers = exchange.getRequestHeaders
    SeenRequest(
      method = exchange.getRequestMethod,
      path = exchange.getRequestURI.getPath,
      headerNames = names(headers),
      contentTypes = values(headers, "Content-Type"),
      contentLengths = values(headers, "Content-Length"),
      body = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8),
    )

  private def decide(request: SeenRequest, authorized: Boolean): (Int, String) =
    if rejected(request) then (400, BadRequest)
    else if !authorized then (401, Unauthorized)
    else accepted(request)

  private def accepted(request: SeenRequest): (Int, String) =
    (request.method, request.path) match
      case ("GET", "/api/state")                                               => (200, state("ok"))
      case ("POST", "/api/command") if request.body.contains("\"op\":\"arm\"") =>
        (409, state("not_referenced"))
      case ("POST", "/api/command")                                            => (200, state("ok"))
      case _                                                                   => (404, NotFound)

  private def rejected(request: SeenRequest): Boolean =
    digitIn(request.headerNames) ||
      named(request.headerNames, "Upgrade") ||
      named(request.headerNames, "Transfer-Encoding") ||
      named(request.headerNames, "Expect") ||
      request.contentTypes.exists(value => value.toLowerCase.contains("charset")) ||
      request.body.getBytes(StandardCharsets.UTF_8).length > MaxBodyBytes ||
      rejectedGetLength(request)

  private def digitIn(headerNames: Chunk[String]): Boolean =
    headerNames.exists(name => name.exists(_.isDigit))

  private def named(headerNames: Chunk[String], expected: String): Boolean =
    headerNames.exists(_.equalsIgnoreCase(expected))

  private def rejectedGetLength(request: SeenRequest): Boolean =
    request.method == "GET" &&
      request.contentLengths.nonEmpty &&
      (request.contentLengths.size != 1 || request.contentLengths(0) != "0")

  private def bearerMatches(headers: Headers, expected: String): Boolean =
    val found = values(headers, "Authorization")
    found.size == 1 && found(0) == s"Bearer $expected"

  private def names(headers: Headers): Chunk[String] =
    Chunk.from(headers.keySet.asScala.toSeq)

  private def values(headers: Headers, name: String): Chunk[String] =
    val matched = headers.asScala.collect {
      case (key, list) if key.equalsIgnoreCase(name) => list.asScala.toSeq
    }
    Chunk.from(matched.flatten)

  private def state(result: String): String =
    s"""{"epoch":7,"seq":1,"result":"$result","armed":false,"referenced":true,"stopped":false,"moving":false,"axes":[{"degrees":1.0,"minimum":-1.0,"maximum":1.0},{"degrees":2.0,"minimum":-2.0,"maximum":2.0}]}"""

  private def write(exchange: HttpExchange, status: Int, body: String): Unit =
    val bytes = body.getBytes(StandardCharsets.UTF_8)
    exchange.getResponseHeaders.set("Content-Type", "application/json")
    exchange.getResponseHeaders.set("Connection", "close")
    try
      exchange.sendResponseHeaders(status, bytes.length.toLong)
      exchange.getResponseBody.write(bytes)
    finally exchange.close()
