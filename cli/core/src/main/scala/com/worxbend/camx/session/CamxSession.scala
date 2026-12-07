package com.worxbend.camx.session

import com.worxbend.camx.protocol.{Command, JogVector}

import kyo.*

/** The session port. Slice 2 implements the loop. `send(Stop)` and `send(Heartbeat)` are defects there, not typed
  * errors.
  */
trait CamxSession:
  def snapshot: SessionState < Sync
  def start(): Unit < (Async & Scope)
  def close(): Unit < Sync
  def onBackground(): Unit < Async
  def setJog(vector: JogVector): Unit < Sync
  def requestStop(): Unit < Sync
  def stop(): Unit < Async
  def send(command: Command): Boolean < Async

  /** Same rule as [[SessionStep.backgroundStop]]. A signal join uses this, not the published snapshot. */
  def backgroundStopDue: Boolean < Sync
