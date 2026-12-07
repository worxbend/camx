package com.worxbend.camx.session

import java.time.Instant

import com.worxbend.camx.protocol.JogVector

/** Which jog body this tick wants. protocol.md 9.4: the first matching branch wins. */
object JogPolicy:
  def choose(model: SessionModel, timing: SessionTiming, now: Instant): JogAction =
    if model.desiredJog.isZero then released(model)
    else if model.jogBlocked || !model.owned then JogAction.Idle
    else if !model.activeJog.isZero then reaim(model, timing)
    else if settling(model, timing, now) then JogAction.Idle
    else resting(model)

  /** Keeps the model when the vector is unchanged. A zero vector clears the block. */
  def replaceJog(model: SessionModel, vector: JogVector, now: Instant): SessionModel =
    if vector == model.desiredJog then model
    else aim(model, vector, now)

  private def released(model: SessionModel): JogAction =
    if model.activeJog.isZero then JogAction.Idle else JogAction.Send(JogVector.Zero)

  private def reaim(model: SessionModel, timing: SessionTiming): JogAction =
    if model.desiredJog.distance(model.activeJog) < timing.reaim then JogAction.Idle
    else JogAction.Send(JogVector.Zero)

  private def settling(model: SessionModel, timing: SessionTiming, now: Instant): Boolean =
    SessionModel.isYounger(model.desiredSince, timing.jogSettle, now) &&
      SessionModel.isYounger(model.engagedAt, timing.jogSettleMax, now)

  private def resting(model: SessionModel): JogAction =
    model.known match
      case Some(device) if device.isMoving || device.isJogging => JogAction.WaitIdle
      case Some(_)                                             => JogAction.Send(model.desiredJog)
      case None                                                => JogAction.Idle

  private def aim(model: SessionModel, vector: JogVector, now: Instant): SessionModel =
    val unblocked = if vector.isZero then model.copy(jogBlocked = false) else model
    val engaged   =
      if unblocked.desiredJog.isZero && !vector.isZero then unblocked.copy(engagedAt = Some(now))
      else unblocked
    val started   =
      if engaged.activeJog.isZero && !vector.isZero then engaged.copy(desiredSince = Some(now))
      else engaged
    started.copy(desiredJog = vector)
