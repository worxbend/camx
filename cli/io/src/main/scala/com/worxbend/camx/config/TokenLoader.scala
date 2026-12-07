package com.worxbend.camx.config

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

import com.worxbend.camx.protocol.ApiToken

import kyo.*

/** `$CAMX_TOKEN` wins. Empty means absent. The file regex is `API_TOKEN\[\]\s*=\s*"([^"]*)"`. An empty capture is
  * absent. `readText` does not parse: a missing file is absence, and an unreadable file is the exception class name.
  */
object TokenLoader:
  private val Declaration = """API_TOKEN\[\]\s*=\s*"([^"]*)"""".r

  def fromSources(env: Option[String], credentialsText: Option[String]): Either[ConfigError, ApiToken] =
    nonempty(env).orElse(captured(credentialsText)) match
      case Some(secret) => ApiToken.fromUntrusted(secret).left.map(_ => ConfigError.TokenMissing)
      case None         => Left(ConfigError.TokenMissing)

  /** Missing and unreadable stay distinct. The class name is `getClass.getName`, never the message and never the bytes.
    */
  def readText(path: Path): Either[ConfigError, Option[String]] < Sync =
    Sync.defer(load(path))

  private def nonempty(env: Option[String]): Option[String] =
    env.filter(_.nonEmpty)

  private def captured(credentialsText: Option[String]): Option[String] =
    credentialsText.flatMap { text =>
      Declaration.findFirstMatchIn(text).map(_.group(1)).filter(_.nonEmpty)
    }

  private def load(path: Path): Either[ConfigError, Option[String]] =
    try Right(Some(Files.readString(path, StandardCharsets.UTF_8)))
    catch
      case _: NoSuchFileException   => Right(None)
      case error: IOException       => unreadable(path, error)
      case error: SecurityException => unreadable(path, error)

  private def unreadable(path: Path, error: IOException | SecurityException): Left[ConfigError, Nothing] =
    Left(ConfigError.CredentialsUnreadable(path, error.getClass.getName))
