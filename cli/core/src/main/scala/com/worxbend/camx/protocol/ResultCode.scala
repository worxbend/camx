package com.worxbend.camx.protocol

/** Firmware `result`. Unknown text is kept so the notice can quote it. */
enum ResultCode derives CanEqual:
  case Ok
  case Busy
  case NotArmed
  case NotReferenced
  case Stopped
  case Stale
  case Storage
  case TimingFault
  case Range
  case Invalid
  case Other(text: String)

object ResultCode:
  def fromWire(text: String): ResultCode =
    text match
      case "ok"             => Ok
      case "busy"           => Busy
      case "not_armed"      => NotArmed
      case "not_referenced" => NotReferenced
      case "stopped"        => Stopped
      case "stale"          => Stale
      case "storage"        => Storage
      case "timing_fault"   => TimingFault
      case "range"          => Range
      case "invalid"        => Invalid
      case other            => Other(other)

  def wire(code: ResultCode): String =
    code match
      case Ok            => "ok"
      case Busy          => "busy"
      case NotArmed      => "not_armed"
      case NotReferenced => "not_referenced"
      case Stopped       => "stopped"
      case Stale         => "stale"
      case Storage       => "storage"
      case TimingFault   => "timing_fault"
      case Range         => "range"
      case Invalid       => "invalid"
      case Other(text)   => text
