package com.worxbend.camx.session

import java.time.Instant

import com.worxbend.camx.protocol.{DeviceState, JogVector, Seq as CamxSeq}

import kyo.Duration

/** Immutable session cell. One atomic reference holds it. [[project]] is the published snapshot. */
final case class SessionModel(
    link: Link,
    known: Option[DeviceState],
    owned: Boolean,
    needsRefresh: Boolean,
    lastSentSeq: Option[CamxSeq],
    lastReadAt: Option[Instant],
    lastReadAttemptAt: Option[Instant],
    lastMutationAt: Option[Instant],
    lastJogAt: Option[Instant],
    activeJog: JogVector,
    desiredJog: JogVector,
    desiredSince: Option[Instant],
    engagedAt: Option[Instant],
    jogBlocked: Boolean,
    stopGeneration: Long,
    stopInFlight: Boolean,
    pendingOp: Option[String],
    notice: Option[Notice],
    nextNoticeId: Long,
    running: Boolean,
) derives CanEqual:
  def project: SessionState =
    SessionState(link, known, owned, jogActive = !activeJog.isZero, pendingOp, notice)

object SessionModel:
  def initial: SessionModel =
    SessionModel(
      link = Link.Connecting,
      known = None,
      owned = false,
      needsRefresh = true,
      lastSentSeq = None,
      lastReadAt = None,
      lastReadAttemptAt = None,
      lastMutationAt = None,
      lastJogAt = None,
      activeJog = JogVector.Zero,
      desiredJog = JogVector.Zero,
      desiredSince = None,
      engagedAt = None,
      jogBlocked = false,
      stopGeneration = 0L,
      stopInFlight = false,
      pendingOp = None,
      notice = None,
      nextNoticeId = 0L,
      running = false,
    )

  /** Absent is due. A stamp is due once elapsed time reaches `gap`. The clock does not go backwards. */
  def isDue(last: Option[Instant], gap: Duration, now: Instant): Boolean =
    last.forall(at => elapsedMillis(at, now) >= gap.toMillis)

  /** Absent is not young. A stamp is young only while elapsed time is strictly under `gap`. */
  def isYounger(at: Option[Instant], gap: Duration, now: Instant): Boolean =
    at.exists(stamp => elapsedMillis(stamp, now) < gap.toMillis)

  def elapsedMillis(from: Instant, to: Instant): Long =
    java.time.Duration.between(from, to).toMillis
