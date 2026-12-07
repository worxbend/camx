package com.worxbend.camx.discovery

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets

import kyo.*
import kyo.AllowUnsafe.embrace.danger

import munit.FunSuite

final class UdpBeaconListenerTest extends FunSuite:
  test("a datagram sent to 127.0.0.1 on port 47800 comes back with that source"):
    val payload = """{"camx":1,"name":"loop"}"""
    val seen    = run {
      Fiber.init(UdpBeaconListener.listen(800.millis)).map { fiber =>
        Async.sleep(100.millis).andThen(Sync.defer(send(payload)).andThen(fiber.get))
      }
    }
    val mine    = seen.filter(datagram => ascii(datagram.payload) == payload)
    assertEquals(mine.size, 1)
    assertEquals(mine(0).sourceHost, "127.0.0.1")

  test("two datagrams 200 ms apart both return and the listen stays open at least 600 ms"):
    val first   = """{"camx":1,"name":"one"}"""
    val second  = """{"camx":1,"name":"two"}"""
    val started = java.lang.System.nanoTime()
    val seen    = run {
      Fiber.init(UdpBeaconListener.listen(800.millis)).map { fiber =>
        Async
          .sleep(100.millis)
          .andThen(Sync.defer(send(first)))
          .andThen(Async.sleep(200.millis))
          .andThen(Sync.defer(send(second)))
          .andThen(fiber.get)
      }
    }
    val elapsed = java.lang.System.nanoTime() - started
    assert(seen.exists(datagram => ascii(datagram.payload) == first))
    assert(seen.exists(datagram => ascii(datagram.payload) == second))
    assert(elapsed >= MinimumOpenNanos, s"elapsedNs=$elapsed")

  private val MinimumOpenNanos = 600_000_000L

  private def send(payload: String): Unit =
    val socket = new DatagramSocket()
    try
      val bytes  = payload.getBytes(StandardCharsets.US_ASCII)
      val packet = new DatagramPacket(bytes, bytes.length, InetAddress.getLoopbackAddress, 47800)
      socket.send(packet)
    finally socket.close()

  private def ascii(payload: Chunk[Byte]): String =
    payload.foldLeft(new StringBuilder)((builder, byte) => builder.append(byte.toChar)).result()

  private def run[A](effect: A < (Async & Scope)): A =
    KyoApp.Unsafe.runAndBlock(5.seconds)(effect) match
      case Result.Success(value) => value
      case Result.Failure(error) => fail(error.getClass.getName)
      case Result.Panic(defect)  => fail(defect.getClass.getName)
