package com.worxbend.camx.session

import java.time.Instant

import kyo.*

/** Opens a session on a caller-supplied clock. Core never reads `Instant.now`. */
object SessionFactory:
  def open(transport: Transport, timing: SessionTiming, now: () => Instant): CamxSession < Sync =
    LiveSession.open(transport, timing, now)
