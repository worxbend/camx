package com.worxbend.camx.session

import com.worxbend.camx.protocol.JogVector

/** What the jog policy wants on this tick. `Idle` is the protocol's "do nothing" branch, not `Option`. */
enum JogAction derives CanEqual:
  case Idle
  case WaitIdle
  case Send(vector: JogVector)
