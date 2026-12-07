package com.worxbend.camx.lintspike

final case class Seq32(value: Long)

object Clean:
  def next(seq: Seq32): Either[String, Seq32] =
    if seq.value < 4294967295L then Right(Seq32(seq.value + 1)) else Left("exhausted")
