package com.worxbend.camx.protocol

/** What to do when a move is already running. The JSON boolean exists only in the encoder. */
enum WhenBusy derives CanEqual:
  case Refuse
  case Retarget
