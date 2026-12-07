package com.worxbend.camx.protocol

/** Preset index. The firmware has eight slots. */
opaque type Slot = Int

object Slot:
  val Min: Int = 0
  val Max: Int = 7

  def apply(raw: Int): Either[ProtocolError, Slot] =
    if raw < Min || raw > Max then Left(ProtocolError.SlotOutOfRange(raw))
    else Right(raw)

  extension (slot: Slot) def toInt: Int = slot

  given CanEqual[Slot, Slot] = CanEqual.derived
