# glyphora for the CAMX CLI: cheat sheet

Use `com.worxbend::tui-dsl:0.20.0` from Maven Central, with `tui-test:0.20.0` for tests only.
Every snippet marked **verified** compiled under `-Werror` and ran in
`cli/.spikes/glyphora`. Run them with
`./mill app.test` (4 Pilot tests pass) and `./mill app.nativeImage` (the binary builds).
Unmarked statements come from glyphora's v0.20.0 sources and docs.

Source read: `/home/worxbend/Projects/glyphora`, at tag `v0.20.0` for the API and at HEAD (`0.21.1`) for the diff.

---

## 1. Which version to use

| | 0.20.0 | 0.21.1 |
|---|---|---|
| On Maven Central | yes (POM returns 200) | no (`0.21.0` and `0.21.1` POMs return 404; metadata `latest` = 0.20.0) |
| How to get it | coursier | `./mill __.publishLocal` from the glyphora checkout |
| What changed | baseline | 89 commits; 105 main-source files, +2955/-1860 lines |

What 0.21.x breaks or adds (from `website/docs/versioning.md#migrating-to-0210`):

- Keymap ids gain the reserved `framework.` prefix. Adds `Keymap.validate` and `rebindEither`.
- Public tuples become named records: `GridCell` becomes `GridEntry`, `Rgb`, `LexedLine`, `TextRange`, `Accordion.Section`, toolbar and menu records.
- `ImageIoLoader` becomes explicit. `SyntaxHighlighter(lexer = …)`.
- Adds `TuiApp.focusKey`, `Backend.redrawOwed`, and the composer moves to `tui-widgets`.
- Fixes: terminal input handover on suspend and external editor, redraw after a failed draw, hook lifetimes, pointer capture, key-sequence and click timing, secret-input leaks.

None of the APIs this CLI needs changed between the two versions. I diffed the signatures of `TuiApp`,
`RenderThread`, `RunnerConfig`, `Async`, `Signal` (`Reactive.scala`), `Event`, `KeyBindings` and `Pilot`.
The only changes are the additive `TuiApp.focusKey` and `KeyBindings.rebindEither`.

**Recommendation: 0.20.0.** The build stays reproducible from Central with no local publishing step. Move to
0.21.x once it is on Central. Upgrade earlier only if we hit one of the fixed bugs listed above. The likely one is
suspend/resume handover, if we ever add `suspend` or `$EDITOR`.

---

## 2. Build (verified)

Mirrors glyphora's `build.mill`. Mill 1.1.9 (`.mill-version`), launcher copied from glyphora, `.mill-jvm-version` =
`temurin:25`.

```scala
object app extends SbtModule with NativeImageModule with ScalafixModule {
  def scalaVersion = "3.9.0"
  def jvmVersion   = "graalvm-community:25.0.2"   // Mill downloads it; scalac also runs on it, hence -release:25
  def scalacOptions = super.scalacOptions() ++ Seq(
    "-deprecation", "-feature", "-unchecked",
    "-Wunused:imports,privates,locals,explicits,implicits,patvars", // = -Wunused:all minus `nowarn`, see below
    "-Werror", "-release:25",
  )
  def mvnDeps = Seq(mvn"com.worxbend::tui-dsl:0.20.0", mvn"io.getkyo::kyo-core:1.0.0-RC7")
  private def quietJdkFlags = Seq("--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED")
  def forkArgs = super.forkArgs() ++ quietJdkFlags
  def nativeImageOptions = Seq(
    "--no-fallback",
    "--enable-native-access=ALL-UNNAMED",
    "-J--sun-misc-unsafe-memory-access=allow",
  )
  object test extends SbtTests with TestModule.Munit with ScalafixModule {
    def forkArgs = super.forkArgs() ++ quietJdkFlags
    def testForkGrouping = Task { discoveredTestClasses().map(Seq(_)) } // one JVM per suite, as glyphora does
    def mvnDeps = super.mvnDeps() ++ Seq(mvn"org.scalameta::munit:1.3.6", mvn"com.worxbend::tui-test:0.20.0")
  }
}
```

Three findings from the spike, each reproduced:

1. **Kyo forces one change to `-Wunused:all` under `-Werror`.** Kyo 1.0.0-RC7's inline operations carry
   `@nowarn("msg=anonymous")`: `<`.map, `andThen`, `Loop.forever`, `Abort.fail`. When they inline into our code,
   scalac 3.9.0 reports `[warn] @nowarn annotation does not suppress any warnings`, usually with no source position.
   The build then fails with `No warnings can be incurred under -Werror`.
   `-Wunused:all,-nowarn` is rejected (`invalid choice(s) for -Wunused: -nowarn`). The working fix lists the other
   choices explicitly: `imports,privates,locals,explicits,implicits,patvars`. This loses one check, unused `@nowarn`.
   A scalafix or grep rule that bans `@nowarn` in our sources makes up for it. Glyphora alone does not trigger this.
2. **The JDK 25 `sun.misc.Unsafe` warning lands on the TUI.** The first Scala 3 lazy val (`scala.runtime.LazyVals$`)
   prints 4 `WARNING:` lines to stderr. In the native binary they printed *inside the alternate screen*, right after
   `ESC[?1049h`. A native image keeps the *builder's* policy, so the fix is the builder flag
   `-J--sun-misc-unsafe-memory-access=allow`. After rebuilding, the warning count in the pty output was 0. For JVM runs
   and tests, use `forkArgs`.
3. **Test isolation.** `RenderThread`'s registry and `AnimationClock` are process-global. Use one JVM per suite
   (`testForkGrouping`). Pilot works with MUnit; nothing in `tui-test` needs ScalaTest.

---

## 3. App entry point and lifecycle

- `trait TuiApp`: implement `def view(using ReactiveScope, Theme): Element`. Optional overrides: `config`,
  `bindings`, `theme`, `onStart`, `onStop`, `onTick`, `onResize`, `onInterrupt`, `onTerminalFocus`.
- `TuiApp.main` **discards `args`** (`val _ = args`). The CLI needs its own `main` that parses arguments and then calls
  `app.run()`.
- `run(): Either[RunnerError, Unit]` blocks the calling thread until the app quits. That thread *becomes* the render
  thread. `runWith(backend)` does the same over a given backend; tests use it.
- With no TTY, `run()` returns `Left(RunnerError.Backend(UnsupportedTerminal))`. The message is
  `terminal not supported: dumb terminal (no TTY attached)`. Opt into `RunnerConfig.nonInteractive` to print a frame
  instead.
- `onStart()` runs on the render thread before the first frame. It is the only correct place to capture the render
  loop and start background work. `Async`/`RenderThread.capture()` called from a constructor or field initialiser
  attach to no loop.
- `onStop()` runs on *every* exit path: `quit()`, Ctrl+C, end of stdin, a backend failure, a handler that throws. It
  can run without `onStart` when preparation failed, so it must tolerate "never started".
- `quit()` is safe from handlers and does nothing when not running.
- The default `onInterrupt()` returns `false`, so Ctrl+C quits cleanly. On a kitty terminal Ctrl+C arrives as a key,
  and that path also ends in a clean quit.
- `TuiApp` captures `System.out`/`System.err` into `printAbove` by default (`RunnerConfig.captureStdio`). Stray
  logging does not corrupt the frame, but it still lands in scrollback. The JVM's own startup warnings print before
  capture starts (finding 2).
- Keep the app a `class` and build a fresh instance per test. State lives on the instance and is never reset.

Own entry point (**verified**, `Main.scala`):

```scala
object Main:
  def main(args: Array[String]): Unit =
    val app = CounterSpikeApp(KyoTicker(200L.millis))   // parse args first in the real CLI
    app.run() match
      case Right(())   => ()
      case Left(error) =>
        System.err.println(s"camx: ${error.message}")    // stdout is where the UI was drawn
        sys.exit(1)
```

---

## 4. State: Signal and Computed, and the render-thread rule

| Operation | Thread | Notes |
|---|---|---|
| `Signal(initial)` | any (binds to owner on first owner access) | hold immutable values; equal `set` notifies nobody |
| `signal.get` (in `view`) | render thread | tracked: `view` re-runs when it changes |
| `signal.set` / `update` | **render thread only** | foreign owner, or off-thread with a runner live: `IllegalStateException` |
| `signal.peek` | **any thread** | `@volatile`, untracked; what tests and background readers use |
| `Computed { … }` | render thread only, both read and write | declare as a **field**, never inside `view` |
| `reactive.map(f)` | per-read derived view | safe inside `view` |

Rules:

- `view` is a pure function of signals. No IO and no blocking.
- Handlers (`binding`, `onKeyEvent`, `onTick`, `onStart`/`onStop`) already run on the render thread.
- Never block in a handler, `view`, `onTick` or a callback. One slow callback stalls input and repaint.
- Do not share one live graph between two runners. Pass immutable snapshots across.

---

## 5. Layout and widgets (verified, `TelemetryPreviewApp.scala`)

```scala
import io.worxbend.tui.dsl.* // one-import vocabulary; the documented wildcard exception

def view(using ReactiveScope, Theme): Element =
  scaffold(
    topBar = Some(topBar("camx", right = snapshot.host)),
    statusBar = Some(statusBar(bindings)),          // key hints straight from KeyBindings
  ) {
    row(axes.fill(2), details.fill(1)).gap(1)        // weighted columns
  }

private def axes(using Theme): Element =
  panel("Axes")(
    row(text("Pan").length(5), gauge(panRatio).label(f"$panDegrees%.1f°").fill).length(1),
    sparkline(rssiHistory).length(1),                // Seq[Long]; pin `.max(n)` to stop autoscaling
    notice("motors armed", NoticeLevel.Warning).length(1),
  ).rounded

private def details(using Theme): Element =
  panel("State")(
    row(badge(NoticeLevel.Success), text(" online")).length(1),
    table(fields.map((k, v) => Seq(k, v)), Constraint.Length(8), Constraint.Fill(1)).header("field", "value").fill,
  ).rounded
```

- Sizing: inside a `row`, `.length(n)` counts columns; inside a `column`, it counts rows. Also `.fill`, `.fill(w)`,
  `.percent`, and `Constraint.{Length, Percentage, Ratio, Min, Max, Fill, Auto, Bounded}`.
- Also on hand: `centered(w, h)(e)`, `column`, `grid(cols, rows, gap)`, `dock`, `layers(base, overlays*)`,
  `spacer`, `rule(label)`, `progressBar(ratio)`, `spinner(label)` (needs `ReactiveScope`), `helpOverlay(bindings)`,
  `dataTable` (sortable, selectable), and `Screen` with `pushScreen`/`popScreen` for modals.
- `-Wunused:implicits` flags a helper that declares `(using ReactiveScope, Theme)` but uses only one of them. Ask
  only for what the helper reads. `spinner` and `.get` need `ReactiveScope`; panels, gauges and notices need `Theme`.
- Show colour *and* a word for state, as the airsensor example does. The tests can run `pilot.a11yReport(app)`,
  glyphora's accessibility audit.

---

## 6. Keys, key repeat and key release (hold-to-jog)

```scala
override def bindings: KeyBindings = KeyBindings(
  binding("+", "add ten")(count.update(_ + 10)),     // spec string; malformed spec throws at construction
  binding("q", "quit")(quit()),
  binding("esc", "quit")(quit()).copy(showInHints = false),
)
```

- Specs look like `"left"`, `"shift+left"`, `"ctrl+c"`, `"space"`, `"esc"`, `"enter"`, and sequences like `"g g"`. The
  same strings drive `pilot.press(...)`.
- Bindings feed dispatch, the status bar, the help overlay and the Ctrl+P palette.
- Order: the focused element's `onKeyEvent`, then its ancestors (`true` consumes), then the top screen's
  `Screen.bindings` merged over the app's `bindings`, then the framework keys (unconsumed Ctrl+P opens the palette,
  Ctrl+C quits).

**Key repeat.** There is no `KeyRepeat` event, on purpose. Holding a key on a legacy terminal gives a stream of
ordinary presses at the OS repeat rate, after the initial repeat delay (typically 250-600 ms). The kitty protocol's
auto-repeat is also mapped to a press.

**Key release.** `Event.KeyRelease` arrives only when both hold:

1. `config = RunnerConfig.Default.withKeyEventTypes`. **Verified**: the binary then pushes kitty flags 3
   (`ESC[>3u`).
2. The terminal speaks the kitty keyboard protocol with event types: kitty, WezTerm, foot and Ghostty. Not tested
   here; check the user's terminal.

A release goes **only** to the focused element's `.onKeyRelease` and its ancestors. It never reaches `bindings`.
So the jog surface must be a focused element (**verified** with `Pilot.release`):

```scala
override def config: RunnerConfig = RunnerConfig.Default.withKeyEventTypes

panel("Spike")(...).rounded.focusable.onKeyEvent(press).onKeyRelease(release)

private def press(key: KeyEvent): Boolean =      // true = consumed; false falls through to bindings
  val isJogKey = key.code == KeyCode.Char('j')
  if isJogKey then held.set(true)
  isJogKey
```

**Hold-to-jog design.** A release is an enrichment, never the only stop path:

- A press starts or refreshes the jog and records `lastPressNanos`.
- A release stops at once, on kitty terminals.
- Deadman fallback, for all terminals: on a tick (for example `Async.every(50.millis)` or a Kyo fiber), stop when
  `now - lastPressNanos` exceeds a grace period. The grace must exceed the OS *initial* repeat delay, or the first
  hold stutters. Suggested: about 600 ms before the first repeat, about 150 ms after repeats begin. On legacy
  terminals, show an "auto-stop after release" hint.
- Space or Esc always sends an explicit stop. On `onStop`, send a stop before tearing down. Firmware heartbeat and
  deadman rules come from the protocol research.

Mouse (not verified): `RunnerConfig.withMouse(MouseCaptureMode.Buttons)`, `.onClick { … }`,
`.onMouse(ctx => …)`, `button(label)(action)`.

---

## 7. Timers and animation

- Glyphora-native: `Async.every(d)(body)` and `Async.after(d)(body)` return a `Cancelable`. The body runs on the
  render thread. Arm them in `onStart` and cancel in `onStop`. `every` first fires *after* one interval.
- `RunnerConfig(tickRate = Some(100.millis))` with `override def onTick()` gives a whole-app heartbeat. A tick that
  changes no signal costs no repaint.
- `Async.runCatching(work)(either => …)` runs blocking work on glyphora's daemon pool and delivers on the render
  thread. `Async.scope()` gives owner-scoped tasks, with `latest(key)` for latest-wins.
- Admission is bounded: 1024 pending callbacks per owner. Beyond that, `RejectedExecutionException` is thrown
  synchronously. It is never a silent drop.
- `spinner`, `toast` and `signal.animateTo` animate on the run's ambient ticker.

Name clash: `kyo.Async`, `kyo.Signal`, `kyo.Clock` and `kyo.Console` collide with glyphora's `Async`, `Signal` and
`Console` under two wildcard imports. Keep Kyo code and view code in separate files. Import Kyo names explicitly:
`import kyo.{<, Abort, AllowUnsafe, Async, Duration, Fiber, Loop, Sync}`.

---

## 8. Integration pattern: an external effect runtime (Kyo) (verified)

Glyphora owns exactly one thread: the one that calls `app.run()`. Kyo owns its scheduler. The two talk through two
narrow doors.

```
          ┌─────────── render thread (main) ───────────┐        ┌──── Kyo scheduler ────┐
 keys ──► │ handler ──► CommandSink.submit(cmd) ───────┼──────► │ fiber: HTTP POST …     │
          │                                            │        │                        │
 frame ◄─ │ Signal.set ◄── RenderLoop.execute(update) ◄┼─────── │ fiber: poll /api/state │
          └────────────────────────────────────────────┘        └────────────────────────┘
```

**Kyo → UI.** Capture the loop in `onStart`. Kyo fibers submit closures through it. Retirement and overload become
typed errors (`UiDispatch.scala`):

```scala
enum DispatchFailure:
  case UiStopped, UiOverloaded

final class UiDispatch(owner: RenderThread.RenderLoop):
  def submit(update: () => Unit): Either[DispatchFailure, Unit] =
    try Either.cond(owner.execute(update()), (), DispatchFailure.UiStopped)   // false = runner retired
    catch case _: RejectedExecutionException => Left(DispatchFailure.UiOverloaded)
```

`RenderLoop.execute` runs inline when called on its own render thread and queues otherwise. It returns `false` once
retired and throws `RejectedExecutionException` at capacity. Accepted work can still be dropped at shutdown.

**Kyo fiber started from `onStart`, stopped in `onStop`** (`KyoTicker.scala` + `CounterSpikeApp.scala`):

```scala
final class KyoTicker(period: Duration) extends TickFeed:
  def start(dispatch: UiDispatch, onTick: () => Unit): RunningFeed =
    import AllowUnsafe.embrace.danger            // onStart is the unsafe edge of the Kyo world
    val fiber = Fiber.Unsafe.init(ticks(dispatch, onTick))
    () =>
      val _ = fiber.interrupt()

  private def ticks(dispatch: UiDispatch, onTick: () => Unit): Nothing < (Async & Abort[DispatchFailure]) =
    Loop.forever {
      Async.sleep(period).andThen(Sync.defer(dispatch.submit(onTick))).map(delivered => Abort.get(delivered))
    }

// in the TuiApp
private val running = AtomicReference[Option[RunningFeed]](None)
override def onStart(): Unit =
  running.set(Some(feed.start(UiDispatch(RenderThread.capture()), () => count.update(_ + 1))))
override def onStop(): Unit = running.getAndSet(None).foreach(_.stop())
```

The fiber also ends by itself, with `Abort[DispatchFailure]`, the first time the UI refuses an update. A feed that
outlives its app cannot spin.

**UI → Kyo.** A handler must not block. Give it a non-blocking `CommandSink.submit(cmd): Unit` backed by Kyo, for
example `Fiber.Unsafe.init(send(cmd))` per command, or an unsafe offer to a Kyo `Channel` drained by one fiber.
`Fiber.Unsafe.init` from the render thread is verified above. The channel variant belongs to the Kyo research.
Results come back through `UiDispatch`.

Recommended guidelines for the CLI:

- Plain `main`: parse args. One-shot CLI commands run through Kyo (`KyoApp.Unsafe.runAndBlock(timeout)(program)`).
  TUI mode calls `app.run()` on the main thread. Do not call `app.run()` inside a Kyo fiber; it would pin a scheduler
  worker for the whole session.
- For telemetry, keep the newest snapshot in one place and post coalesced updates (`Signal.set(snapshot)`). Do not
  post one closure per sample. Equal values notify nobody.
- Log `UiOverloaded`. Never drop it silently. The spike leaves this out; the CLI must add it.

---

## 9. Quitting and terminal restore (verified on the native binary)

| Scenario | Command | Result |
|---|---|---|
| no TTY | `timeout 10 native-executable </dev/null` | exit 1, `camx-spike: terminal not supported: dumb terminal (no TTY attached)` |
| `+` then `q` in a pty | `script -qfec … ` with input piped in | exit 0. Kyo ticks drew 1…5, `+` jumped to 15, ticks continued to 20 |
| Ctrl+C (`\x03`) in a pty | same | exit 0 |

In both pty runs the output ended with `ESC[?1049l` (alternate screen left), `ESC[<u` (kitty flags popped) and the
mode resets, so the terminal was restored. `onStop` also runs when a handler throws (TuiApp contract; not exercised).

---

## 10. Testing with Pilot (verified, 4 tests pass; a deliberately broken assertion fails)

```scala
class CounterSpikeAppSuite extends munit.FunSuite:
  private val silentFeed: TickFeed = (_, _) => () => ()   // no background ticks: exact assertions

  test("the + binding adds ten and q quits"):
    val app = CounterSpikeApp(silentFeed)
    Pilot.using(Size(40, 10))(backend => app.runWith(backend)) { pilot =>
      pilot.waitForIdle().press("+").waitForIdle()
      assertEquals(app.countNow, 10L)                      // countNow = count.peek (volatile, any thread)
      assert(pilot.screenText.contains("Count: 10"), pilot.screenText)
      pilot.press("q")
      assert(pilot.awaitTermination())
    }

  test("a Kyo fiber feeds the counter through the render thread"):
    val app = CounterSpikeApp(KyoTicker(20L.millis))
    Pilot.using(Size(40, 10))(backend => app.runWith(backend)) { pilot =>
      pilot.waitUntil("three Kyo ticks to render")(app.countNow >= 3L)   // poll, never sleep
      ...
    }

  // hold: pilot.press("j") … pilot.release("j")  →  Event.KeyRelease reaches .onKeyRelease
```

- `Pilot.using(size)(backend => app.runWith(backend))(body)` runs the app on a background thread over a
  `HeadlessBackend`. It closes the runner even when an assertion fails. It rethrows an app crash or a
  `Left(RunnerError)` on the test thread.
- `press(specs*)`, `release(specs*)`, `typeText`, `paste`, `resize`, `click`, `tick`, `interrupt()`.
- After posting input, call `waitForIdle()` before asserting. For async deliveries (Kyo, `Async`), use
  `waitUntil(description)(cond)`. `waitForIdle` only proves that the event queue drained.
- `readOnRenderThread(expr)` reads `Computed` values. `screenText`, `screenLines`, `cellAt` and
  `assertGolden(name)` support golden frames.
- Inject the fake (`TickFeed`, and later the camera client) through the constructor. Every mutating behaviour is
  tested against a fake. Never against the real camera.

---

## 11. Native image (verified)

- `./mill app.nativeImage` builds `out/app/nativeImage.dest/native-executable` in about 33-44 s once GraalVM is cached.
  The binary is 30.3 MB and needs no reflection config. The image included `kyo-core` (300 kB of code) and the four
  tui jars.
- Keep `--no-fallback`. Glyphora uses no reflection, and CI-style checks reject `java.lang.reflect` and
  `Class.forName`.
- For binaries that run on other machines, add `-march=compatibility` (and optionally `-Os`). Otherwise the default
  `x86-64-v3` refuses to start on older CPUs.
- Smoke test: start the binary with no TTY and expect exit 1 with the message above. A hang or a stack trace is a
  failure.

---

## 12. Pitfalls checklist

- [ ] Start background work in `onStart`, never in a constructor. Cancel or interrupt it in `onStop`.
- [ ] Write signals only on the render thread. Read cross-thread with `peek`.
- [ ] Never declare a `Computed` inside `view`.
- [ ] Hold immutable values in signals. An in-place mutation is `==` to itself and never repaints.
- [ ] A key release reaches only a focused element's `.onKeyRelease`, never `bindings`.
- [ ] Hold-to-jog needs a deadman timeout that exceeds the OS initial repeat delay.
- [ ] Do not wildcard-import both `kyo.*` and `io.worxbend.tui.dsl.*` in one file (`Async`, `Signal` and `Console`
      clash).
- [ ] `-Wunused:all` with Kyo fails `-Werror`. Use the explicit list from §2.
- [ ] Set the `sun.misc.Unsafe` flag in `forkArgs` (JVM) and as `-J…` in `nativeImageOptions` (native).
- [ ] Use one JVM per test suite.
- [ ] Write our own `main`, because `TuiApp.main` drops args. Print errors to stderr and exit non-zero.
- [ ] Never block in a handler or a callback. The render loop drains in bounded batches.

---

## 13. Spike file map

`/home/worxbend/Projects/camx/cli/.spikes/glyphora/`

- `build.mill`, `.mill-version` (1.1.9), `.mill-jvm-version` (temurin:25), `mill`, `.scalafmt.conf`, `.scalafix.conf`
  (copied from glyphora)
- `app/src/main/scala/com/worxbend/camx/spike/glyphora/`
  - `UiDispatch.scala`: the Kyo → UI door, typed `DispatchFailure`
  - `KyoTicker.scala`: a Kyo fiber feed, `TickFeed` and `RunningFeed`
  - `CounterSpikeApp.scala`: counter, `+` binding, `q` quit, press/release hold indicator
  - `TelemetryPreviewApp.scala`: compile check for the widget vocabulary
  - `Main.scala`: own entry point
- `app/src/test/scala/.../CounterSpikeAppSuite.scala` (3 tests), `TelemetryPreviewAppSuite.scala` (1 test)

Gates run: `app.compile` (-Werror) passed; `app.test` 4/4 passed; scalafmt `checkFormatAll` exit 0; scalafix
`__.fix --check` exit 0; `app.nativeImage` exit 0.
