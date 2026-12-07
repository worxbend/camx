package com.worxbend.camx.protocol

/** A motion scale or per-move speed. Finite, from `0.05` to `1` inclusive. */
opaque type Scale = Double

object Scale:
  val Min: Double = 0.05
  val Max: Double = 1.0

  def apply(raw: Double): Either[ProtocolError, Scale] =
    if !raw.isFinite then Left(ProtocolError.NonFinite("scale"))
    else if raw < Min || raw > Max then Left(ProtocolError.ScaleOutOfRange(raw))
    else Right(raw)

  extension (scale: Scale) def toDouble: Double = scale

  given CanEqual[Scale, Scale] = CanEqual.derived
