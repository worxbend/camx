package com.worxbend.camx.protocol

/** Runtime scales reported by the camera. Each one is `speed`, `accel`, or `jerk`. */
final case class MotionScales(speed: Double, accel: Double, jerk: Double) derives CanEqual
