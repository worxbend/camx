package com.worxbend.camx.transport

import java.net.InetAddress
import java.net.ServerSocket

import com.worxbend.camx.protocol.{ApiToken, Reply, ResultCode}
import com.worxbend.camx.session.Transport

import kyo.*
import kyo.AllowUnsafe.embrace.danger

import munit.FunSuite

final class KyoHttpTransportTest extends FunSuite:
  private val Secret = "test-token"
  private val Wrong  = "wrong-token"

  test("GET state is a 200 State and the request has no bad framing"):
    val (reply, requests) = run(exchange(Secret)(_.readState()))
    assertState(reply, 200, ResultCode.Ok)
    assert(reply.accepted)
    assertEquals(requests.size, 1)
    assertFraming(requests(0), "GET", "/api/state")
    assert(requests(0).body.isEmpty)

  test("POST sends application/json and a 409 state is not accepted"):
    val body              = """{"op":"arm","epoch":7,"seq":1}"""
    val (reply, requests) = run(exchange(Secret)(_.command(body)))
    assertState(reply, 409, ResultCode.NotReferenced)
    assert(!reply.accepted)
    assertEquals(requests.size, 1)
    assertFraming(requests(0), "POST", "/api/command")
    assertEquals(requests(0).contentTypes.size, 1)
    assertEquals(requests(0).contentTypes(0), "application/json")
    assertEquals(requests(0).body, body)

  test("two commands after Connection close are two requests"):
    val stop                = """{"op":"stop"}"""
    val beat                = """{"op":"heartbeat","epoch":7,"seq":1}"""
    val (replies, requests) = run {
      for
        camera    <- FakeHttpCamera.open(Secret)
        transport <- KyoHttpTransport.open(camera.baseUrl, issued(Secret))
        first     <- transport.command(stop)
        second    <- transport.command(beat)
        seen      <- camera.seen
      yield (Chunk(first, second), seen)
    }
    assertEquals(requests.size, 2)
    assertEquals(requests(0).body, stop)
    assertEquals(requests(1).body, beat)
    assert(replies.forall(_.accepted))

  test("a wrong token is Unauthorized and is not retried"):
    val (reply, requests) = run {
      for
        camera    <- FakeHttpCamera.open(Secret)
        transport <- KyoHttpTransport.open(camera.baseUrl, issued(Wrong))
        reply     <- transport.readState()
        seen      <- camera.seen
      yield (reply, seen)
    }
    assertEquals(reply, Reply.Unauthorized)
    assertEquals(requests.size, 1)
    assert(!reply.toString.contains(Secret))
    assert(!reply.toString.contains(Wrong))

  test("a body over 768 bytes is Failed and is not retried"):
    val body              = "x" * 769
    val (reply, requests) = run(exchange(Secret)(_.command(body)))
    assertEquals(reply, Reply.Failed("Unexpected reply (HTTP 400)"))
    assertEquals(requests.size, 1)
    assert(!reply.toString.contains(body))

  test("a silent server is Timeout once within 3 seconds"):
    val silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    try
      val url              = s"http://127.0.0.1:${silent.getLocalPort.toString}"
      val (reply, elapsed) = run {
        for
          stopwatch <- Clock.stopwatch
          current   <- KyoHttpTransport.open(url, issued(Secret)).flatMap(_.readState())
          duration  <- stopwatch.elapsed
        yield (current, duration.toMillis)
      }
      assertEquals(reply, Reply.Timeout)
      val withinBudget     = elapsed >= 1500L && elapsed < 3000L
      assert(withinBudget)
      assert(!reply.toString.contains(Secret))
    finally silent.close()

  test("a refused connection is Failed with the exception class and no request text"):
    val port  = closedPort()
    val url   = s"http://127.0.0.1:${port.toString}"
    val reply = run(KyoHttpTransport.open(url, issued(Secret)).flatMap(_.readState()))
    reply match
      case Reply.Failed(reason) =>
        assert(reason.startsWith("kyo."))
        assert(reason.endsWith("Exception"))
        assert(!reason.contains(Secret))
        assert(!reason.contains("Bearer"))
        assert(!reason.contains("Authorization"))
        assert(!reason.contains(url))
      case other                =>
        fail(other.getClass.getName)

  private def exchange(raw: String)(call: Transport => Reply < Async) =
    for
      camera    <- FakeHttpCamera.open(raw)
      transport <- KyoHttpTransport.open(camera.baseUrl, issued(raw))
      reply     <- call(transport)
      seen      <- camera.seen
    yield (reply, seen)

  private def assertState(reply: Reply, status: Int, result: ResultCode): Unit =
    reply match
      case Reply.State(code, device) =>
        assertEquals(code, status)
        assertEquals(device.result, result)
        assertEquals(device.epoch.toLong, 7L)
      case other                     =>
        fail(other.getClass.getName)

  private def assertFraming(request: SeenRequest, method: String, path: String): Unit =
    assertEquals(request.method, method)
    assertEquals(request.path, path)
    request.headerNames.foreach { name =>
      assert(!name.exists(_.isDigit))
      assert(!name.equalsIgnoreCase("Upgrade"))
      assert(!name.equalsIgnoreCase("Transfer-Encoding"))
      assert(!name.equalsIgnoreCase("Expect"))
    }
    request.contentTypes.foreach(value => assert(!value.toLowerCase.contains("charset")))
    if method == "GET" then
      val lengths = request.contentLengths
      assert(lengths.size == 0 || (lengths.size == 1 && lengths(0) == "0"))

  private def issued(raw: String): ApiToken =
    ApiToken.fromUntrusted(raw).fold(error => fail(error.toString), identity)

  private def closedPort(): Int =
    val socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    val port   = socket.getLocalPort
    socket.close()
    port

  private def run[A](effect: A < (Async & Scope)): A =
    KyoApp.Unsafe.runAndBlock(8.seconds)(effect) match
      case Result.Success(value) => value
      case Result.Failure(error) => fail(error.getClass.getName)
      case Result.Panic(defect)  => fail(defect.getClass.getName)
