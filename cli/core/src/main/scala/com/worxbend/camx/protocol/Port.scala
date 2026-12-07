package com.worxbend.camx.protocol

/** TCP port. `0` is not a port the camera can be reached on. */
opaque type Port = Int

object Port:
  val Min: Int   = 1
  val Max: Int   = 65535
  val Http: Port = 80

  def apply(raw: Int): Either[ProtocolError, Port] =
    if raw < Min || raw > Max then Left(ProtocolError.PortOutOfRange(raw))
    else Right(raw)

  extension (port: Port) def toInt: Int = port

  given CanEqual[Port, Port] = CanEqual.derived
