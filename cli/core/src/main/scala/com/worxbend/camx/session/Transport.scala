package com.worxbend.camx.session

import com.worxbend.camx.protocol.Reply

import kyo.*

/** The port the session calls. The HTTP client lives in `io`, not here. */
trait Transport:
  def readState(): Reply < Async
  def command(body: String): Reply < Async
