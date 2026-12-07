package com.worxbend.camx.cli

import com.worxbend.camx.protocol.{Axis, DeviceState, FaultCode, ResultCode}

/** `camx.py` `summary` and `config`. Stdout gets this text. */
object Format:
  def summary(state: DeviceState): String =
    val pan   = signedDegrees(state.axes.pan.degrees)
    val tilt  = signedDegrees(state.axes.tilt.degrees)
    val flags = flagList(state)
    val fault = faultSuffix(state.fault)
    f"${ResultCode.wire(state.result)}%-14s pan $pan°  tilt $tilt°  [$flags]$fault"

  def config(state: DeviceState): String =
    val header = s"commissioned ${pythonBool(state.isCommissioned)}  runtime scales: ${scales(state)}"
    s"$header\n${axisLine("pan", state.axes.pan)}\n${axisLine("tilt", state.axes.tilt)}"

  private def scales(state: DeviceState): String =
    val motion = state.motion
    s"speed ${pythonG(motion.speed)}  accel ${pythonG(motion.accel)}  jerk ${pythonG(motion.jerk)}"

  private def axisLine(name: String, axis: Axis): String =
    f"$name%-4s steps ${pythonG(axis.motorSteps)}  x${pythonG(axis.reduction)}  " +
      s"range ${pythonG(axis.minimum)}..${pythonG(axis.maximum)} deg  speed ${pythonG(axis.speed)} deg/s  " +
      s"accel ${pythonG(axis.acceleration)}  jerk ${pythonG(axis.jerk)}  inverted ${pythonBool(axis.inverted)}"

  private def flagList(state: DeviceState): String =
    val names = Vector(
      Option.when(state.isArmed)("armed"),
      Option.when(state.isReferenced)("referenced"),
      Option.when(state.isStopped)("stopped"),
      Option.when(state.isMoving)("moving"),
      Option.when(state.isJogging)("jogging"),
    ).flatten
    if names.isEmpty then "released" else names.mkString(" ")

  private def faultSuffix(fault: FaultCode): String =
    val text = FaultCode.wire(fault)
    if text == "ok" || text == "none" || text.isEmpty then ""
    else s"  fault=$text"

  private def signedDegrees(degrees: Double): String =
    f"$degrees%+7.2f"

  private def pythonBool(flag: Boolean): String =
    if flag then "True" else "False"

  /** Python's `format(n, "g")` for the magnitudes the camera sends: strip a trailing `.0`. */
  private def pythonG(number: Double): String =
    if !number.isFinite then number.toString
    else java.math.BigDecimal.valueOf(number).stripTrailingZeros.toPlainString
