package com.worxbend.camx

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.Duration as TestDuration

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer

import com.worxbend.camx.cli.ExitCode
import com.worxbend.camx.protocol.Command
import com.worxbend.camx.protocol.JogVector
import com.worxbend.camx.protocol.Messages
import com.worxbend.camx.session.CamxSession
import com.worxbend.camx.session.Link
import com.worxbend.camx.session.SessionState

import kyo.Abort
import kyo.Absent
import kyo.Async
import kyo.Maybe
import kyo.Present
import kyo.Scope
import kyo.Sync
import kyo.`<`

import munit.FunSuite

/** Process rules that live in [[Main]]. Motion stays on loopback. The signal join uses a fake session, not a camera. */
final class MainTest extends FunSuite:
  override def munitTimeout: TestDuration = TestDuration(120, "s")

  test("a signal joins one STOP and does not treat an interrupt of that wait as done"):
    val probe = new JoinProbe(due = true)
    val _     = Thread.currentThread.interrupt()
    try Main.joinSignaled(probe)
    finally
      val _ = Thread.interrupted()
    assert(probe.enteredUninterrupted)
    assertEquals(probe.stopCalls, 2)

  test("a signal does not STOP a session that background stop would leave alone"):
    val probe = new JoinProbe(due = false)
    val _     = Thread.currentThread.interrupt()
    try Main.joinSignaled(probe)
    finally
      val _ = Thread.interrupted()
    assertEquals(probe.stopCalls, 0)

  test("jog, move, rel, center, and go make no HTTP call and exit 1"):
    val camera = new LoopbackCamera
    try
      MotionVerbs.foreach { verb =>
        camera.clear()
        val finished = runCli(hostArgs(camera.port) ++ verb)
        assertEquals(finished.code, ExitCode.Refused, verb.mkString(" "))
        assertEquals(finished.code, 1)
        assert(finished.stderr.contains(Messages.NotOwned), finished.stderr)
        assertEquals(camera.seen.size, 0, verb.mkString(" "))
      }
    finally camera.close()

  test("an accepted arm prints the watchdog line and does not stop or heartbeat"):
    val camera = new LoopbackCamera
    try
      val finished = runCli(hostArgs(camera.port) :+ "arm")
      assertEquals(finished.code, ExitCode.Accepted, finished.stderr)
      assert(finished.stderr.contains(WatchdogWarning), finished.stderr)
      assert(camera.seen.exists(isArm), camera.seen.mkString("\n"))
      assert(camera.seen.forall(request => !isOp(request, "stop")))
      assert(camera.seen.forall(request => !isOp(request, "heartbeat")))
    finally camera.close()

  private def hostArgs(port: Int): Vector[String] =
    Vector(s"--host=$Loopback", s"--port=$port")

  private def isArm(request: Recorded): Boolean =
    request.method == "POST" && isOp(request, "arm")

  private def isOp(request: Recorded, op: String): Boolean =
    request.body.contains(s""""op":"$op"""")

  private def runCli(args: Vector[String]): Finished =
    val java    = Path.of(System.getProperty("java.home"), "bin", "java").toString
    val command = Vector(
      java,
      "--sun-misc-unsafe-memory-access=allow",
      "--enable-native-access=ALL-UNNAMED",
      "-cp",
      System.getProperty("java.class.path"),
      MainClass,
    ) ++ args
    val builder = new ProcessBuilder(command*)
    val _       = builder.directory(workspace(Path.of("").toAbsolutePath).toFile)
    val process = builder.start()
    val exited  = process.waitFor(90, TimeUnit.SECONDS)
    val stdout  = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    val stderr  = new String(process.getErrorStream.readAllBytes(), StandardCharsets.UTF_8)
    if !exited then
      process.destroyForcibly()
      fail(s"camx did not exit: ${args.mkString(" ")}")
    Finished(process.exitValue(), stdout, stderr)

  private def workspace(dir: Path): Path =
    if Files.exists(dir.resolve(CredentialsRelative)) then dir
    else
      Maybe(dir.getParent) match
        case Present(parent) => workspace(parent)
        case Absent          => dir

  private val Loopback            = "127.0.0.1"
  private val MainClass           = "com.worxbend.camx.Main"
  private val CredentialsRelative = "firmware/include/credentials.h"
  private val WatchdogWarning     =
    "camx: an armed camera latches STOP about 5 s after this process exits, " +
      "because a one-shot process does not heartbeat and does not send STOP."

  private val MotionVerbs: Vector[Vector[String]] =
    Vector(
      Vector("jog", "0.5", "0", "1"),
      Vector("move", "1", "2"),
      Vector("rel", "1", "0"),
      Vector("center"),
      Vector("go", "1"),
    )

end MainTest

private final case class Finished(code: Int, stdout: String, stderr: String) derives CanEqual

private final case class Recorded(method: String, path: String, body: String) derives CanEqual:
  override def toString: String = s"$method $path $body"

/** Loopback stand-in. Records the request line and body, never the bearer. */
private final class LoopbackCamera:
  private val recorded = new AtomicReference(Vector.empty[Recorded])
  private val server   = bind()

  def port: Int = server.getAddress.getPort

  def seen: Vector[Recorded] = recorded.get

  def clear(): Unit =
    val _ = recorded.set(Vector.empty)

  def close(): Unit =
    server.stop(0)

  private def bind(): HttpServer =
    val created = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 8)
    val context = created.createContext("/", exchange => answer(exchange))
    val _       = context
    created.start()
    created

  private def answer(exchange: HttpExchange): Unit =
    val body    = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
    val request = Recorded(exchange.getRequestMethod, exchange.getRequestURI.getPath, body)
    val stored  = recorded.updateAndGet(current => current :+ request)
    val _       = stored
    write(exchange, payload(request))

  private def payload(request: Recorded): String =
    if request.method == "POST" && request.body.contains("\"op\":\"arm\"") then ArmedState else IdleState

  private def write(exchange: HttpExchange, body: String): Unit =
    val bytes = body.getBytes(StandardCharsets.UTF_8)
    exchange.getResponseHeaders.set("Content-Type", "application/json")
    exchange.getResponseHeaders.set("Connection", "close")
    try
      exchange.sendResponseHeaders(200, bytes.length.toLong)
      exchange.getResponseBody.write(bytes)
    finally exchange.close()

  private val Axes =
    """"axes":[{"degrees":1.0,"minimum":-1.0,"maximum":1.0},{"degrees":2.0,"minimum":-2.0,"maximum":2.0}]"""

  private val IdleState =
    s"""{"epoch":7,"seq":1,"result":"ok","armed":false,"referenced":true,"stopped":false,"moving":false,$Axes}"""

  private val ArmedState =
    s"""{"epoch":7,"seq":2,"result":"ok","armed":true,"referenced":true,"stopped":false,"moving":false,$Axes}"""

private final class JoinProbe(due: Boolean) extends CamxSession:
  private val calls      = new AtomicInteger(0)
  private val clearEntry = new AtomicBoolean(false)

  def stopCalls: Int = calls.get

  def enteredUninterrupted: Boolean = clearEntry.get

  override def backgroundStopDue: Boolean < Sync =
    due

  override def stop(): Unit < Async =
    Sync
      .defer {
        val count = calls.incrementAndGet()
        if count == 1 && !Thread.currentThread.isInterrupted then
          val _ = clearEntry.set(true)
        count
      }
      .flatMap { count =>
        if count == 1 then
          val _ = Thread.currentThread.interrupt()
          Abort.panic(new InterruptedException("cut"))
        else ()
      }

  override def snapshot: SessionState < Sync =
    SessionState(Link.Connecting, None, false, false, None, None)

  override def start(): Unit < (Async & Scope) =
    Abort.panic(new IllegalStateException("start"))

  override def close(): Unit < Sync =
    Abort.panic(new IllegalStateException("close"))

  override def onBackground(): Unit < Async =
    Abort.panic(new IllegalStateException("onBackground"))

  override def setJog(vector: JogVector): Unit < Sync =
    Abort.panic(new IllegalStateException(vector.toString))

  override def requestStop(): Unit < Sync =
    Abort.panic(new IllegalStateException("requestStop"))

  override def send(command: Command): Boolean < Async =
    Abort.panic(new IllegalStateException(command.op))
