package camx.spike

import kyo.*
import kyo.schema.*

/** Three representative firmware commands: a bare op, a numbered op with an optional field, and a numbered op. */
@discriminator("op")
sealed trait CameraCommand derives Schema

object CameraCommand:
  @rename("stop")
  final case class Stop() extends CameraCommand derives Schema

  @rename("arm")
  final case class Arm(epoch: Long, seq: Long) extends CameraCommand derives Schema

  @rename("relative")
  final case class Relative(epoch: Long, seq: Long, pan: Double, tilt: Double, @omit speed: Maybe[Double])
      extends CameraCommand
      derives Schema
