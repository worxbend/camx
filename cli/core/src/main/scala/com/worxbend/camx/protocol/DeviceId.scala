package com.worxbend.camx.protocol

/** Wi-Fi MAC as twelve lowercase hex digits. Upper case is a different id and is rejected. */
opaque type DeviceId = String

object DeviceId:
  private val Hex = "[0-9a-f]{12}".r

  def apply(raw: String): Either[ProtocolError, DeviceId] =
    if Hex.matches(raw) then Right(raw)
    else Left(ProtocolError.DeviceIdRejected)

  extension (id: DeviceId) def text: String = id

  given CanEqual[DeviceId, DeviceId] = CanEqual.derived
