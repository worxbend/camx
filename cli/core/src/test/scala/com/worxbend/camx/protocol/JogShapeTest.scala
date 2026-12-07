package com.worxbend.camx.protocol

import munit.FunSuite

final class JogShapeTest extends FunSuite:
  test("jog shaping: dead zone, clamp, snap"):
    assertEquals(JogVector.shapeJog(0.1, 0.05), JogVector.Zero)
    assertEquals(JogVector.shapeJog(1.0, 0.0), jog(1.0, 0.0))
    assertEquals(JogVector.shapeJog(3.0, 0.0), jog(1.0, 0.0))
    assertEquals(JogVector.shapeJog(0.0, -1.0), jog(0.0, -1.0))
    assertEquals(JogVector.shapeJog(0.17, 0.0).tilt, JogComponent.Zero)
    (0 until 200).foreach { index =>
      val vector = JogVector.shapeJog(math.cos(index * 0.1) * (index / 200.0), math.sin(index * 0.1) * (index / 200.0))
      assertLegal(vector.pan)
      assertLegal(vector.tilt)
    }

  test("jog shaping locks a nearly straight drag to one axis"):
    assertEquals(JogVector.shapeJog(0.9, 0.2).tilt, JogComponent.Zero)
    assertEquals(JogVector.shapeJog(-0.15, 0.8).pan, JogComponent.Zero)
    val diagonal = JogVector.shapeJog(0.6, 0.6)
    assert(diagonal.pan.toDouble > 0.0 && diagonal.tilt.toDouble > 0.0)

  private def jog(pan: Double, tilt: Double): JogVector =
    val panComponent  = JogComponent(pan).fold(error => fail(error.toString), identity)
    val tiltComponent = JogComponent(tilt).fold(error => fail(error.toString), identity)
    JogVector(panComponent, tiltComponent)

  private def assertLegal(component: JogComponent): Unit =
    val magnitude = math.abs(component.toDouble)
    assert(component.isZero || (magnitude >= 0.025 && magnitude <= 1.0), s"component ${component.toDouble}")
