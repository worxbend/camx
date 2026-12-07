package com.worxbend.camx.protocol

/** Last accepted command number in an epoch. `0` is a real device seq. The next command does not wrap. */
opaque type Seq = Long

object Seq:
  val Min: Long = 0L
  val Max: Long = 4294967295L

  def apply(raw: Long): Either[ProtocolError, Seq] =
    if raw < Min || raw > Max then Left(ProtocolError.SeqOutOfRange(raw))
    else Right(raw)

  extension (seq: Seq)
    def toLong: Long = seq

    /** `Left(SeqExhausted)` when `toLong + 1` would pass [[Max]]. No wrap. */
    def next: Either[ProtocolError, Seq] =
      if seq == Max then Left(ProtocolError.SeqExhausted)
      else Right(seq + 1L)

  given CanEqual[Seq, Seq] = CanEqual.derived
