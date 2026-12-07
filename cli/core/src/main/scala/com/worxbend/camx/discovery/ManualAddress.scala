package com.worxbend.camx.discovery

import com.worxbend.camx.protocol.Port

/** IPv4 `host` or `host:port`. Hostnames are rejected. The port defaults to 80. */
object ManualAddress:
  def parseManualAddress(input: String): Option[(String, Port)] =
    val parts = input.trim.split(":", -1)
    if parts.length > 2 || parts.isEmpty then None
    else
      val host = parts(0)
      if !isIpv4(host) then None
      else parsePort(parts).map(port => (host, port))

  private def parsePort(parts: Array[String]): Option[Port] =
    if parts.length == 1 then Some(Port.Http)
    else portText(parts(1))

  private def portText(text: String): Option[Port] =
    if text.nonEmpty && text.length <= 5 && text.forall(_.isDigit) then Port(text.toInt).toOption
    else None

  private def isIpv4(host: String): Boolean =
    val octets = host.split("\\.", -1)
    octets.length == 4 && octets.forall(isOctet)

  private def isOctet(text: String): Boolean =
    text.nonEmpty && text.length <= 3 && text.forall(_.isDigit) && text.toInt <= 255
