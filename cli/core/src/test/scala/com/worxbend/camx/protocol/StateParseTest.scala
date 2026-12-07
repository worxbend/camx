package com.worxbend.camx.protocol

import java.nio.file.Files
import java.nio.file.Path

import munit.FunSuite

final class StateParseTest extends FunSuite:
  test("parses a firmware state, rejects an error object, parses the sample file"):
    val parsed = StateJson.parse(firmwareBody).fold(error => fail(error.toString), identity)
    assertEquals(parsed.epoch.toLong, 4021L)
    assertEquals(parsed.seq.toLong, 7L)
    assertEquals(parsed.axes.pan.degrees, 12.5)
    assertEquals(parsed.axes.tilt.maximum, 50.0)
    assertEquals(parsed.lastPose.pan, 1.5)
    assertEquals(parsed.presets(slot(0)).name, "Desk")
    assertEquals(parsed.presets(slot(7)).name, "")
    assert(StateJson.parse("""{"error":"unauthorized"}""").isLeft)
    assert(
      StateJson
        .parse(
          """{"epoch":1,"seq":1,"armed":false,"referenced":false,"stopped":false,"moving":false,"axes":[{"degrees":0,"minimum":0,"maximum":1}]}"""
        )
        .isLeft
    )

    val minimal = StateJson.parse(minimalBody).fold(error => fail(error.toString), identity)
    assertEquals(minimal.firmware, "")
    assertEquals(minimal.api, 1)
    assertEquals(minimal.apiMinor, 0)
    assertEquals(minimal.result, ResultCode.Ok)
    assertEquals(minimal.isJogging, false)
    assertEquals(minimal.fault, FaultCode.Ok)
    assertEquals(minimal.isStorageOk, true)
    assertEquals(minimal.motion, MotionScales(1.0, 1.0, 1.0))
    assertEquals(minimal.axes.pan.target, 1.0)
    assertEquals(minimal.axes.pan.speed, 0.0)
    assertEquals(minimal.lastPose.isValid, false)
    assertEquals(minimal.presets(slot(0)).isValid, false)

    val sample = Files.readString(Path.of("docs", "research", "sample-state-1.2.0.json"))
    val camera = StateJson.parse(sample).fold(error => fail(error.toString), identity)
    assertEquals(camera.firmware, "camx-mini-1.2.0")
    assertEquals(camera.epoch.toLong, 102426358L)
    assertEquals(camera.seq.toLong, 0L)
    assertEquals(camera.axes.tilt.maximum, 50.0)
    assertEquals(camera.presets(slot(0)).isValid, true)
    assertEquals(camera.presets(slot(7)).isValid, false)
    assertEquals(camera.axes.pan.degrees, 0.0)

  test("an unknown result, an unknown fault, and an extra key stay a state; nine presets do not"):
    val parsed = StateJson.parse(unknownBody)
    assert(parsed.isRight)
    val device = parsed.fold(error => fail(error.toString), identity)
    assertEquals(device.result, ResultCode.Other("sensor_hot"))
    assertEquals(device.fault, FaultCode.Other("coil_hot"))
    assert(StateJson.parse(ninePresetBody).isLeft)

  test("epoch and seq 4294967295 round-trip"):
    val body   =
      """{"epoch":4294967295,"seq":4294967295,"armed":false,"referenced":false,"stopped":false,"moving":false,"axes":[{"degrees":0,"minimum":-1,"maximum":1},{"degrees":0,"minimum":-1,"maximum":1}]}"""
    val parsed = StateJson.parse(body).fold(error => fail(error.toString), identity)
    assertEquals(parsed.epoch.toLong, 4294967295L)
    assertEquals(parsed.seq.toLong, 4294967295L)
    assert(StateJson.parse(body.replace("\"epoch\":4294967295", "\"epoch\":0")).isLeft)

  private def slot(raw: Int): Slot =
    Slot(raw).fold(error => fail(error.toString), identity)

  private val firmwareBody =
    """{"firmware":"camx-mini-1.1.0","api":1,"api_minor":1,"result":"ok","epoch":4021,"seq":7,
      "armed":true,"referenced":true,"stopped":false,"moving":false,"jogging":false,"queued":false,
      "fault":"ok","commissioned":false,"storage_ok":true,"settings_dirty":false,"eta":0.000,
      "motion":{"speed":1.000000,"accel":1.000000,"jerk":1.000000},"axes":[
      {"degrees":12.5,"target":12.5,"steps":100,"velocity":0.0,"accel_now":0.0,"motor_steps":4096.0,
       "reduction":5.0,"minimum":-170.0,"maximum":170.0,"speed":30.0,"acceleration":10.0,"jerk":80.0,"inverted":false},
      {"degrees":-3.25,"target":-3.25,"steps":-20,"velocity":0.0,"accel_now":0.0,"motor_steps":4096.0,
       "reduction":5.0,"minimum":-30.0,"maximum":50.0,"speed":30.0,"acceleration":10.0,"jerk":80.0,"inverted":false}],
      "max_tick_gap_us":300,"max_tick_cost_us":20,"timing_faults":0,
      "last_pose":{"valid":true,"pan":1.5,"tilt":-2.0},
      "presets":[{"valid":true,"pan":10.0,"tilt":5.0,"name":"Desk"},{"valid":false,"pan":0,"tilt":0,"name":""}]}"""

  private val unknownBody =
    """{"epoch":1,"seq":1,"result":"sensor_hot","fault":"coil_hot","future":1,"armed":false,"referenced":false,"stopped":false,"moving":false,"axes":[{"degrees":0,"minimum":-1,"maximum":1},{"degrees":0,"minimum":-1,"maximum":1}]}"""

  private val ninePresetBody =
    val slot = """{"valid":false,"pan":0,"tilt":0,"name":""}"""
    val nine = List.fill(9)(slot).mkString("[", ",", "]")
    val axes = """[{"degrees":0,"minimum":-1,"maximum":1},{"degrees":0,"minimum":-1,"maximum":1}]"""
    s"""{"epoch":1,"seq":1,"armed":false,"referenced":false,"stopped":false,"moving":false,"axes":$axes,"presets":$nine}"""

  private val minimalBody =
    """{"epoch":3,"seq":1,"armed":false,"referenced":true,"stopped":false,"moving":false,"axes":[{"degrees":1.0,"minimum":-1,"maximum":1},{"degrees":2.0,"minimum":-2,"maximum":2}]}"""
