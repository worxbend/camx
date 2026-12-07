package com.worxbend.camx.protocol

/** One stored preset. `name` is empty when the slot is unnamed. */
final case class Preset(isValid: Boolean, pan: Double, tilt: Double, name: String) derives CanEqual
