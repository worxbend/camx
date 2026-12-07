package com.worxbend.camx.protocol

/** Bearer token. `toString` is redacted. There is no `unapply`. Only [[com.worxbend.camx.transport.KyoHttpTransport]]
  * reads [[secret]].
  */
final class ApiToken private (private val held: String):
  private[camx] def secret: String = held

  override def toString: String = "ApiToken(<redacted>)"

  override def equals(other: Any): Boolean =
    other match
      case token: ApiToken => held == token.held
      case _               => false

  override def hashCode: Int = held.hashCode

object ApiToken:
  given CanEqual[ApiToken, ApiToken] = CanEqual.derived

  /** Rejects empty. Does not trim: a blank token is still a token the camera would not have issued as empty. */
  def fromUntrusted(raw: String): Either[ProtocolError, ApiToken] =
    if raw.isEmpty then Left(ProtocolError.EmptyToken)
    else Right(new ApiToken(raw))
