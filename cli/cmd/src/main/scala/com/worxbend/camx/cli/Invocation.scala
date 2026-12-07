package com.worxbend.camx.cli

import com.worxbend.camx.protocol.{Command, JogVector, Port, Slot}

import kyo.Duration

/** A parsed argv. Slice 4 fills these cases and must not rename them. */
enum Invocation derives CanEqual:
  case Help
  case Usage(message: String)

  /** `window` is the `--wait` scan. The name `wait` cannot be a case accessor: it would override `Object.wait`.
    */
  case Discover(window: Duration)
  case Tui(target: Invocation.Target)
  case State(target: Invocation.Target)
  case Config(target: Invocation.Target)
  case Arm(target: Invocation.Target)
  case Disarm(target: Invocation.Target)
  case Stop(target: Invocation.Target)
  case Reference(target: Invocation.Target, angles: Option[Command.Angles])
  case Move(target: Invocation.Target, angles: Command.Angles, modifiers: Command.Modifiers)
  case Relative(target: Invocation.Target, angles: Command.Angles, modifiers: Command.Modifiers)
  case Center(target: Invocation.Target, modifiers: Command.Modifiers)
  case Jog(target: Invocation.Target, vector: JogVector, seconds: Double)
  case Save(target: Invocation.Target, slot: Slot)
  case Go(target: Invocation.Target, slot: Slot, modifiers: Command.Modifiers)
  case Set(target: Invocation.Target, patch: Command.SettingsPatch)
  case Motion(target: Invocation.Target, patch: Command.MotionPatch)

object Invocation:
  /** `host` is absent when the command may discover. `port` is already resolved; the parser default is 80. */
  final case class Target(host: Option[String], port: Port) derives CanEqual
