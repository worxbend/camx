package com.worxbend.camx.protocol

/** Normalised jog speeds. Equality is exact, so a renewal of the same vector does not restart the profile. */
final case class JogVector(pan: JogComponent, tilt: JogComponent) derives CanEqual:
  def isZero: Boolean = pan.isZero && tilt.isZero

  /** Chebyshev distance: `max(|dPan|, |dTilt|)`. */
  def distance(other: JogVector): Double =
    math.max(math.abs(pan.toDouble - other.pan.toDouble), math.abs(tilt.toDouble - other.tilt.toDouble))

object JogVector:
  val Zero: JogVector = JogVector(JogComponent.Zero, JogComponent.Zero)

  /** protocol.md 5. Dead zone `0.15`, axis lock `0.4`, then steps of `1/20`. The keyboard path does not call this. */
  def shapeJog(x: Double, y: Double): JogVector =
    val radius = math.hypot(x, y)
    if !radius.isFinite || radius <= DeadZone then Zero
    else shaped(x, y, radius)

  private val DeadZone = 0.15
  private val AxisLock = 0.4

  private def shaped(x: Double, y: Double, radius: Double): JogVector =
    val clamped = math.min(radius, 1.0)
    val scale   = (clamped - DeadZone) / (1.0 - DeadZone) / radius
    val pan     = if math.abs(x) < AxisLock * math.abs(y) then 0.0 else x * scale
    val tilt    = if math.abs(y) < AxisLock * math.abs(x) then 0.0 else y * scale
    JogVector(JogComponent.snap(pan), JogComponent.snap(tilt))
