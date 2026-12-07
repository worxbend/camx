package com.worxbend.camx.config

import java.nio.file.Path

/** Startup failure. The exception class is a name, never a message and never file bytes. */
enum ConfigError derives CanEqual:
  case TokenMissing
  case CredentialsUnreadable(path: Path, exceptionClass: String)
  case BadAddress(text: String)
  case NoCamera
  case NoTerminal(message: String)
