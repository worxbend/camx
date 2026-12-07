package com.worxbend.camx.protocol

/** Firmware `fault`. Unknown text is kept. */
enum FaultCode derives CanEqual:
  case Ok
  case Stopped
  case TimingFault
  case Other(text: String)

object FaultCode:
  def fromWire(text: String): FaultCode =
    text match
      case "ok"           => Ok
      case "stopped"      => Stopped
      case "timing_fault" => TimingFault
      case other          => Other(other)

  def wire(code: FaultCode): String =
    code match
      case Ok          => "ok"
      case Stopped     => "stopped"
      case TimingFault => "timing_fault"
      case Other(text) => text
