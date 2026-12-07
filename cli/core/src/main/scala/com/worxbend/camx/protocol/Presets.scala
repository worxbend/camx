package com.worxbend.camx.protocol

import kyo.Chunk

/** The eight firmware slots. A shorter array is padded with empty slots. More than eight is not a state. */
final case class Presets(
    slot0: Preset,
    slot1: Preset,
    slot2: Preset,
    slot3: Preset,
    slot4: Preset,
    slot5: Preset,
    slot6: Preset,
    slot7: Preset,
) derives CanEqual:
  def apply(slot: Slot): Preset =
    val slots = Chunk(slot0, slot1, slot2, slot3, slot4, slot5, slot6, slot7)
    slots(slot.toInt)

object Presets:
  private val Count = 8
  private val Empty = Preset(isValid = false, pan = 0.0, tilt = 0.0, name = "")

  def from(parsed: Chunk[Preset]): Either[ProtocolError, Presets] =
    if parsed.size > Count then Left(ProtocolError.PresetCount(parsed.size))
    else
      val padded = parsed.concat(Chunk.fill(Count - parsed.size)(Empty))
      Right(Presets(padded(0), padded(1), padded(2), padded(3), padded(4), padded(5), padded(6), padded(7)))
