package com.worxbend.camx.protocol

/** Session generation. `0` is rejected. The live camera reports values above `Int.MaxValue`, so this is a `Long`. */
opaque type Epoch = Long

object Epoch:
  val Min: Long = 1L
  val Max: Long = 4294967295L

  def apply(raw: Long): Either[ProtocolError, Epoch] =
    if raw < Min || raw > Max then Left(ProtocolError.EpochOutOfRange(raw))
    else Right(raw)

  extension (epoch: Epoch) def toLong: Long = epoch

  given CanEqual[Epoch, Epoch] = CanEqual.derived
