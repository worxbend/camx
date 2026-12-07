package com.worxbend.camx.protocol

/** A payload the firmware would refuse, or a body that is not a state. Callers handle it. It is not an abort. */
enum ProtocolError derives CanEqual:
  case EpochOutOfRange(raw: Long)
  case SeqOutOfRange(raw: Long)
  case SeqExhausted
  case SlotOutOfRange(raw: Int)
  case InvalidPresetName
  case JogOutOfRange(raw: Double)
  case ScaleOutOfRange(raw: Double)
  case DeviceIdRejected
  case PortOutOfRange(raw: Int)
  case EmptyToken
  case NonFinite(field: String)
  case NotAState
  case AxesLength(found: Int)
  case PresetCount(found: Int)
  case EmptyMotion
  case EmptySettings

object ProtocolError:

  /** A codec panic is a defect in the decoder, not a camera refusal. The lint ban is the `throw` keyword; this line is
    * the one place a defect leaves the pure parser.
    */
  private[camx] def bug(defect: Throwable): Nothing =
    throw defect // scalafix:ok DisableSyntax.throw; codec panic is a defect, not a payload refusal
