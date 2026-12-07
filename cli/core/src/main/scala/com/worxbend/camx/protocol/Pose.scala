package com.worxbend.camx.protocol

/** Last released pose. A hint only: it never restores a reference. */
final case class Pose(isValid: Boolean, pan: Double, tilt: Double) derives CanEqual
