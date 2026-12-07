package com.worxbend.camx.protocol

/** One axis from a state body. Position fields mean something only when the device is referenced. */
final case class Axis(
    degrees: Double,
    target: Double,
    steps: Int,
    velocity: Double,
    accelNow: Double,
    motorSteps: Double,
    reduction: Double,
    minimum: Double,
    maximum: Double,
    speed: Double,
    acceleration: Double,
    jerk: Double,
    inverted: Boolean,
) derives CanEqual
