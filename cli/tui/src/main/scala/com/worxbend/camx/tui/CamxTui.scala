package com.worxbend.camx.tui

import java.lang.Character
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.DurationInt

import com.worxbend.camx.protocol.JogVector
import com.worxbend.camx.protocol.Slot
import com.worxbend.camx.session.CamxSession
import com.worxbend.camx.session.Link
import com.worxbend.camx.session.Notice
import com.worxbend.camx.session.SessionState

import io.worxbend.tui.core.KeyCode as TuiKey
import io.worxbend.tui.dsl.*

/** One pilot per run. `onStop` does not send STOP: after `run()` returns, scope release runs `onBackground`.
  *
  * Save-preset is a signal, not a `"s 0"` binding. A binding cannot be a strict prefix of another, and Esc cancels a
  * pending glyphora sequence before the focused element, which would swallow STOP.
  */
final class CamxTui(
    session: CamxSession,
    host: String,
    monotonicNanos: () => Long,
    releases: Keys.ReleaseReports,
) extends TuiApp:

  private val snapshot     = Signal(SessionState(Link.Connecting, None, false, false, None, None))
  private val held         = Signal(JogHold.Idle)
  private val helpOpen     = Signal(false)
  private val saveArmed    = Signal(false)
  private val rejection    = Signal(Option.empty[Notice])
  private val rejectionIds = new AtomicLong(0L)

  /** glyphora `KeyCode` has no `CanEqual`. A local given keeps `-language:strictEquality` on. */
  private given CanEqual[TuiKey, TuiKey] = CanEqual.derived
  private val sink                       = new CommandSink(session, showRejection)
  private val feed                       = new SessionFeed(session)

  override def config: RunnerConfig =
    RunnerConfig.Default.withKeyEventTypes.withTickRate(50.millis)

  override def onStart(): Unit =
    feed.start(new UiDispatch(RenderThread.capture()), state => snapshot.set(state))
    sink.start()

  override def onStop(): Unit =
    feed.stop()
    sink.stop()

  override def onTick(): Unit =
    JogHold.deadman(held.peek, monotonicNanos()) match
      case Some(idle) =>
        held.set(idle)
        sink.setJog(JogVector.Zero)
      case None       => ()

  override def bindings: KeyBindings =
    KeyBindings((stopKeys ++ motionKeys ++ presetKeys ++ chromeKeys)*)

  override def view(using ReactiveScope, Theme): Element =
    Dashboard.frame(screen, activeBindings, onPress, onRelease)

  private def screen(using ReactiveScope): Dashboard =
    Dashboard.from(Dashboard.Source(host, snapshot.get, rejection.get, releases, helpOpen.get))

  private def stopKeys: Seq[KeyBinding] =
    Seq(
      binding("space", "STOP")(sink.requestStop()),
      binding("esc", "STOP")(sink.requestStop()),
    )

  private def motionKeys: Seq[KeyBinding] =
    Seq(
      binding("a", "arm")(sink.arm()),
      binding("d", "disarm")(sink.disarm()),
      binding("c", "center")(sink.center()),
      binding("r", "reference")(reference()),
    )

  private def presetKeys: Seq[KeyBinding] =
    (Slot.Min to Slot.Max).flatMap(moveKey)

  private def moveKey(raw: Int): Seq[KeyBinding] =
    Slot(raw) match
      case Right(slot) => Seq(binding(raw.toString, s"preset $raw")(sink.presetMove(slot)))
      case Left(_)     => Seq.empty

  private def chromeKeys: Seq[KeyBinding] =
    Seq(
      binding("s", "save preset")(saveArmed.set(true)),
      binding("?", "help")(helpOpen.update(open => !open)),
      binding("q", "quit")(quit()),
    )

  private def onPress(event: KeyEvent): Boolean =
    stopPress(event) || savePress(event) || jogPress(event)

  private def onRelease(event: KeyEvent): Boolean =
    direction(event.code) match
      case Some(key) => releaseJog(key)
      case None      => false

  /** Esc is handled here so STOP still fires while a save digit is armed. The binding covers an unfocused panel. */
  private def stopPress(event: KeyEvent): Boolean =
    event.code match
      case TuiKey.Escape =>
        saveArmed.set(false)
        sink.requestStop()
        true
      case _             => false

  private def savePress(event: KeyEvent): Boolean =
    if !saveArmed.peek then false
    else
      digit(event.code) match
        case Some(raw) =>
          saveArmed.set(false)
          saveSlot(raw)
          true
        case None      =>
          saveArmed.set(false)
          false

  private def saveSlot(raw: Int): Unit =
    Slot(raw) match
      case Right(slot) => sink.presetSave(slot)
      case Left(error) => showRejection(error.toString)

  private def jogPress(event: KeyEvent): Boolean =
    direction(event.code) match
      case Some(key) =>
        val next = JogHold.press(held.peek, key, monotonicNanos())
        held.set(next)
        sink.setJog(JogHold.vector(next))
        true
      case None      => false

  private def releaseJog(key: JogKey): Boolean =
    JogHold.release(held.peek, key) match
      case Some(next) =>
        held.set(next)
        sink.setJog(JogHold.vector(next))
        true
      case None       => false

  private def reference(): Unit =
    snapshot.peek.device match
      case Some(device) => sink.reference(device.axes.pan.degrees, device.axes.tilt.degrees)
      case None         => showRejection(Keys.NoPose)

  private def showRejection(text: String): Unit =
    rejection.set(Some(Notice(rejectionIds.incrementAndGet(), text)))

  private def direction(code: TuiKey): Option[JogKey] =
    code match
      case TuiKey.Left  => Some(JogKey.Left)
      case TuiKey.Right => Some(JogKey.Right)
      case TuiKey.Up    => Some(JogKey.Up)
      case TuiKey.Down  => Some(JogKey.Down)
      case TuiKey.Char(_) | TuiKey.Enter | TuiKey.Escape | TuiKey.Backspace | TuiKey.Tab | TuiKey.Delete |
          TuiKey.Insert | TuiKey.Home | TuiKey.End | TuiKey.PageUp | TuiKey.PageDown | TuiKey.F(_) | TuiKey.CapsLock |
          TuiKey.ScrollLock | TuiKey.NumLock | TuiKey.PrintScreen | TuiKey.Pause | TuiKey.Menu | TuiKey.Media(_) |
          TuiKey.Modifier(_) =>
        None

  private def digit(code: TuiKey): Option[Int] =
    code match
      case TuiKey.Char(codePoint) if Character.isDigit(codePoint) =>
        val raw = Character.getNumericValue(codePoint)
        if raw >= Slot.Min && raw <= Slot.Max then Some(raw) else None
      case _                                                      => None
