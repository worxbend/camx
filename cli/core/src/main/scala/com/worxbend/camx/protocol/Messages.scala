package com.worxbend.camx.protocol

/** The sentences the CLI and the TUI show. No other module invents a camera sentence. */
object Messages:
  val Unauthorized: String =
    "Wrong API token. Set CAMX_TOKEN or pass the token for this camera."

  val Offline: String =
    "Can't reach the camera. Check that this computer is on the same network."

  val NotOwned: String =
    "Arm the motors from this client to move."

  val StopUnconfirmed: String =
    "STOP was not confirmed. Press STOP again or cut power."

  val SeqExhausted: String =
    "Session counter is exhausted. Press STOP to start a new session."

  def friendlyResult(code: ResultCode): String =
    code match
      case ResultCode.Busy          => "Camera is busy. Wait for the motion to finish."
      case ResultCode.NotArmed      => "Arm the motors first."
      case ResultCode.NotReferenced => "Set the reference first."
      case ResultCode.Stopped       => "STOP is latched. Disarm, then set the reference again."
      case ResultCode.Stale         => "Another controller used this camera. Session refreshed; arm again to move."
      case ResultCode.Range         => "That is outside the camera's limits."
      case ResultCode.Invalid       => "The camera rejected this request."
      case ResultCode.Storage       => "The camera could not save to its storage."
      case ResultCode.TimingFault   => "Motor timing fault. Disarm and set the reference again."
      case ResultCode.Ok            => "Camera answered \"ok\"."
      case ResultCode.Other(text)   => s"Camera answered \"$text\"."

  def msgTimeout(op: String): String =
    s"No reply in 2 s. \"$op\" was not retried; reading the camera state."
