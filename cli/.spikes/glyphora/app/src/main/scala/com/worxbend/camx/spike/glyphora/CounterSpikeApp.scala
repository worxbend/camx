package com.worxbend.camx.spike.glyphora

import io.worxbend.tui.dsl.* // documented exception: tui-dsl is designed as one-import vocabulary

import java.util.concurrent.atomic.AtomicReference

/** A counter fed by a background [[TickFeed]], bumped by a key, plus a hold indicator driven by press and release.
  *
  * The hold indicator is the hold-to-jog shape: a press starts, a release stops. Releases exist only under
  * `RunnerConfig.withKeyEventTypes` on a kitty-protocol terminal, and reach only the focused element's `onKeyRelease`
  * (never `bindings`), which is why the root panel is `focusable`.
  */
final class CounterSpikeApp(feed: TickFeed) extends TuiApp:

  private val count: Signal[Long]   = Signal(0L)
  private val held: Signal[Boolean] = Signal(false)
  private val running               = AtomicReference[Option[RunningFeed]](None)

  /** Cross-thread read for tests; `Signal.peek` is volatile. */
  def countNow: Long = count.peek

  def isHeld: Boolean = held.peek

  override def config: RunnerConfig = RunnerConfig.Default.withKeyEventTypes

  override def bindings: KeyBindings = KeyBindings(
    binding("+", "add ten")(count.update(_ + CounterSpikeApp.Bump)),
    binding("q", "quit")(quit()),
  )

  override def onStart(): Unit =
    running.set(Some(feed.start(UiDispatch(RenderThread.capture()), () => count.update(_ + 1))))

  override def onStop(): Unit =
    running.getAndSet(None).foreach(_.stop())

  def view(using ReactiveScope, Theme): Element =
    scaffold(statusBar = Some(statusBar(bindings))) {
      centered(CounterSpikeApp.Width, CounterSpikeApp.Height) {
        panel("Spike")(
          text(s"Count: ${count.get}").bold,
          text(if held.get then "jog: HELD" else "jog: idle"),
        ).rounded.focusable.onKeyEvent(press).onKeyRelease(release)
      }
    }

  private def press(key: KeyEvent): Boolean =
    val isJogKey = key.code == CounterSpikeApp.JogKey
    if isJogKey then held.set(true)
    isJogKey

  private def release(key: KeyEvent): Boolean =
    val isJogKey = key.code == CounterSpikeApp.JogKey
    if isJogKey then held.set(false)
    isJogKey

object CounterSpikeApp:
  val Bump: Long      = 10L
  val JogKey: KeyCode = KeyCode.Char('j')
  val Width: Int      = 30
  val Height: Int     = 6
