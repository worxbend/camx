# Kyo core cheat sheet (Kyo 1.0.0-RC7, Scala 3.9.0, Mill 1.1.9, GraalVM CE 25.0.2)

Practical notes for the CAMX CLI/TUI. Sources: the Kyo repo at tag `v1.0.0-RC7` (`AGENTS.md`, the READMEs of
`kyo-core`, `kyo-prelude`, `kyo-kernel`, `kyo-data`, `kyo-direct`, `kyo-combinators`, `kyo-test`) and the
`-sources.jar` files on Maven Central. Kyo has no `llms.txt`; the READMEs and the sources are the primary material.

Tags used below:

- **[V]** compiled and run in the spike at `cli/.spikes/kyo-core` (strict flags, `-Werror`), JVM and native.
- **[S]** read in the RC7 source code, not run.
- **[R]** taken from the RC7 README, not run.

## 1. What was proven

| Claim | Result |
| --- | --- |
| `kyo-core` 1.0.0-RC7 compiles under glyphora's flags plus Kyo's required flags with `-Werror` | [V] yes, with one `-Wconf` line (section 2) |
| `KyoApp` with a 200 ms ticking fiber over a 1 s window, deadline, typed `Abort` | [V] JVM: 6 ticks; native: 5 ticks (window boundary, see pitfall 6) |
| Typed error at the edge rendered by us, exit code chosen by us | [V] exit 0 / 1 / 1 for ok / too few ticks / bad argument, no stack trace |
| `kyo-test` runs under Mill (`testFramework = "kyo.test.runner.SbtFramework"`) | [V] 6 leaves pass, 8 of 8 repeated runs green, a broken assertion fails the run with exit 1 |
| Virtual time (`Clock.withTimeControl`) drives periodic and timeout tests with no real sleeps | [V] |
| GraalVM native image with `--no-fallback`, no reflection or proxy config written by us | [V] 22 MB binary, built in 23 to 33 s, peak builder RSS 3.2 GB |
| `KyoApp` SIGINT handling works in the native binary | [V] SIGINT gives a clean `exit(130)`, nothing on stderr |
| Native start-up | [V] about 91 ms to exit on an argument error, against about 295 ms on the JVM |
| `kyo-direct` under `-Wunused:all -Werror` | [V] **fails**; see section 9 |

## 2. Build setup (Mill)

Maven Central coordinates (all published for Scala 3.9.0): `io.getkyo::kyo-core`, `kyo-prelude`, `kyo-data`,
`kyo-kernel`, `kyo-combinators`, `kyo-direct`, `kyo-test-runner` (tests). There is no `kyo-test` JVM artifact at
RC7; the test API is `kyo-test-api`, pulled in by `kyo-test-runner`.

The spike's module, verified [V] (`cli/.spikes/kyo-core/build.mill`):

```scala
object app extends SbtModule with ScalafixModule with NativeImageModule {
  def scalaVersion = "3.9.0"
  private val kyoVersion = "1.0.0-RC7"

  def scalacOptions = super.scalacOptions() ++ Seq(
    "-deprecation", "-feature", "-unchecked",
    "-Wunused:all",
    // Kyo's inline suspension methods carry `@nowarn("msg=anonymous")`; inlined at a call site it suppresses nothing,
    // and `-Wunused:all` (which includes `nowarn`) reports it without a position. Silence exactly that message.
    "-Wconf:msg=@nowarn annotation does not suppress any warnings:s",
    "-Wvalue-discard", "-Wnonunit-statement", "-language:strictEquality",
    "-Werror", "-release:25",
  )
  def mvnDeps   = Seq(mvn"io.getkyo::kyo-core:$kyoVersion")
  def jvmVersion = "graalvm-community:25.0.2"

  private val unsafeMemoryAccess = "--sun-misc-unsafe-memory-access=allow"
  def nativeImageOptions = Seq("--no-fallback", "--enable-native-access=ALL-UNNAMED", s"-J$unsafeMemoryAccess")
  def forkArgs = Seq(unsafeMemoryAccess)

  object test extends SbtTests with ScalafixModule {
    def mvnDeps       = Seq(mvn"io.getkyo::kyo-test-runner:$kyoVersion")
    def testFramework = "kyo.test.runner.SbtFramework"
    def forkArgs      = Seq(unsafeMemoryAccess)
  }
}
```

Why each extra line:

- `-Wvalue-discard`, `-Wnonunit-statement`, `-language:strictEquality`: the Kyo README lists them as required.
  A computation `A < S` written as a statement and not sequenced is silently dropped; these flags make that a compile
  error. `strictEquality` caused no friction in the spike (`derives CanEqual` on our enum was enough; `Result`
  comparison in tests compiled).
- `-Wconf:msg=@nowarn annotation does not suppress any warnings:s`: without it **every** call to an inline Kyo
  suspension (`Abort.when`, `Async.timeoutWithError`, ...) fails the build with
  `[warn] @nowarn annotation does not suppress any warnings` and no source position. `-Wunused:all,-nowarn` is
  rejected by scalac 3.9.0 (`invalid choice(s) for -Wunused: -nowarn`), so `-Wconf` is the narrow fix. Cost: an
  unused `@nowarn` in our own code is no longer reported.
- `-J--sun-misc-unsafe-memory-access=allow`: see pitfall 1.

Commands that were run [V]: `./mill app.compile`, `./mill app.test`, `./mill app.run [args]`,
`./mill app.nativeImage`, `./mill mill.scalalib.scalafmt.ScalafmtModule/checkFormatAll __.sources`,
`./mill __.fix --check`. The binary lands at `out/app/nativeImage.dest/native-executable`.

## 3. The model in five rules

1. `A < S` is "an `A`, pending effects `S`". `S` is an intersection: `Int < (Async & Abort[CamxError])`. A plain
   value lifts to `A < Any` on its own: no `pure`, no `succeed`. [R]
2. `map` and `flatMap` are the same method and accept `A => B` or `A => B < S2`; rows merge. Prefer `map` and
   for-comprehensions (monadic style is Kyo's documented default). `a.andThen(b)` sequences and keeps `b`'s value;
   `.unit` drops a value. [R][V]
3. Handlers remove one effect each: `Abort.run`, `Env.run(v)`, `Var.run(init)`, `Scope.run`, `Emit.run`.
   `.handle(h1, h2, ...)` chains them top-down. `.eval` only compiles once the row is empty of side effects. [R]
4. Handler order changes the result type (`Abort` inside `Var` keeps state on failure, outside drops it). [R]
5. `Sync` and `Async` are never run by hand in application code: the `KyoApp` `run` block discharges
   `Async & Scope & Abort[Any]`. [R][S]

Imports: `import kyo.*` brings in everything (effects, `Maybe`, `Result`, `Chunk`, `Duration`, `Fiber`,
`Channel`, ...). Tests add `import kyo.test.*`. Gotcha: `kyo.System` shadows `java.lang.System`; write
`java.lang.System` in full when needed. [R]

## 4. Effects and primitives, one line each

| Need | Use | Row / notes |
| --- | --- | --- |
| Suspend a side effect | `Sync.defer(expr)` | `A < Sync` [R] |
| Sleep, park, race, timeout | `Async.sleep(d)`, `Async.timeout(d)(v)`, `Async.timeoutWithError(d, Result.Failure(e))(v)`, `Async.race`, `Async.raceFirst` | `Async` [V for sleep and timeoutWithError] |
| Typed failure | `Abort.fail(e)`, `Abort.when(cond)(e)`, `Abort.get(either/option/result)`, `Abort.catching[Ex](f)(expr)` | `Abort[E]`; handle with `Abort.run` (gives `Result`), `Abort.recover`, `Abort.fold` [V for fail/when/get/run/recover] |
| Dependency the compiler must see | `Env.get[R]`, `Env.use[R](f)`, discharge with `Env.run(v)` or `Env.runLayer(...)` (needs `Memo.run`) | `Env[R]` [R] |
| Contextual value with a default | `Local.init(default)`, `.let(v)(body)` | not in the row [R] |
| Pure state threaded through a computation | `Var.get/set/update`, `Var.run(init)`, `Var.runTuple(init)` | `Var[V]`; not shared across fibers [R] |
| Push values to a consumer | `Emit.value(v)`, `Emit.run`, `Emit.runForeach(f)`; `Stream[V, S]` is built on it | `Emit[V]` [R] |
| Resources and lifetimes | `Scope.acquireRelease(acquire)(release)`, `Scope.acquire(autoCloseable)`, `Scope.ensure(f)`, `Scope.run` | `Scope`; releases run in reverse order, exactly once, also on interrupt [V for acquireRelease] |
| Lightweight bracket inside one expression | `Sync.acquireReleaseWith(a)(release)(use)`, `Sync.ensure(fin)(v)` | `Sync` [R] |
| Shared state across fibers | `AtomicInt`, `AtomicLong`, `AtomicBoolean`, `AtomicRef[A]` (`init`, `get`, `set`, `updateAndGet`, `incrementAndGet`) | `Sync` [V for AtomicInt] |
| Reactive value (UI state) | `Signal.initRef(v)`: `current`, `set`, `updateAndGet`, `next`, `streamChanges` | latest-value semantics, may skip intermediates [R] |
| Hand-off with back-pressure | `Channel.init[A](capacity)`: `put`/`take` park, `offer`/`poll` do not; `close` vs `closeAwaitEmpty` | `Abort[Closed]`; capacity rounds up to a power of two [R] |
| Queue with overflow policy | `Queue.Unbounded.initSliding(capacity)` (drop oldest), `initDropping` | [R] |
| Broadcast | `Hub.init[A](capacity)`, `hub.listen` | a stalled listener stalls the hub [R] |
| Clock | `Clock.now` (wall), `Clock.nowMonotonic`, `Clock.stopwatch`, `Clock.deadline(d)` | `Sync` [R] |
| Console | `Console.printLine`, `Console.printLineErr`, `Console.readLine` (`Abort[IOException]`) | print methods never fail; check `Console.checkErrors` [V for printLine/printLineErr] |
| Logging | `Log.info/warn/error`; default level `warn`, async, `Log.flush` | do not log to stdout under a TUI [R] |
| Retry with policy | `Retry[E](Schedule.fixed(500.millis).take(5))(v)` | only `E` retried, panics stop it [R] |
| Fork explicitly | `Fiber.init(v)` (scoped, interrupted when the scope closes); `Fiber.initUnscoped` (leak risk) | `fiber.get`, `fiber.interrupt`, `fiber.interruptAwait` [V for Fiber.init/get] |
| Bridge a Java `CompletableFuture` | `Async.fromCompletableFuture(cf)` | cancels the future on interrupt, failure becomes `Abort[Throwable]`. `fromCompletionStage` abandons the stage and panics instead [S] |

## 5. Entry point and the edge [V]

`KyoApp`'s `run` block takes `A < (Async & Scope & Abort[Any])`. What the runner does with the outcome [S]
(`kyo/internal/KyoAppRunner.scala`):

- success with `()`: prints nothing, exit 0;
- success with another value: prints it to stdout (end `run` blocks in `Unit`);
- failure with a non-`Throwable` error: wraps it in `KyoApp.FailureException`, which is a `Throwable`, so it is
  printed **and rethrown**: the user sees `Failure(kyo.KyoApp$FailureException: Uncaught error TooFewTicks(50,6))`
  plus `Exception in thread "main" ...`, exit 1. Observed [V]. Not acceptable for a CLI.
- SIGINT / SIGTERM: interrupts the program, exits 130 / 143 without output [S], native SIGINT verified [V].

So a CLI must recover its own error type at the edge and pick the exit code. Verified pattern
(`Main.scala`):

```scala
object Main extends KyoApp:

  private val ExitFailure: Int = 1

  run(Abort.recover[SpikeError](report)(program))

  private def program: Unit < (Async & Abort[SpikeError]) =
    for
      expected <- expectedTicks
      ticks    <- Ticker.countTicks(TickPeriod, TickWindow).map(Ticker.requireTicks(expected))
      _        <- Console.printLine(s"ticks in ${TickWindow.show}: $ticks")
      outcome  <- Abort.run[SpikeError](Reply.await(ReplyDeadline)(Async.sleep(SlowReplyDelay).andThen("late reply")))
      _        <- Console.printLine(describe(outcome))
    yield ()

  private def expectedTicks: Int < Abort[SpikeError] =
    args.headMaybe match
      case Absent       => DefaultExpectedTicks
      case Present(raw) => Abort.get(raw.toIntOption.toRight(SpikeError.InvalidArgument(raw)))

  private def report(error: SpikeError): Unit < Sync =
    Console.printLineErr(s"kyo-spike: ${error.message}").andThen {
      // Unsafe: the exit code is the CLI's contract with its shell, and KyoApp exposes `exit` only behind AllowUnsafe.
      Sync.Unsafe.defer(exit(ExitFailure))
    }
```

Notes:

- `Abort.recover[E](onFail)` handles typed failures only; a panic (a defect) stays and `KyoApp` reports it with its
  stack, which is what a defect deserves.
- `args: Chunk[String]` is available inside `run`. It is read when the block runs, not at object construction.
- `exit` is `protected def exit(code: Int)(using AllowUnsafe)` on `KyoApp`; `Sync.Unsafe.defer` supplies the
  `AllowUnsafe` and keeps the call inside the effect. Mark every unsafe site with a `// Unsafe:` comment (Kyo's own
  rule).
- `Duration.show` renders `1.seconds` and `300.millis`. Format durations ourselves in user-facing text.

## 6. Periodic work: heartbeat and 200 ms jog renewal [V]

`Clock.repeatAtInterval(period)(task)` and `Clock.repeatWithDelay(delay)(task)` start an **unscoped** fiber and
return it at once. Nothing stops it unless we do, so tie it to a scope with its interrupt as the release
(`Ticker.scala`):

```scala
/** Starts `tick` every `period` on a background fiber. Closing the enclosing scope interrupts the fiber and waits
  * until it has stopped, so no tick runs after the scope ends.
  */
def renewEvery(period: Duration)(tick: => Unit < Sync): Unit < (Sync & Scope) =
  Scope.acquireRelease(Clock.repeatAtInterval(period)(tick))(_.interruptAwait).unit

def countTicks(period: Duration, window: Duration): Int < Async =
  AtomicInt.init(0).map { ticks =>
    Scope.run(renewEvery(period)(ticks.incrementAndGet.unit).andThen(Async.sleep(window))).andThen(ticks.get)
  }
```

Facts behind this, from source [S]:

- The first run happens immediately (`Schedule.delay(Zero).andThen(Schedule.fixed(interval))`), then one run per
  interval. Runs never overlap.
- The task may be `Async & Abort[E]`; a typed failure ends the loop and the fiber's result carries it.
- Use `interruptAwait`, not `interrupt`, as the release: `interrupt` only requests the stop, so a tick could still
  land after the scope closed. The "stops ticking once its scope closes" test pins this.

Shape for the CLI (recommendation, built from the verified pieces, not run against a camera):

- one heartbeat fiber for the whole connected session: `renewEvery(heartbeatPeriod)(postHeartbeat)` inside the
  session's `Scope`;
- jog: keep the desired motion in an `AtomicRef[Maybe[Jog]]` (or a `SignalRef` the UI also renders) and run one
  renewal fiber at 200 ms that sends the current jog when `Present`. A key press sets it, a release or a timeout
  clears it and sends a stop. One long-lived fiber avoids start/stop churn per key event and leaves nothing behind
  on exit because the session scope interrupts it.
- each request inside a tick gets its own deadline (`Async.timeoutWithError`), so a hung request cannot stall the
  cadence beyond one period.

## 7. Cancellation, interruption and timeouts

- `Async.timeout(d)(v)` adds `Abort[Timeout]`. `Async.timeoutWithError(d, Result.Failure(myError))(v)` fails with
  our own type instead [V]. On expiry the body's fiber is interrupted with that error; the interrupt is requested,
  not awaited, so the body's own releases may still be running when the caller sees the failure [S]. An infinite
  duration disables the timeout [S].
- Interruption arrives as a panic `Result.Panic(Interrupted(...))`, not as a typed failure [R]. Do not try to recover
  it as a domain error.
- Every registered release (`Scope.acquireRelease`, `Scope.ensure`, `Sync.ensure`) runs exactly once on success,
  failure or interrupt; releases run in reverse registration order; a failing release is logged and the rest still
  run [R].
- `Async.uninterruptible(v)` lets work finish after the caller is interrupted (useful for "send stop before exit");
  the caller stops waiting at once, so the work must clean up after itself [R].
- `Scope.run` nested inside another is its child and closes first [R].

Typed deadline, verified (`Reply.scala`):

```scala
def await[A](deadline: Duration)(reply: => A < Async): A < (Async & Abort[SpikeError]) =
  Async.timeoutWithError(deadline, Result.Failure(SpikeError.DeadlineExceeded(deadline)))(reply)
```

## 8. Data types (kyo-data) [R], [V] where marked

- `Maybe[A]`: `Present(a)` / `Absent`, unboxed. `Maybe(x)` maps `null` to `Absent` (the only sane use of `null`, at
  a Java boundary). `map`, `flatMap`, `fold`, `getOrElse`, `toResult`. `Chunk.headMaybe` [V].
- `Result[E, A]`: `Success(a)`, `Failure(e)`, `Panic(throwable)`; `Error[E]` is the parent of the two errors.
  `Result.succeed`, `Result.fail`, `Result.catching[Ex](expr)`, `Result.collect`. Pattern match is exhaustive over the
  three cases [V].
- `Chunk[A]`: Kyo's immutable sequence, preferred over `List`.
- `Duration`: opaque `Long` of nanoseconds. `200.millis`, `5.seconds`, `1.second` (singular only on literal `1`).
  Arithmetic saturates; `minus` returns `Maybe`; `Duration.parse("30s")` returns `Result` [R]. `Period * 5` [V].
- `Instant` (wrapper over `java.time.Instant`), `Schedule` (`fixed`, `exponentialBackoff`, `take`, `jitter`).

## 9. Direct syntax (`kyo-direct`): do not use under our flags [V]

`direct { val x = eff.now; ... }` is a macro over the same `map` chain. Under `-Wunused:all -Werror` **every**
`direct` block fails to compile, even the smallest:

```
[warn] app/src/main/scala/com/worxbend/camx/spike/Session.scala:10:5   unused explicit parameter
[warn] kyo-direct/shared/src/main/scala/kyo/Direct.scala                 unused import
[error] No warnings can be incurred under -Werror
```

The import warning can be filtered by source (`-Wconf:src=kyo-direct/.*:s`), but the parameter warning is reported
at our call site, so the only way through is `-Wconf:msg=unused explicit parameter:s`, which turns that check off
for the whole project. Both filters together compile; I removed the probe afterwards.

Recommendation: write monadic style (for-comprehensions and `map`), which is also Kyo's documented default. This
conflicts with the worxbend rule "write direct style" (written with Ox in mind); the choice is the orchestrator's.
Also note what `direct` rejects by design: `var`, `lazy val`, `try`/`catch`, `throw`, nested classes, and a `def`
containing `.now` [R].

## 10. Testing with kyo-test [V]

```scala
import kyo.*
import kyo.test.*

class TickerTest extends Test[Any]:

  private val Period: Duration = 200.millis

  /** Advances virtual time one period at a time, fencing on the re-armed sleeper so each step runs exactly one tick. */
  private def stepPeriods(control: Clock.TimeControl, periods: Int): Unit < Async =
    Kyo.foreachDiscard(1 to periods)(_ => control.advance(Period).andThen(control.awaitPendingSleepers(1)))

  "renewEvery" - {
    "ticks once per period while its scope is open" in {
      Clock.withTimeControl { control =>
        AtomicInt.init(0).map { ticks =>
          Scope
            .run {
              Ticker
                .renewEvery(Period)(ticks.incrementAndGet.unit)
                .andThen(control.awaitPendingSleepers(1))
                .andThen(stepPeriods(control, 4))
            }
            .andThen(ticks.get)
            .map(count => assert(count == 5))
        }
      }
    }
  }
```

And a timeout under virtual time (`ReplyTest.scala`):

```scala
"fails with DeadlineExceeded when no reply arrives" in {
  Clock.withTimeControl { control =>
    Fiber.init(Abort.run(Reply.await(Deadline)(Async.never[String]))).map { pending =>
      control
        .awaitPendingSleepers(1)
        .andThen(control.advance(Deadline))
        .andThen(pending.get)
        .map(outcome => assert(outcome == Result.fail(SpikeError.DeadlineExceeded(Deadline))))
    }
  }
}
```

Rules learned:

- `"name" - { ... }` is a group and runs at registration; `"name" in { ... }` is a leaf (the test). Assertions only
  compile inside `in` [R].
- A leaf body is `Unit < (S & Async & Abort[Any] & Scope)`: sync and async tests share the shape [R][V].
- `Test[Any]` is the baseline; extra effects go in `S` and are discharged with `.handle[...]` or `aroundLeaf` [R].
- Never assert on the real clock: use `Clock.withTimeControl`, then `advance(d)` plus `awaitPendingSleepers(n)` as
  the fence. Without the fence the tick count depends on fiber interleaving [S][V].
- Work the clock from a separate fiber when the code under test itself sleeps (`Fiber.init(...)` then advance) [V].
- Mill wiring: `testFramework = "kyo.test.runner.SbtFramework"`. A wrong framework name in sbt shows "Total 0" and
  passes; under Mill the run printed per-suite reports and a broken assertion failed the run with exit 1 [V].
- Test file naming: `Foo.scala` is covered by `FooTest.scala` (Kyo convention, followed in the spike).

## 11. Native image result [V]

- `./mill app.nativeImage` with `--no-fallback`: **succeeds with no reflection, proxy, JNI or resource config
  written by us.** GraalVM's Scala feature is on automatically. Report: 6,041 reachable types; 1,652 types
  registered for reflection (by GraalVM and library metadata, not by us); image 23.7 MB, file 22 MB.
- Kyo's `KyoApp` installs SIGINT/SIGTERM handlers through `sun.misc.Signal` and `java.lang.reflect.Proxy`
  (`kyo/internal/OsSignalPlatformSpecific.scala`). In the native binary it works: SIGINT gives `exit(130)` with no
  output (checked from Python: return code 130, not -2).
- Kyo scheduler code paths that use reflection or JMX (`LoomSupport`, `TopJMX`) are off by default
  (`virtualizeWorkers = false`, `enableTopJMX = false`) [S], so they do not matter for the image.
- Timing: ~91 ms to start and exit on an argument error, against ~295 ms for `java -cp ...` on the same path.

## 12. Pitfalls

1. **JDK 25 `sun.misc.Unsafe` warnings in the binary.** `scala.runtime.LazyVals` (in scala-library 3.9.0 itself
   and in every Kyo jar) calls `sun.misc.Unsafe::objectFieldOffset`. The native binary printed four `WARNING:` lines
   on every start, which would corrupt a TUI. A runtime `-Dsun.misc.unsafe.memory.access=allow` does nothing.
   Passing `-J--sun-misc-unsafe-memory-access=allow` to `native-image` silences the binary (verified before and
   after); use `forkArgs` with the same flag for `run` and `test`. Glyphora does not do this today.
2. **Unused-`@nowarn` from Kyo inline methods** under `-Wunused:all`: one `-Wconf` line (section 2).
3. **`kyo-direct` cannot pass `-Wunused:all -Werror`** (section 9).
4. **An unhandled typed error at `KyoApp` gives a stack trace**, not a message. Recover at the edge (section 5).
5. **Periodic fibers from `Clock.repeat*` are unscoped.** Always own them with `Scope.acquireRelease(...)(_.interruptAwait)`.
6. **A real-time window counts boundary ticks either way.** 200 ms over 1 s gave 6 on the JVM and 5 native (the
   tick at exactly 1000 ms races the end of the window). Never assert exact counts over real time.
7. **A discarded `A < S` is a lost effect.** Keep `-Wvalue-discard` and `-Wnonunit-statement` as errors; inside
   `direct` the macro enforces the same.
8. **`Console.print*` never fails**; check `Console.checkErrors` if output loss matters. `Log` defaults to stdout for
   `info` and stderr for `warn`: under a TUI, route or silence it.
9. **`Fiber.interrupt` does not wait**; `interruptAwait` does.
10. **`Async.fromCompletionStage` abandons the stage on interrupt**; prefer `Async.fromCompletableFuture` for
    `java.net.http.HttpClient.sendAsync`, which cancels it.
11. **`kyo.System` shadows `java.lang.System`.**
12. **`Channel` capacity rounds up to a power of two; `Signal.streamChanges` may skip values.**

## 13. Spike files

- `cli/.spikes/kyo-core/build.mill`: the Mill module, flags and native options above.
- `cli/.spikes/kyo-core/app/src/main/scala/com/worxbend/camx/spike/`: `SpikeError.scala` (typed error enum),
  `Ticker.scala` (scoped periodic renewal), `Reply.scala` (typed deadline), `Main.scala` (`KyoApp` edge).
- `cli/.spikes/kyo-core/app/src/test/scala/com/worxbend/camx/spike/`: `TickerTest.scala`, `ReplyTest.scala`.
- `.scalafmt.conf`, `.scalafix.conf`, `mill`, `.mill-version` copied from glyphora.
