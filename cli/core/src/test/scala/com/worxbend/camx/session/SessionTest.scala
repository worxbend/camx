package com.worxbend.camx.session

import com.worxbend.camx.protocol.Command
import com.worxbend.camx.protocol.JogVector
import com.worxbend.camx.protocol.Messages
import com.worxbend.camx.protocol.Reply
import com.worxbend.camx.protocol.ResultCode
import com.worxbend.camx.protocol.Slot
import com.worxbend.camx.protocol.WhenBusy

import kyo.Async
import kyo.Duration
import kyo.Scope
import kyo.Sync
import kyo.`<`

import munit.FunSuite

/** Behaviour map rows 1–18. The harness owns virtual time. Row 14 is the one live fiber. */
final class SessionTest extends FunSuite:
  test("unowned center, move, relative, and preset move stay GET-only, and an unowned jog is silent"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    val refused = List(center, move, relative, presetMove)
    refused.foreach(command => assert(!session.send(command)))
    assert(camera.log.nonEmpty)
    assert(camera.log.forall(_ == "GET"))
    assertEquals(session.snapshot.notice.map(_.text), Some(Messages.NotOwned))

    val jogCamera  = FakeCamera.standard()
    val jogSession = opened(jogCamera)
    jogSession.setJog(SessionHarness.jog(0.5, 0.0))
    jogSession.advanceMillis(400)
    assertEquals(jogCamera.commands("jog").size, 0)
    assertEquals(jogSession.snapshot.notice, None)

  test("background stop is due for an open STOP or a non-zero desired jog, and not when unauthorized"):
    assert(SessionStep.backgroundStop(SessionModel.initial.copy(stopInFlight = true)))
    assert(SessionStep.backgroundStop(SessionModel.initial.copy(desiredJog = SessionHarness.jog(0.5, 0.0))))
    assert(!SessionStep.backgroundStop(SessionModel.initial))
    val blocked =
      SessionModel.initial.copy(
        link = Link.Unauthorized,
        stopInFlight = true,
        desiredJog = SessionHarness.jog(0.5, 0.0),
      )
    assert(!SessionStep.backgroundStop(blocked))

  test("reads state before the first command and sends that epoch and seq + 1"):
    val camera  = FakeCamera.at(77L, 9L)
    val session = opened(camera)
    assert(session.send(arm))
    assertEquals(camera.log(0), "GET")
    assert(camera.log(1).contains(""""op":"arm""""))
    assert(camera.log(1).contains(""""epoch":77"""))
    assert(camera.log(1).contains(""""seq":10"""))

  test("adopts epoch and seq from every reply, including a rotation"):
    val camera  = FakeCamera.at(500L, 3L)
    val session = opened(camera)
    assert(session.send(arm))
    assert(session.send(disarm))
    assert(session.send(reference))
    assert(!session.snapshot.owned)
    assert(camera.commands("arm").head.contains(""""epoch":500"""))
    assert(camera.commands("arm").head.contains(""""seq":4"""))
    assert(camera.commands("disarm").head.contains(""""epoch":500"""))
    assert(camera.commands("disarm").head.contains(""""seq":5"""))
    assert(camera.commands("reference").head.contains(""""epoch":501"""))
    assert(camera.commands("reference").head.contains(""""seq":1"""))

  test("heartbeats every second while owned and armed, and not while idle"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    session.advanceMillis(5100)
    assertEquals(camera.commands("heartbeat").size, 0)
    assert(session.send(arm))
    session.advanceMillis(5100)
    val beats   = camera.commands("heartbeat").size
    assert(beats == 4 || beats == 5, s"heartbeats=$beats")

  test("never auto-arms and never heartbeats a session it did not arm"):
    val camera  = FakeCamera.alreadyArmed(4L)
    val session = opened(camera)
    session.advanceMillis(5000)
    assertEquals(camera.commands("arm").size, 0)
    assertEquals(camera.commands("heartbeat").size, 0)
    assert(!session.snapshot.owned)
    assertEquals(camera.log.count(_ == "GET") > 0, true)
    assert(camera.log.forall(_ == "GET"))

  test("a foreign seq on a GET drops ownership; afterwards only GETs"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    assert(session.send(arm))
    camera.bumpSeq(5L)
    session.advanceMillis(800)
    assert(!session.snapshot.owned)
    val mark    = camera.log.size
    session.advanceMillis(3000)
    assert(camera.log.drop(mark).forall(_ == "GET"))
    assert(camera.log.drop(mark).nonEmpty)

  test(
    "renews an unchanged jog (at least 7 in 2 s, pan 0.5), sends no heartbeat while jogging, and on release sends zero within 60 ms with jogActive false"
  ):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    assert(session.send(arm))
    session.setJog(SessionHarness.jog(0.5, 0.0))
    session.advanceMillis(2000)
    val held    = camera.commands("jog")
    assert(held.size >= 7, s"jogs=${held.size}")
    assert(held.forall(_.contains(""""pan":0.5""")))
    assertEquals(camera.commands("heartbeat").size, 0)
    session.setJog(JogVector.Zero)
    session.advanceMillis(60)
    assert(!session.snapshot.jogActive)
    assert(zeroJog(camera.commands("jog").last))

  test("jog renewal gaps stay within 200 to 350 ms"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    assert(session.send(arm))
    session.setJog(SessionHarness.jog(0.5, 0.0))
    val stamps  = sample(session, camera, steps = 60, strideMillis = 50)
    val gaps    = deltas(stamps)
    assert(gaps.nonEmpty)
    assert(gaps.forall(gap => gap >= 200L && gap <= 350L), s"gaps=$gaps")

  test("a jog change below 0.5 does not brake"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    assert(session.send(arm))
    session.setJog(SessionHarness.jog(0.8, 0.0))
    session.advanceMillis(600)
    session.setJog(SessionHarness.jog(0.55, 0.0))
    session.advanceMillis(600)
    val jogs    = camera.commands("jog")
    assert(jogs.nonEmpty)
    assert(jogs.forall(_.contains(""""pan":0.8""")))

  test("the first jog waits until the vector settles"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    assert(session.send(arm))
    session.setJog(SessionHarness.jog(0.2, 0.0))
    session.advanceMillis(80)
    session.setJog(SessionHarness.jog(0.5, 0.0))
    session.advanceMillis(80)
    assertEquals(camera.commands("jog").size, 0)
    session.setJog(SessionHarness.jog(0.9, 0.0))
    session.advanceMillis(300)
    assert(camera.commands("jog").head.contains(""""pan":0.9"""))

  test("a 150 ms link still renews from send time, gaps at most 300 ms"):
    val camera  = FakeCamera.standard()
    camera.setLatency(150L)
    val session = opened(camera)
    assert(session.send(arm))
    session.setJog(SessionHarness.jog(0.5, 0.0))
    val gaps    = deltas(sample(session, camera, steps = 40, strideMillis = 25))
    assert(gaps.nonEmpty)
    assert(gaps.forall(_ <= 300L), s"gaps=$gaps")

  test("a lapsed lease resumes after the brake with no notice"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    assert(session.send(arm))
    session.setJog(SessionHarness.jog(0.5, 0.0))
    session.advanceMillis(200)
    assertEquals(camera.commands("jog").size, 1)
    camera.expireJogLease()
    camera.script(Reply.State(409, camera.state(ResultCode.Busy)))
    session.advanceMillis(250)
    assertEquals(session.snapshot.notice, None)
    assert(!session.snapshot.jogActive)
    assert(session.snapshot.owned)
    assertEquals(session.snapshot.device.map(_.isMoving), Some(true))
    camera.setMoving(false)
    session.advanceMillis(800)
    assert(session.snapshot.jogActive)
    assertEquals(session.snapshot.notice, None)

  test("a timed-out arm is sent once and not again for 3 s; the next call is a GET; the session is not owned"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    camera.script(Reply.Timeout)
    assert(!session.send(arm))
    assertEquals(camera.commands("arm").size, 1)
    assert(!session.snapshot.owned)
    val mark    = camera.log.size
    session.advanceMillis(3000)
    assertEquals(camera.commands("arm").size, 1)
    assertEquals(camera.log(mark), "GET")

  test(
    "a timed-out jog is not resent while the input stays held (exactly one more jog than before); the next call is a GET; release clears jogActive and sends no further jog"
  ):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    assert(session.send(arm))
    session.setJog(SessionHarness.jog(0.5, -0.3))
    session.advanceMillis(200)
    val before  = camera.commands("jog").size
    assertEquals(before, 1)
    camera.script(Reply.Timeout)
    session.advanceMillis(400)
    assertEquals(camera.commands("jog").size, before + 1)
    val jogAt   = camera.log.lastIndexWhere(_.contains(""""op":"jog""""))
    assertEquals(camera.log(jogAt + 1), "GET")
    session.advanceMillis(1000)
    assertEquals(camera.commands("jog").size, before + 1)
    session.setJog(JogVector.Zero)
    session.advanceMillis(400)
    assert(!session.snapshot.jogActive)
    assertEquals(camera.commands("jog").size, before + 1)

  test(
    "STOP goes out while a request is in flight; the last body is {\"op\":\"stop\"}; the camera ends stopped and not owned"
  ):
    val camera = FakeCamera.standard()
    SessionHarness.run {
      ExchangeGate.trapExchange(camera).flatMap { gate =>
        live(gate).flatMap { session =>
          session.start().flatMap { _ =>
            gate.entered.await.flatMap { _ =>
              session.stop().flatMap { _ =>
                Sync
                  .defer {
                    assertEquals(camera.commands("stop").size, 1)
                    assertEquals(camera.log.last, SessionStep.StopBody)
                  }
                  .flatMap { _ =>
                    gate.unblock.release.flatMap(_ => awaitStopped(session, 40))
                  }
              }
            }
          }
        }
      }
    }

  test("background while armed sends STOP as the last request, then nothing for 6 s; the camera is stopped"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    assert(session.send(arm))
    session.advanceMillis(1100)
    assert(camera.commands("heartbeat").nonEmpty)
    session.onBackground()
    assertEquals(camera.log.last, SessionStep.StopBody)
    assert(camera.isStopped)
    val size    = camera.log.size
    session.advanceMillis(6000)
    assertEquals(camera.log.size, size)

  test("background while idle sends nothing"):
    val camera  = FakeCamera.standard()
    val session = opened(camera)
    session.step()
    assertEquals(camera.log.toList, List("GET"))
    session.onBackground()
    val size    = camera.log.size
    session.advanceMillis(2000)
    assertEquals(camera.log.size, size)
    assertEquals(camera.commands("stop").size, 0)

  test("a wrong token stops the session after one call"):
    val camera  = FakeCamera.wrongToken()
    val session = opened(camera)
    session.advanceMillis(3000)
    assertEquals(camera.log.size, 1)
    assertEquals(session.snapshot.link, Link.Unauthorized)

  test("a refused command shows the friendly sentence"):
    val camera  = FakeCamera.unreferenced()
    val session = opened(camera)
    assert(!session.send(arm))
    assertEquals(session.snapshot.notice.map(_.text), Some("Set the reference first."))
    assert(!session.snapshot.owned)

  private def opened(camera: FakeCamera): SessionHarness =
    val session = SessionHarness(camera)
    session.start()
    session

  private def arm: Command =
    Command.Arm(SessionHarness.epoch(1L), SessionHarness.seq(1L))

  private def disarm: Command =
    Command.Disarm(SessionHarness.epoch(1L), SessionHarness.seq(1L))

  private def reference: Command =
    Command.Reference(SessionHarness.epoch(1L), SessionHarness.seq(1L), Command.Angles(0.0, 0.0))

  private def center: Command =
    Command.Center(SessionHarness.epoch(1L), SessionHarness.seq(1L), refuseBusy)

  private def move: Command =
    Command.Move(SessionHarness.epoch(1L), SessionHarness.seq(1L), Command.Angles(1.0, 2.0), refuseBusy)

  private def relative: Command =
    Command.Relative(SessionHarness.epoch(1L), SessionHarness.seq(1L), Command.Angles(1.0, 0.0), refuseBusy)

  private def presetMove: Command =
    Command.PresetMove(SessionHarness.epoch(1L), SessionHarness.seq(1L), presetSlot, refuseBusy)

  private def refuseBusy: Command.Modifiers =
    Command.Modifiers(None, WhenBusy.Refuse)

  private def presetSlot: Slot =
    Slot(1).fold(error => fail(error.toString), identity)

  private def zeroJog(body: String): Boolean =
    body.contains(""""pan":0.0""") || body.contains(""""pan":0,""") || body.contains(""""pan":0}""")

  private def sample(session: SessionHarness, camera: FakeCamera, steps: Int, strideMillis: Long): List[Long] =
    val (_, stamps) = (1 to steps).foldLeft((0, List.empty[Long])) { case ((seen, found), _) =>
      session.advanceMillis(strideMillis)
      val count = camera.commands("jog").size
      if count == seen then (seen, found) else (count, session.now.toEpochMilli :: found)
    }
    stamps.reverse

  private def deltas(stamps: List[Long]): List[Long] =
    stamps.sliding(2).collect { case earlier :: later :: Nil => later - earlier }.toList

  private def live(gate: ExchangeGate): CamxSession < (Async & Scope) =
    LiveSession.open(
      gate.transport,
      SessionTiming.default,
      () => java.time.Instant.EPOCH,
      duration => Async.sleep(duration),
    )

  private def awaitStopped(session: CamxSession, left: Int): Unit < Async =
    if left == 0 then Sync.defer(sys.error("session did not stop"))
    else
      session.snapshot.flatMap { shot =>
        val done = !shot.owned && shot.device.exists(_.isStopped)
        if done then Sync.defer(())
        else Async.sleep(pause).flatMap(_ => awaitStopped(session, left - 1))
      }

  private val pause: Duration = Duration.fromJava(java.time.Duration.ofMillis(5))

end SessionTest
