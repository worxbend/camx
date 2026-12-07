package com.worxbend.camx.discovery

import com.worxbend.camx.protocol.{DeviceId, Port, ProtocolError}

// Kyo's `Chunk`, `Json`, and `Maybe` are package-level names.
import kyo.*
import kyo.schema.*

/** One discovery beacon. The host is the datagram source, not a field in the payload. */
final case class Beacon(
    id: DeviceId,
    name: String,
    model: String,
    firmware: String,
    host: String,
    port: Port,
    api: Int,
    apiMinor: Int,
) derives CanEqual

object Beacon:
  val MaxBytes: Int = 256

  /** `None` when the payload is empty, over 256 bytes, not ASCII, or not a `camx: 1` object with a legal id and port.
    * `api_minor` absent means `0`.
    */
  def parseBeacon(payload: Chunk[Byte], sourceHost: String): Option[Beacon] =
    if payload.isEmpty || payload.size > MaxBytes || !isAscii(payload) then None
    else
      val text = new String(payload.toArray, java.nio.charset.StandardCharsets.US_ASCII)
      Json.decode[WireBeacon](text) match
        case Result.Success(wire) if wire.camx == 1 => build(wire, sourceHost)
        case Result.Success(_)                      => None
        case Result.Failure(_)                      => None
        case Result.Panic(defect)                   => ProtocolError.bug(defect)

  private def build(wire: WireBeacon, sourceHost: String): Option[Beacon] =
    for
      id   <- DeviceId(wire.id).toOption
      port <- Port(wire.http).toOption
    yield Beacon(
      id = id,
      name = textOr(wire.name, "CAMX"),
      model = textOr(wire.model, "CAMX"),
      firmware = textOr(wire.fw, ""),
      host = sourceHost,
      port = port,
      api = numberOr(wire.api, 1),
      apiMinor = numberOr(wire.apiMinor, 0),
    )

  private def textOr(parsed: Maybe[String], fallback: String): String =
    parsed match
      case Present(text) => text
      case Absent        => fallback

  private def numberOr(parsed: Maybe[Int], fallback: Int): Int =
    parsed match
      case Present(number) => number
      case Absent          => fallback

  private def isAscii(payload: Chunk[Byte]): Boolean =
    payload.forall(byte => byte >= 0)

  private final case class WireBeacon(
      camx: Int,
      model: Maybe[String],
      name: Maybe[String],
      id: String,
      fw: Maybe[String],
      api: Maybe[Int],
      @rename("api_minor") apiMinor: Maybe[Int],
      http: Int,
  ) derives Schema,
        CanEqual
