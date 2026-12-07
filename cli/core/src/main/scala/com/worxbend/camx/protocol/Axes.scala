package com.worxbend.camx.protocol

/** Pan and tilt. A state whose `axes` array is not length 2 is not a state. */
final case class Axes(pan: Axis, tilt: Axis) derives CanEqual
