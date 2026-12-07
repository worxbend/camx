package com.worxbend.camx.protocol

import com.worxbend.camx.discovery.Beacon

import kyo.Chunk

import munit.FunSuite

final class BeaconParseTest extends FunSuite:
  private val valid =
    """{"camx":1,"model":"CAMX Mini","name":"camx-mini","id":"a1b2c3d4e5f6","fw":"camx-mini-1.1.0","api":1,"api_minor":1,"http":80}"""

  test("parses a firmware beacon"):
    assertEquals(
      parse(valid),
      Some(expected("192.168.1.40", 80, 1)),
    )

  test("rejects other beacon versions"):
    assertEquals(parse(valid.replace("\"camx\":1", "\"camx\":2")), None)
    assertEquals(parse(valid.replace("\"camx\":1", "\"camx\":\"1\"")), None)
    assertEquals(parse(valid.replace("\"camx\":1,", "")), None)

  test("rejects garbage and non-ASCII"):
    assertEquals(parse(""), None)
    assertEquals(parse("hello"), None)
    assertEquals(parse("[1,2,3]"), None)
    assertEquals(parse("""{"camx":1"""), None)
    assertEquals(Beacon.parseBeacon(Chunk[Byte](-1, 0, 123), "10.0.0.1"), None)

  test("rejects a bad id or port"):
    assertEquals(parse(valid.replace("a1b2c3d4e5f6", "A1B2C3D4E5F6")), None)
    assertEquals(parse(valid.replace("a1b2c3d4e5f6", "a1b2c3")), None)
    assertEquals(parse(valid.replace("\"http\":80", "\"http\":0")), None)
    assertEquals(parse(valid.replace("\"http\":80", "\"http\":70000")), None)

  test("rejects a payload over 256 bytes"):
    val big = valid.replace("camx-mini\"", "camx-mini" + "x" * 200 + "\"")
    assert(big.length > 256)
    assertEquals(parse(big), None)

  test("host comes from the datagram, port from http"):
    val beacon = Beacon.parseBeacon(bytes(valid.replace("\"http\":80", "\"http\":8080")), "10.0.0.9")
    assertEquals(beacon.map(_.host), Some("10.0.0.9"))
    assertEquals(beacon.map(_.port.toInt), Some(8080))

  test("api_minor absent defaults to 0"):
    val beacon = parse(valid.replace(",\"api_minor\":1", ""))
    assertEquals(beacon.map(_.apiMinor), Some(0))

  private def parse(text: String): Option[Beacon] =
    Beacon.parseBeacon(bytes(text), "192.168.1.40")

  private def bytes(text: String): Chunk[Byte] =
    Chunk.from(text.getBytes(java.nio.charset.StandardCharsets.US_ASCII))

  private def expected(host: String, port: Int, apiMinor: Int): Beacon =
    val id   = DeviceId("a1b2c3d4e5f6").fold(error => fail(error.toString), identity)
    val http = Port(port).fold(error => fail(error.toString), identity)
    Beacon(id, "camx-mini", "CAMX Mini", "camx-mini-1.1.0", host, http, api = 1, apiMinor = apiMinor)
