package com.worxbend.camx.protocol

import munit.FunSuite

final class CommandEncodeTest extends FunSuite:
  test("encodes the oracle bodies, including STOP with no epoch"):
    assertEquals(CommandJson.encode(Command.Stop), Right("""{"op":"stop"}"""))
    assertEquals(encode(Command.Arm(epoch(12346), seq(1))), """{"op":"arm","epoch":12346,"seq":1}""")
    assertEquals(encode(Command.Heartbeat(epoch(7), seq(3))), """{"op":"heartbeat","epoch":7,"seq":3}""")
    assertEquals(
      encode(Command.Jog(epoch(12346), seq(4), jog(0.5, -1.0))),
      """{"op":"jog","epoch":12346,"seq":4,"pan":0.5,"tilt":-1.0}""",
    )
    assertEquals(
      encode(Command.Reference(epoch(1), seq(2), Command.Angles(0.0, 12.5))),
      """{"op":"reference","epoch":1,"seq":2,"pan":0.0,"tilt":12.5}""",
    )
    assertEquals(
      encode(Command.Center(epoch(1), seq(2), Command.Modifiers(None, WhenBusy.Refuse))),
      """{"op":"center","epoch":1,"seq":2}""",
    )
    val speed = Scale(0.25).fold(error => fail(error.toString), identity)
    assertEquals(
      encode(Command.Motion(epoch(1), seq(2), Command.MotionPatch(Some(speed), None, None))),
      """{"op":"motion","epoch":1,"seq":2,"speed":0.25}""",
    )
    assertEquals(
      encode(Command.PresetMove(epoch(1), seq(2), slot(3), Command.Modifiers(None, WhenBusy.Refuse))),
      """{"op":"preset_move","epoch":1,"seq":2,"slot":3}""",
    )
    assertEquals(
      encode(Command.PresetClear(epoch(1), seq(2), slot(7))),
      """{"op":"preset_clear","epoch":1,"seq":2,"slot":7}""",
    )
    val name  = preset("Desk wide")
    assertEquals(
      encode(Command.PresetSave(epoch(1), seq(2), slot(0), Some(name))),
      """{"op":"preset_save","epoch":1,"seq":2,"slot":0,"name":"Desk wide"}""",
    )
    val half  = Scale(0.5).fold(error => fail(error.toString), identity)
    assertEquals(
      encode(
        Command.Relative(epoch(12346), seq(2), Command.Angles(1.0, 0.0), Command.Modifiers(None, WhenBusy.Refuse))
      ),
      """{"op":"relative","epoch":12346,"seq":2,"pan":1.0,"tilt":0.0}""",
    )
    assertEquals(
      encode(
        Command.Relative(epoch(1), seq(3), Command.Angles(-0.25, 2.0), Command.Modifiers(Some(half), WhenBusy.Refuse))
      ),
      """{"op":"relative","epoch":1,"seq":3,"pan":-0.25,"tilt":2.0,"speed":0.5}""",
    )
    assertEquals(
      encode(Command.Move(epoch(1), seq(2), Command.Angles(1.0, 2.0), Command.Modifiers(None, WhenBusy.Retarget))),
      """{"op":"move","epoch":1,"seq":2,"pan":1.0,"tilt":2.0,"retarget":true}""",
    )

  test("settings and motion encode the posted fields, and an empty patch is refused"):
    val posted = Command.emptySettings.copy(panSteps = Some(4096L), panInverted = Some(true))
    assertEquals(
      encode(Command.Settings(epoch(1), seq(2), posted)),
      """{"op":"settings","epoch":1,"seq":2,"pan_steps":4096,"pan_inverted":true}""",
    )
    val accel  = Scale(0.5).fold(error => fail(error.toString), identity)
    val jerk   = Scale(1.0).fold(error => fail(error.toString), identity)
    assertEquals(
      encode(Command.Motion(epoch(1), seq(2), Command.MotionPatch(None, Some(accel), Some(jerk)))),
      """{"op":"motion","epoch":1,"seq":2,"accel":0.5,"jerk":1}""",
    )
    assert(CommandJson.encode(Command.Motion(epoch(1), seq(2), Command.MotionPatch(None, None, None))).isLeft)
    assert(CommandJson.encode(Command.Settings(epoch(1), seq(2), Command.emptySettings)).isLeft)

  test("refuses, before send, seq 0, seq past the max, a bad name, slot 8, scale 0.01"):
    assert(CommandJson.encode(Command.Arm(epoch(1), seq(0))).isLeft)
    assert(Seq(4294967296L).isLeft)
    assert(PresetName("say \"hi\"").isLeft)
    assert(PresetName("back\\slash").isLeft)
    assert(PresetName("seventeen chars!!").isLeft)
    assert(Slot(8).isLeft)
    assert(Scale(0.01).isLeft)

  test("epoch and seq 4294967295 round-trip"):
    val max = 4294967295L
    assertEquals(
      encode(Command.Arm(epoch(max), seq(max))),
      """{"op":"arm","epoch":4294967295,"seq":4294967295}""",
    )

  test("the encoder emits no backslash, NaN, Infinity, or a fractional seq"):
    val saved = encode(Command.PresetSave(epoch(1), seq(2), slot(0), Some(preset("Desk wide"))))
    assert(!saved.contains("\\"))
    assert(!saved.contains("NaN"))
    assert(!saved.contains("Infinity"))
    assert(saved.contains("\"seq\":2"))
    assert(!saved.contains("\"seq\":2."))
    assert(CommandJson.encode(Command.Reference(epoch(1), seq(1), Command.Angles(Double.NaN, 0.0))).isLeft)
    assert(CommandJson.encode(Command.Reference(epoch(1), seq(1), Command.Angles(Double.PositiveInfinity, 0.0))).isLeft)
    assert(JogComponent(Double.NaN).isLeft)
    assert(Scale(Double.PositiveInfinity).isLeft)

  private def encode(command: Command): String =
    CommandJson.encode(command).fold(error => fail(error.toString), identity)

  private def epoch(raw: Long): Epoch =
    Epoch(raw).fold(error => fail(error.toString), identity)

  private def seq(raw: Long): Seq =
    Seq(raw).fold(error => fail(error.toString), identity)

  private def slot(raw: Int): Slot =
    Slot(raw).fold(error => fail(error.toString), identity)

  private def preset(text: String): PresetName =
    PresetName(text).fold(error => fail(error.toString), identity)

  private def jog(pan: Double, tilt: Double): JogVector =
    val panComponent  = JogComponent(pan).fold(error => fail(error.toString), identity)
    val tiltComponent = JogComponent(tilt).fold(error => fail(error.toString), identity)
    JogVector(panComponent, tiltComponent)
