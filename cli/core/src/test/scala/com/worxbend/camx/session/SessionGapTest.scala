package com.worxbend.camx.session

import com.worxbend.camx.protocol.Command
import com.worxbend.camx.protocol.Messages
import com.worxbend.camx.protocol.Reply
import com.worxbend.camx.protocol.ResultCode
import com.worxbend.camx.protocol.Seq as CamxSeq

import kyo.Async
import kyo.Duration
import kyo.Fiber
import kyo.Sync
import kyo.`<`

import munit.FunSuite

/** protocol.md 13.6 session gaps. The generation check and the scope release share one latch style. */
final class SessionGapTest extends FunSuite:
  test("seq exhaustion sends nothing and notices"):
    val camera  = FakeCamera.at(1000L, CamxSeq.Max)
    val session = opened(camera)
    assert(!session.send(arm))
    assertEquals(camera.commands("arm").size, 0)
    assertEquals(session.snapshot.notice.map(_.text), Some(Messages.SeqExhausted))

  test("storage is refused for the notice, and the state is adopted"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    camera.script(Reply.State(409, camera.state(ResultCode.Storage)))
    assert(!session.send(arm))
    assertEquals(session.snapshot.notice.map(_.text), Some(Messages.friendlyResult(ResultCode.Storage)))
    assertEquals(session.snapshot.device.map(_.result), Some(ResultCode.Storage))

  test("STOP timeout notices MSG_STOP_UNCONFIRMED and is not retried"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    session.step()
    camera.script(Reply.Timeout)
    session.stop()
    assertEquals(session.snapshot.notice.map(_.text), Some(Messages.StopUnconfirmed))
    assertEquals(camera.commands("stop").size, 1)
    session.advanceMillis(3000)
    assertEquals(camera.commands("stop").size, 1)

  test("a jog change of 0.5 or more sends zero first, waits for rest, then the new vector"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    assert(session.send(arm))
    session.setJog(SessionHarness.jog(0.5, 0.0))
    session.advanceMillis(400)
    assert(camera.commands("jog").forall(_.contains(""""pan":0.5""")))
    camera.setMoving(true)
    session.setJog(SessionHarness.jog(1.0, 0.0))
    seek(session)(camera.commands("jog").exists(zeroJog))
    assert(camera.commands("jog").forall(body => body.contains(""""pan":0.5""") || zeroJog(body)))
    camera.setMoving(false)
    seek(session)(camera.commands("jog").exists(_.contains(""""pan":1.0""")))
    val pans    = camera.commands("jog").map(panOf)
    val zeroAt  = pans.indexWhere(_ == 0.0)
    val nextAt  = pans.indexWhere(_ == 1.0)
    assert(zeroAt > 0)
    assert(nextAt > zeroAt)

  test("a reply from before STOP is not adopted"):
    val camera = FakeCamera.standard()
    SessionHarness.run {
      ExchangeGate.trapExchangeThenHoldRead(camera).flatMap { gate =>
        live(gate).flatMap { session =>
          session.start().flatMap { _ =>
            gate.entered.await.flatMap { _ =>
              session.stop().flatMap { _ =>
                Sync.defer(camera.epoch).flatMap { stoppedEpoch =>
                  gate.unblock.release.flatMap { _ =>
                    gate.held.await.flatMap { _ =>
                      session.snapshot.flatMap { shot =>
                        Sync
                          .defer {
                            assert(
                              shot.device.exists(device => device.isStopped && device.epoch.toLong == stoppedEpoch)
                            )
                            assert(!shot.owned)
                            assert(stoppedEpoch != 1000L)
                          }
                          .flatMap(_ => gate.resume.release.map(_ => ()))
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }
    }

  test("scope release on that same latch leaves exactly one STOP body"):
    val camera = FakeCamera.standard()
    SessionHarness.run {
      ExchangeGate.passThenReleaseOnStop(camera).flatMap { gate =>
        kyo.Scope
          .run {
            live(gate).flatMap { session =>
              session.start().flatMap { _ =>
                awaitOnline(session, 40).flatMap { _ =>
                  session.send(arm).flatMap { accepted =>
                    Sync
                      .defer {
                        assert(accepted)
                        gate.armTrap()
                      }
                      .flatMap { _ =>
                        Fiber.init(session.send(disarm)).flatMap(_ => gate.entered.await)
                      }
                  }
                }
              }
            }
          }
          .flatMap { _ =>
            Sync.defer {
              assertEquals(camera.commands("stop").size, 1)
              assert(camera.isStopped)
            }
          }
      }
    }

  private def opened(camera: FakeCamera): SessionHarness =
    val session = SessionHarness(camera)
    session.start()
    session

  private def arm: Command =
    Command.Arm(SessionHarness.epoch(1L), SessionHarness.seq(1L))

  private def disarm: Command =
    Command.Disarm(SessionHarness.epoch(1L), SessionHarness.seq(1L))

  private def zeroJog(body: String): Boolean =
    body.contains(""""pan":0.0""") || body.contains(""""pan":0,""") || body.contains(""""pan":0}""")

  private def panOf(body: String): Double =
    val marker = """"pan":"""
    val start  = body.indexOf(marker)
    if start < 0 then sys.error("jog body has no pan")
    else
      val tail = body.drop(start + marker.length)
      val end  = tail.indexWhere(ch => ch == ',' || ch == '}')
      tail.take(end).toDouble

  private def seek(session: SessionHarness)(done: => Boolean): Unit =
    def go(left: Int): Unit =
      if done then ()
      else if left == 0 then fail("timed step did not arrive")
      else
        session.advanceMillis(50)
        go(left - 1)
    go(40)

  private def live(gate: ExchangeGate): CamxSession < (Async & kyo.Scope) =
    LiveSession.open(
      gate.transport,
      SessionTiming.default,
      () => java.time.Instant.EPOCH,
      duration => Async.sleep(duration),
    )

  private def awaitOnline(session: CamxSession, left: Int): Unit < Async =
    if left == 0 then Sync.defer(sys.error("session did not read state"))
    else
      session.snapshot.flatMap { shot =>
        if shot.link == Link.Online && shot.device.nonEmpty then Sync.defer(())
        else
          Async.sleep(Duration.fromJava(java.time.Duration.ofMillis(5))).flatMap { _ =>
            awaitOnline(session, left - 1)
          }
      }

end SessionGapTest
