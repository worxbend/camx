package com.worxbend.camx.cli

/** Process status. Signal exits 130, 143, and 129 are not entries here. */
object ExitCode:
  val Accepted: Int     = 0
  val Refused: Int      = 1
  val Usage: Int        = 2
  val Unreachable: Int  = 3
  val Unauthorized: Int = 4
  val Config: Int       = 5
