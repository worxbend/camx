package com.worxbend.camx.discovery

import java.time.Instant

import com.worxbend.camx.protocol.{DeviceId, Port}

import kyo.{Absent, Chunk, Present}

import munit.FunSuite

final class RegistryTest extends FunSuite:
  private val origin = Instant.EPOCH

  test("a beacon expires at 5 s and not at 4999 ms"):
    val seen = DeviceRegistry.empty.onBeacon(beacon("192.168.1.5"), origin)
    assertEquals(seen.expire(origin.plusMillis(4999)).devices.size, 1)
    assertEquals(seen.expire(origin.plusMillis(5000)).devices.size, 0)

  test("a new beacon refreshes host and last-seen"):
    val refreshed = DeviceRegistry.empty
      .onBeacon(beacon("192.168.1.5"), origin)
      .onBeacon(beacon("192.168.1.6"), origin.plusMillis(4000))
      .expire(origin.plusMillis(8000))
    val device    = only(refreshed.devices)
    assertEquals(device.host, "192.168.1.6")
    assertEquals(device.lastSeen.map(_.toEpochMilli), Some(4000L))

  test("manual devices never expire, and port 80 is omitted"):
    val kept   = DeviceRegistry.empty.addManual("10.0.0.7", Port.Http).expire(origin.plusMillis(1_000_000))
    val device = only(kept.devices)
    assertEquals(device.baseUrl, "http://10.0.0.7")
    assertEquals(device.lastSeen, None)
    assertEquals(device.key, "ip:10.0.0.7:80")

  test("a non-80 manual port stays in the base url"):
    val port   = Port(8080).fold(error => fail(error.toString), identity)
    val kept   = DeviceRegistry.empty.addManual("10.0.0.8", port).expire(origin.plusMillis(1_000_000))
    val device = only(kept.devices)
    assertEquals(device.baseUrl, "http://10.0.0.8:8080")
    assertEquals(device.key, "ip:10.0.0.8:8080")

  test("manual address parsing trims, defaults, and rejects"):
    assertParsed(" 192.168.0.20 ", "192.168.0.20", 80)
    assertParsed("10.0.0.1:8080", "10.0.0.1", 8080)
    assertParsed("010.000.000.001", "010.000.000.001", 80)
    assertParsed("10.0.0.1:00080", "10.0.0.1", 80)
    assertRejected("10.0.0")
    assertRejected("10.0.0.256")
    assertRejected("10.0.0.1:0")
    assertRejected("10.0.0.1:65536")
    assertRejected("10.0.0.1:000080")
    assertRejected("camx.local")
    assertRejected("10.0.0.1:80:1")

  private def beacon(host: String): Beacon =
    val id = DeviceId("a1b2c3d4e5f6").fold(error => fail(error.toString), identity)
    Beacon(id, "cam-a1b2c3d4e5f6", "CAMX Mini", "fw", host, Port.Http, api = 1, apiMinor = 0)

  private def only(devices: Chunk[FoundDevice]): FoundDevice =
    assertEquals(devices.size, 1)
    devices.headMaybe match
      case Present(device) => device
      case Absent          => fail("expected one device")

  private def assertParsed(input: String, host: String, port: Int): Unit =
    val parsed = ManualAddress.parseManualAddress(input)
    val http   = Port(port).fold(error => fail(error.toString), identity)
    assertEquals(parsed.map(_._1), Some(host))
    assertEquals(parsed.map(_._2), Some(http))

  private def assertRejected(input: String): Unit =
    assertEquals(ManualAddress.parseManualAddress(input), None)
