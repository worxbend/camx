package com.worxbend.camx.protocol

/** Up to 16 printable ASCII characters, excluding `"` and `\`, so the encoder never escapes it. Empty is a name. */
opaque type PresetName = String

object PresetName:
  val MaxChars: Int = 16

  def apply(raw: String): Either[ProtocolError, PresetName] =
    if isLegal(raw) then Right(raw)
    else Left(ProtocolError.InvalidPresetName)

  extension (name: PresetName) def text: String = name

  given CanEqual[PresetName, PresetName] = CanEqual.derived

  private def isLegal(raw: String): Boolean =
    raw.length <= MaxChars && raw.forall(isPrintable)

  private def isPrintable(char: Char): Boolean =
    val code = char.toInt
    code >= 0x20 && code <= 0x7e && char != '"' && char != '\\'
