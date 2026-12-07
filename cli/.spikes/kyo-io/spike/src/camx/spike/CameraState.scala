package camx.spike

import kyo.*

/** The subset of one axis the spike reads; decode ignores every other field the firmware sends. */
final case class AxisState(degrees: Double) derives Schema, CanEqual

/** The subset of `GET /api/state` the spike prints. */
final case class CameraState(result: String, armed: Boolean, referenced: Boolean, axes: Chunk[AxisState])
    derives Schema,
      CanEqual:

  /** One line of only the fields the task allows to be shown. */
  def summary: String =
    val pan = axes.headMaybe.fold("absent")(axis => f"${axis.degrees}%.3f")
    s"result=$result armed=$armed referenced=$referenced axes[0].degrees=$pan"
