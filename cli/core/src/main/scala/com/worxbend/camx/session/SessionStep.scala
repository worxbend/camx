package com.worxbend.camx.session

import java.time.Instant

import com.worxbend.camx.protocol.Command
import com.worxbend.camx.protocol.CommandJson
import com.worxbend.camx.protocol.DeviceState
import com.worxbend.camx.protocol.Epoch
import com.worxbend.camx.protocol.JogVector
import com.worxbend.camx.protocol.Messages
import com.worxbend.camx.protocol.Reply
import com.worxbend.camx.protocol.ResultCode
import com.worxbend.camx.protocol.Seq as CamxSeq

import kyo.Duration

/** One loop decision. The first match in [[SessionStep.decide]] is the only request this tick. */
enum LoopAct derives CanEqual:
  case Hold
  case Refresh
  case SendJog(vector: JogVector)
  case SendHeartbeat

/** A mutation that is either refused locally or ready to encode. The caller stamps `lastSentSeq`. */
enum Mutation derives CanEqual:
  case Skip(model: SessionModel)
  case Post(body: String, command: Command, sentAt: Instant, generation: Long, seq: CamxSeq)

/** The command a post already stamped, so the reply handler does not take six arguments. */
final case class Posted(command: Command, sentAt: Instant, generation: Long) derives CanEqual

/** Pure transitions for the session cell. protocol.md 7.2, 8, and 9.2–9.6. Kotlin wins except where DESIGN.md overrides
  * a late reply: a mismatched generation adopts nothing and does not run jog completion.
  */
object SessionStep:
  val StopBody: String =
    CommandJson.encode(Command.Stop).fold(_ => sys.error("stop body"), identity)

  def decide(model: SessionModel, timing: SessionTiming, now: Instant): LoopAct =
    if !model.running || model.link == Link.Unauthorized then LoopAct.Hold
    else if model.known.isEmpty || model.needsRefresh then refreshAct(model, timing, now)
    else afterJog(model, timing, now)

  def begin(model: SessionModel): SessionModel =
    if model.running then model
    else
      model.copy(
        owned = false,
        needsRefresh = true,
        activeJog = JogVector.Zero,
        desiredJog = JogVector.Zero,
        link = Link.Connecting,
        running = true,
      )

  def close(model: SessionModel): SessionModel =
    model.copy(running = false)

  /** Bumps the generation once. A second call while the attempt is open is the same model. */
  def prepareStop(model: SessionModel): SessionModel =
    if model.stopInFlight then model
    else
      model.copy(
        stopGeneration = model.stopGeneration + 1L,
        activeJog = JogVector.Zero,
        desiredJog = JogVector.Zero,
        jogBlocked = false,
        owned = false,
        stopInFlight = true,
      )

  def backgroundStop(model: SessionModel): Boolean =
    if model.link == Link.Unauthorized then false
    else if model.stopInFlight then true
    else if model.owned && model.known.exists(_.isArmed) then true
    else !model.activeJog.isZero || !model.desiredJog.isZero

  def markRead(model: SessionModel, now: Instant): SessionModel =
    model.copy(lastReadAttemptAt = Some(now))

  def withPending(model: SessionModel, op: String): SessionModel =
    model.copy(pendingOp = Some(op))

  def clearPending(model: SessionModel): SessionModel =
    model.copy(pendingOp = None)

  def usable(model: SessionModel): Boolean =
    model.link != Link.Unauthorized && model.known.nonEmpty && !model.needsRefresh

  def plan(model: SessionModel, command: Command, now: Instant): Either[String, Mutation] =
    command match
      case Command.Stop => Left("stop is not a session mutation")
      case other        => planKnown(model, other, now)

  def finishRead(model: SessionModel, reply: Reply, now: Instant, generation: Long): SessionModel =
    reply match
      case Reply.Unauthorized => unauthorized(model)
      case other              => readMatched(model, other, now, generation)

  def finishPost(model: SessionModel, reply: Reply, posted: Posted, now: Instant): SessionModel =
    reply match
      case Reply.Unauthorized => unauthorized(model)
      case other              => postMatched(model, other, posted, now)

  def finishStop(model: SessionModel, reply: Reply, generation: Long, now: Instant): SessionModel =
    if generation != model.stopGeneration then model.copy(needsRefresh = true)
    else stopMatched(model.copy(stopInFlight = false), reply, now)

  def wasAccepted(model: SessionModel, reply: Reply, generation: Long): Boolean =
    reply.accepted && generation == model.stopGeneration && model.link != Link.Unauthorized

  def notice(model: SessionModel, text: String): SessionModel =
    val id = model.nextNoticeId + 1L
    model.copy(notice = Some(Notice(id, text)), nextNoticeId = id)

  private def refreshAct(model: SessionModel, timing: SessionTiming, now: Instant): LoopAct =
    val gap = if model.link == Link.Offline then timing.poll else Duration.Zero
    if SessionModel.isDue(model.lastReadAttemptAt, gap, now) then LoopAct.Refresh else LoopAct.Hold

  private def afterJog(model: SessionModel, timing: SessionTiming, now: Instant): LoopAct =
    JogPolicy.choose(model, timing, now) match
      case JogAction.Send(vector) => LoopAct.SendJog(vector)
      case JogAction.WaitIdle     => idleRefresh(model, timing, now)
      case JogAction.Idle         => maintain(model, timing, now)

  private def idleRefresh(model: SessionModel, timing: SessionTiming, now: Instant): LoopAct =
    if SessionModel.isDue(model.lastReadAt, timing.idlePoll, now) then LoopAct.Refresh else LoopAct.Hold

  private def maintain(model: SessionModel, timing: SessionTiming, now: Instant): LoopAct =
    if renewDue(model, timing, now) then LoopAct.SendJog(model.activeJog)
    else if heartbeatDue(model, timing, now) then LoopAct.SendHeartbeat
    else if SessionModel.isDue(model.lastReadAt, timing.poll, now) then LoopAct.Refresh
    else LoopAct.Hold

  private def renewDue(model: SessionModel, timing: SessionTiming, now: Instant): Boolean =
    !model.activeJog.isZero && SessionModel.isDue(model.lastJogAt, timing.jogRenew, now)

  private def heartbeatDue(model: SessionModel, timing: SessionTiming, now: Instant): Boolean =
    val live = model.owned && model.known.exists(device => device.isArmed && !device.isStopped)
    live && SessionModel.isDue(model.lastMutationAt, timing.heartbeat, now)

  private def planKnown(model: SessionModel, command: Command, now: Instant): Either[String, Mutation] =
    model.known match
      case None       => Right(Mutation.Skip(notice(model, Messages.Offline)))
      case Some(base) => planArmed(model, base, command, now)

  private def planArmed(
      model: SessionModel,
      base: DeviceState,
      command: Command,
      now: Instant,
  ): Either[String, Mutation] =
    if command.needsOwnership && !model.owned then Right(Mutation.Skip(refuse(model, command)))
    else
      base.seq.next match
        case Left(_)        => Right(Mutation.Skip(notice(model, Messages.SeqExhausted)))
        case Right(nextSeq) => stamp(model, command, base.epoch, nextSeq, now)

  private def stamp(
      model: SessionModel,
      command: Command,
      epoch: Epoch,
      seq: CamxSeq,
      now: Instant,
  ): Either[String, Mutation] =
    val stamped = restamp(command, epoch, seq)
    CommandJson.encode(stamped) match
      case Left(_)     => Left("command encode failed")
      case Right(body) => Right(Mutation.Post(body, stamped, now, model.stopGeneration, seq))

  private def refuse(model: SessionModel, command: Command): SessionModel =
    command match
      case Command.Jog(_, _, _) => model.copy(activeJog = JogVector.Zero)
      case _                    => notice(model, Messages.NotOwned)

  private def readMatched(model: SessionModel, reply: Reply, now: Instant, generation: Long): SessionModel =
    if generation != model.stopGeneration then model.copy(needsRefresh = true)
    else
      reply match
        case Reply.State(_, device)          => adopt(model, device, None, reply.accepted, now)
        case Reply.Timeout | Reply.Failed(_) => noteOffline(model)
        case Reply.Unauthorized              => unauthorized(model)

  private def postMatched(model: SessionModel, reply: Reply, posted: Posted, now: Instant): SessionModel =
    if posted.generation != model.stopGeneration then model.copy(needsRefresh = true)
    else
      reply match
        case Reply.State(_, device)          => postedState(model, device, reply.accepted, posted, now)
        case Reply.Timeout | Reply.Failed(_) =>
          postedFailure(model, posted)
        case Reply.Unauthorized              => unauthorized(model)

  private def postedState(
      model: SessionModel,
      device: DeviceState,
      accepted: Boolean,
      posted: Posted,
      now: Instant,
  ): SessionModel =
    val stamped = model.copy(lastMutationAt = Some(now))
    val lapsed  = leaseLapsed(stamped, posted.command, device, accepted)
    val adopted = adopt(stamped, device, Some(posted.command), accepted, now)
    val noted   = if !accepted && !isHeartbeat(posted.command) && !lapsed then
      notice(adopted, Messages.friendlyResult(device.result))
    else adopted
    completeJog(noted, posted.command, accepted, lapsed, posted.sentAt)

  private def postedFailure(model: SessionModel, posted: Posted): SessionModel =
    val noted = notice(dropJog(model.copy(needsRefresh = true)), Messages.msgTimeout(posted.command.op))
    completeJog(noted, posted.command, accepted = false, lapsed = false, posted.sentAt)

  private def stopMatched(model: SessionModel, reply: Reply, now: Instant): SessionModel =
    reply match
      case Reply.State(_, device)          => adopt(model, device, Some(Command.Stop), reply.accepted, now)
      case Reply.Unauthorized              => unauthorized(model)
      case Reply.Timeout | Reply.Failed(_) => notice(model, Messages.StopUnconfirmed)

  private def leaseLapsed(model: SessionModel, command: Command, device: DeviceState, accepted: Boolean): Boolean =
    command match
      case Command.Jog(_, _, vector) =>
        !accepted && device.result == ResultCode.Busy && !vector.isZero && vector == model.activeJog
      case _                         => false

  private def completeJog(
      model: SessionModel,
      command: Command,
      accepted: Boolean,
      lapsed: Boolean,
      sentAt: Instant,
  ): SessionModel =
    command match
      case Command.Jog(_, _, vector) => afterJogReply(model, vector, accepted, lapsed, sentAt)
      case _                         => model

  private def afterJogReply(
      model: SessionModel,
      vector: JogVector,
      accepted: Boolean,
      lapsed: Boolean,
      sentAt: Instant,
  ): SessionModel =
    if accepted then model.copy(activeJog = vector, lastJogAt = Some(sentAt))
    else if lapsed then model.copy(activeJog = JogVector.Zero)
    else if vector.isZero then model.copy(activeJog = JogVector.Zero)
    else model.copy(activeJog = JogVector.Zero, jogBlocked = true)

  private def isHeartbeat(command: Command): Boolean =
    command match
      case Command.Heartbeat(_, _) => true
      case _                       => false

  /** protocol.md 7.2, first match. A GET adopts a refused state when this generation still owns the attempt. */
  private def adopt(
      model: SessionModel,
      next: DeviceState,
      command: Option[Command],
      accepted: Boolean,
      now: Instant,
  ): SessionModel =
    val ownedNow = ownership(model, next, command, accepted)
    val base     = if ownedNow then model.copy(owned = true) else dropJog(model.copy(owned = false))
    base.copy(known = Some(next), needsRefresh = false, link = Link.Online, lastReadAt = Some(now))

  private def ownership(
      model: SessionModel,
      next: DeviceState,
      command: Option[Command],
      accepted: Boolean,
  ): Boolean =
    if !next.isArmed || next.isStopped then false
    else if accepted && isArm(command) then true
    else if !model.owned then false
    else if model.known.exists(_.epoch != next.epoch) then false
    else if next.result == ResultCode.Stale then false
    else if foreignGet(model, next, command) then false
    else true

  private def isArm(command: Option[Command]): Boolean =
    command match
      case Some(Command.Arm(_, _)) => true
      case _                       => false

  private def foreignGet(model: SessionModel, next: DeviceState, command: Option[Command]): Boolean =
    command.isEmpty && model.known.exists { previous =>
      previous.seq != next.seq && !model.lastSentSeq.contains(next.seq)
    }

  private def dropJog(model: SessionModel): SessionModel =
    val blocked = if model.desiredJog.isZero then model.jogBlocked else true
    model.copy(activeJog = JogVector.Zero, jogBlocked = blocked)

  private def noteOffline(model: SessionModel): SessionModel =
    val noted = if model.link == Link.Offline then model else notice(model, Messages.Offline)
    dropJog(noted.copy(link = Link.Offline))

  private def unauthorized(model: SessionModel): SessionModel =
    notice(dropJog(model.copy(link = Link.Unauthorized, owned = false)), Messages.Unauthorized)

  private def restamp(command: Command, epoch: Epoch, seq: CamxSeq): Command =
    command match
      case Command.Stop                                => Command.Stop
      case Command.Heartbeat(_, _)                     => Command.Heartbeat(epoch, seq)
      case Command.Arm(_, _)                           => Command.Arm(epoch, seq)
      case Command.Disarm(_, _)                        => Command.Disarm(epoch, seq)
      case Command.Reference(_, _, angles)             => Command.Reference(epoch, seq, angles)
      case Command.Move(_, _, angles, modifiers)       => Command.Move(epoch, seq, angles, modifiers)
      case Command.Relative(_, _, angles, modifiers)   => Command.Relative(epoch, seq, angles, modifiers)
      case Command.Center(_, _, modifiers)             => Command.Center(epoch, seq, modifiers)
      case Command.PresetMove(_, _, slot, modifiers)   => Command.PresetMove(epoch, seq, slot, modifiers)
      case Command.Jog(_, _, vector)                   => Command.Jog(epoch, seq, vector)
      case Command.Motion(_, _, patch)                 => Command.Motion(epoch, seq, patch)
      case Command.Settings(_, _, patch)               => Command.Settings(epoch, seq, patch)
      case Command.PresetSet(_, _, slot, angles, name) => Command.PresetSet(epoch, seq, slot, angles, name)
      case Command.PresetSave(_, _, slot, name)        => Command.PresetSave(epoch, seq, slot, name)
      case Command.PresetClear(_, _, slot)             => Command.PresetClear(epoch, seq, slot)
