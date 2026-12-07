package com.worxbend.camx.tui

import com.worxbend.camx.protocol.JogComponent
import com.worxbend.camx.protocol.JogVector
import com.worxbend.camx.protocol.ProtocolError

/** Key timings and the sentences the screen owns. Camera sentences stay in `Messages`. */
object Keys:
  val NoPose: String          = "No pose to reference."
  val HoldToJog: String       = "hold-to-jog"
  val AutoStop: String        = "auto-stop after release"
  val BeforeRepeatNanos: Long = 600_000_000L
  val AfterRepeatNanos: Long  = 150_000_000L

  /** Whether the terminal delivers key-up. Headless kitty starts at `Support.Unknown`, which is not a report. */
  enum ReleaseReports derives CanEqual:
    case Reported
    case Absent

/** One arrow. Opposites cancel; the held set is the vector. */
private[tui] enum JogKey derives CanEqual:
  case Left, Right, Up, Down

/** Which arrows are down, and when the latest press happened. */
private[tui] final case class JogHold(
    left: Boolean,
    right: Boolean,
    up: Boolean,
    down: Boolean,
    lastPressNanos: Long,
    repeatsBegun: Boolean,
) derives CanEqual:
  def isHeld: Boolean = left || right || up || down

private[tui] object JogHold:
  val Idle: JogHold =
    JogHold(left = false, right = false, up = false, down = false, lastPressNanos = 0L, repeatsBegun = false)

  def press(hold: JogHold, key: JogKey, nowNanos: Long): JogHold =
    val repeated = hold.repeatsBegun || isDown(hold, key)
    engage(hold, key).copy(lastPressNanos = nowNanos, repeatsBegun = repeated)

  /** `None` when the key was not down, so a release is not applied before its press. */
  def release(hold: JogHold, key: JogKey): Option[JogHold] =
    if !isDown(hold, key) then None
    else
      val lifted = disengage(hold, key)
      Some(lifted.copy(repeatsBegun = lifted.isHeld && hold.repeatsBegun))

  /** `Some(Idle)` only once the grace is exceeded. Equal to the grace stays held. */
  def deadman(hold: JogHold, nowNanos: Long): Option[JogHold] =
    if hold.isHeld && nowNanos - hold.lastPressNanos > grace(hold) then Some(Idle)
    else None

  def vector(hold: JogHold): JogVector =
    JogVector(component(hold.left, hold.right), component(hold.down, hold.up))

  private val Positive: JogComponent = must(JogComponent(0.5))
  private val Negative: JogComponent = must(JogComponent(-0.5))

  private def grace(hold: JogHold): Long =
    if hold.repeatsBegun then Keys.AfterRepeatNanos else Keys.BeforeRepeatNanos

  private def component(negative: Boolean, positive: Boolean): JogComponent =
    (negative, positive) match
      case (true, false)  => Negative
      case (false, true)  => Positive
      case (true, true)   => JogComponent.Zero
      case (false, false) => JogComponent.Zero

  private def isDown(hold: JogHold, key: JogKey): Boolean =
    key match
      case JogKey.Left  => hold.left
      case JogKey.Right => hold.right
      case JogKey.Up    => hold.up
      case JogKey.Down  => hold.down

  private def engage(hold: JogHold, key: JogKey): JogHold =
    key match
      case JogKey.Left  => hold.copy(left = true)
      case JogKey.Right => hold.copy(right = true)
      case JogKey.Up    => hold.copy(up = true)
      case JogKey.Down  => hold.copy(down = true)

  private def disengage(hold: JogHold, key: JogKey): JogHold =
    key match
      case JogKey.Left  => hold.copy(left = false)
      case JogKey.Right => hold.copy(right = false)
      case JogKey.Up    => hold.copy(up = false)
      case JogKey.Down  => hold.copy(down = false)

  private def must(parsed: Either[ProtocolError, JogComponent]): JogComponent =
    parsed match
      case Right(component) => component
      case Left(error)      => sys.error(error.toString)
