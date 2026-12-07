package com.worxbend.camx.protocol

/** One jog axis: `0`, or a finite magnitude from `0.025` to `1`. The sign is kept. */
opaque type JogComponent = Double

object JogComponent:
  val Zero: JogComponent   = 0.0
  private val MinMagnitude = 0.025
  private val MaxMagnitude = 1.0

  def apply(raw: Double): Either[ProtocolError, JogComponent] =
    if !raw.isFinite then Left(ProtocolError.NonFinite("jog"))
    else if raw == 0.0 || inRange(raw) then Right(raw)
    else Left(ProtocolError.JogOutOfRange(raw))

  /** protocol.md 5: `round(clamp(v, -1, 1) * 20) / 20`, then anything under `0.025` becomes `0`. */
  private[protocol] def snap(raw: Double): JogComponent =
    apply(step(raw)) match
      case Right(component) => component
      case Left(_)          => Zero

  extension (component: JogComponent)
    def toDouble: Double = component
    def isZero: Boolean  = component == 0.0

  given CanEqual[JogComponent, JogComponent] = CanEqual.derived

  private def inRange(raw: Double): Boolean =
    val magnitude = math.abs(raw)
    magnitude >= MinMagnitude && magnitude <= MaxMagnitude

  private def step(raw: Double): Double =
    val clamped = math.max(-1.0, math.min(1.0, raw))
    val rounded = java.lang.Math.round(clamped * 20.0).toDouble / 20.0
    if math.abs(rounded) < MinMagnitude then 0.0 else rounded
