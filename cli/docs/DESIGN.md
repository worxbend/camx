# CAMX CLI design

Status: accepted design, 2026-12-07. Revised the same day. Normative for `cli/`. Design review is the ruling record, not a second contract.

`conventions.md` wins on style, types, and safety. `protocol.md` wins on wire behaviour. This file wins on the module tree and on the four open questions in `protocol.md` section 14. Do not invent a second tree.

Style for every Scala source: indentation syntax, no braces unless the syntax needs them, explicit result types on public and protected members, no `null`, no `asInstanceOf`, no `isInstanceOf`, no `var`, no `throw`, no default arguments, no `while`, no `kyo-direct`. `build.mill` keeps glyphora's brace style.

## If you are a slice agent

Read your row, then the sections it names. Edit only your allow-list. After slice 1, nobody edits `build.mill`.

| Slice | Edits | Read |
| --- | --- | --- |
| 1 | Root toolchain, frozen API, domain, protocol tests, compiling stubs | Toolchain, domain, session port, token signatures, safety |
| 2 | Session machine and session tests only | Session, behaviour map 1-18 and the session gaps |
| 3 | `cli/io` only | Transport, discovery, token |
| 4 | `cli/cmd` parser and usage text only | CLI |
| 5 | `cli/tui` only | TUI |
| 6 | `cli/app` and `cli/README.md` only | App wiring, safety |

Slices 2-6 start only after slice 1 compiles. They may run in parallel. A signature in a frozen file is a contract: implement it, do not rename it.

## Decisions

1. Five Mill modules: `core`, `io`, `cmd`, `tui`, `app`. `conventions.md` section 1 proposed `core` + `app`. That split cannot host the parallel lanes above. Rejected.
2. HTTP client is **kyo-http** 1.0.0-RC7. JDK `HttpClient` is the fallback only, and only if a later kyo-http build fails `--no-fallback` or emits a bad header. `kyo-io.md` section 2 is the config.
3. JSON is **kyo-schema-json** (`derives Schema`) on private wire types. Domain types stay separate. Bytes in the encoder tests win: if a derived codec emits a backslash, a charset, a wrong field order, or a non-integer `seq`, replace that one encoder with a hand writer in the same file. Do not add a second codec "just in case".
4. One test framework: **MUnit 1.3.6**. Session rules are pure functions of `(model, now)`, so they do not need `kyo-test`. Pilot is already proven with MUnit (`glyphora.md`). Do not add ScalaTest or `kyo-test-runner`.
5. Quit, Ctrl+C, SIGTERM, SIGHUP, and a TUI handler crash send **STOP**, then close, when this process owns an armed session or a jog is non-zero. The process waits for that one attempt. They do not disarm. A normal `arm` exit does not STOP: the watchdog warning is the contract. A hard abort cannot send STOP. Reference clients win over `tools/camx.py` (`protocol.md` section 8 and section 12).
6. No REPL, no serial port, no `--token`, no hostname connect. One-shot subcommands match `camx.py`'s verb list, not its session rules. `tui` is the interactive UI.
7. Jog renewal is scheduled from **send time**, not reply time. Mutations are never retried.

## Module graph

```
core  (domain, registry, session port, pure session machine)
  ^
  +-- io   (HTTP, UDP, token load)
  +-- cmd  (parse argv, format text, exit codes)
  +-- tui  (glyphora views)
app  depends on core, io, cmd, tui
```

`cmd` does not depend on `io` or `tui`. `tui` does not depend on `io` or `cmd`. `io` does not depend on `cmd` or `tui`. The session talks to a `Transport` port that lives in `core`. The HTTP implementation lives in `io`.

Package root: `com.worxbend.camx`.

| Module | Package | Direct libraries |
| --- | --- | --- |
| `core` | `protocol`, `discovery`, `config`, `session` | `kyo-core`, `kyo-schema-json` |
| `io` | `transport`, `discovery`, `config` | `kyo-http` |
| `cmd` | `cli` | `kyo-core` (Duration only, via the frozen ADT) |
| `tui` | `tui` | `tui-dsl`, `kyo-core` |
| `app` | `Main` in `com.worxbend.camx` | `kyo-core` |

Versions, all Scala 3.9.0: Kyo `1.0.0-RC7`, `com.worxbend::tui-dsl:0.20.0`, `com.worxbend::tui-test:0.20.0` (tests only), `org.scalameta::munit:1.3.6` (tests only). No other libraries.

## Allow-lists

Paths are under `cli/`. "Frozen" means slice 1 writes the real file and no later slice changes its signatures.

### Slice 1 creates

Root, all frozen:

- `mill` — copy of `/home/worxbend/Projects/glyphora/mill`
- `.mill-version` — `1.1.9`
- `.mill-jvm-version` — `temurin:25`
- `.gitignore` — `out/`, `.bloop/`, `.bsp/`, `.metals/`, `.idea/`, `.vscode/`, `*.iml`, `.scala-build/`
- `.scalafmt.conf` — byte copy of glyphora's (also at `cli/.spikes/glyphora/.scalafmt.conf`)
- `.scalafix.conf` — copy of `cli/.spikes/lint-config/.scalafix.conf` (the four extra bans are already verified there)
- `build.mill` — the spec below

Frozen Scala (real types, real parsers, real tests):

- `core/src/main/scala/com/worxbend/camx/protocol/` — every domain file in the domain section
- `core/src/main/scala/com/worxbend/camx/discovery/Beacon.scala`
- `core/src/main/scala/com/worxbend/camx/discovery/DeviceRegistry.scala`
- `core/src/main/scala/com/worxbend/camx/discovery/ManualAddress.scala`
- `core/src/main/scala/com/worxbend/camx/config/ConfigError.scala`
- `core/src/main/scala/com/worxbend/camx/session/Link.scala`
- `core/src/main/scala/com/worxbend/camx/session/Notice.scala`
- `core/src/main/scala/com/worxbend/camx/session/SessionState.scala`
- `core/src/main/scala/com/worxbend/camx/session/SessionTiming.scala`
- `core/src/main/scala/com/worxbend/camx/session/JogAction.scala`
- `core/src/main/scala/com/worxbend/camx/session/Transport.scala`
- `core/src/main/scala/com/worxbend/camx/session/CamxSession.scala`
- `core/src/main/scala/com/worxbend/camx/session/SessionFactory.scala`
- `core/src/test/scala/com/worxbend/camx/protocol/CommandEncodeTest.scala`
- `core/src/test/scala/com/worxbend/camx/protocol/JogShapeTest.scala`
- `core/src/test/scala/com/worxbend/camx/protocol/StateParseTest.scala`
- `core/src/test/scala/com/worxbend/camx/protocol/ReplyParseTest.scala`
- `core/src/test/scala/com/worxbend/camx/protocol/BeaconParseTest.scala`
- `core/src/test/scala/com/worxbend/camx/discovery/RegistryTest.scala`
- `cmd/src/main/scala/com/worxbend/camx/cli/Invocation.scala`
- `cmd/src/main/scala/com/worxbend/camx/cli/ExitCode.scala`
- `cmd/src/main/scala/com/worxbend/camx/cli/Format.scala`

Stubs (compile, fail closed, do not open a socket, do not touch `192.168.1.147`):

- `core/src/main/scala/com/worxbend/camx/session/LiveSession.scala` — `open` returns a session whose `send` and `stop` complete as `Reply.Failed("not implemented")` without I/O. `requestStop` and `setJog` complete locally and send nothing. Slice 2 replaces the body and keeps `open`.
- `io/src/main/scala/com/worxbend/camx/transport/KyoHttpTransport.scala`
- `io/src/main/scala/com/worxbend/camx/discovery/UdpBeaconListener.scala`
- `io/src/main/scala/com/worxbend/camx/config/TokenLoader.scala` — declares `fromSources` and `readText` with the signatures in the transport section. The stub reads no file and opens no socket. Slice 3 replaces the body and keeps both signatures.
- `cmd/src/main/scala/com/worxbend/camx/cli/CommandLine.scala` — `parse` returns a usage error until slice 4.
- `tui/src/main/scala/com/worxbend/camx/tui/CamxTui.scala` — a `TuiApp` whose `q` binding quits. No camera calls.
- `app/src/main/scala/com/worxbend/camx/Main.scala` — prints `camx: not built` to stderr and `sys.exit(2)`.

Slice 1 does not write `cli/README.md`.

### Later slices

Slice 2 may create or edit only:

- `core/src/main/scala/com/worxbend/camx/session/LiveSession.scala`
- `core/src/main/scala/com/worxbend/camx/session/SessionModel.scala`
- `core/src/main/scala/com/worxbend/camx/session/SessionStep.scala`
- `core/src/main/scala/com/worxbend/camx/session/JogPolicy.scala`
- `core/src/test/scala/com/worxbend/camx/session/FakeCamera.scala`
- `core/src/test/scala/com/worxbend/camx/session/SessionHarness.scala`
- `core/src/test/scala/com/worxbend/camx/session/SessionTest.scala`
- `core/src/test/scala/com/worxbend/camx/session/SessionGapTest.scala`

Slice 2 must not change domain types or the frozen session signatures.

Slice 3 may edit the three `io` main files above and create only:

- `io/src/test/scala/com/worxbend/camx/transport/KyoHttpTransportTest.scala`
- `io/src/test/scala/com/worxbend/camx/transport/FakeHttpCamera.scala`
- `io/src/test/scala/com/worxbend/camx/discovery/UdpBeaconListenerTest.scala`
- `io/src/test/scala/com/worxbend/camx/config/TokenLoaderTest.scala`

Slice 4 may edit only:

- `cmd/src/main/scala/com/worxbend/camx/cli/CommandLine.scala`
- `cmd/src/main/scala/com/worxbend/camx/cli/Usage.scala`
- `cmd/src/test/scala/com/worxbend/camx/cli/CommandLineTest.scala`

Slice 4 must not change `Invocation` cases or `ExitCode` numbers.

Slice 5 may edit `cli/tui/` and may create only:

- `tui/src/main/scala/com/worxbend/camx/tui/CamxTui.scala` (replace the stub)
- `tui/src/main/scala/com/worxbend/camx/tui/Keys.scala`
- `tui/src/main/scala/com/worxbend/camx/tui/Dashboard.scala`
- `tui/src/main/scala/com/worxbend/camx/tui/UiDispatch.scala`
- `tui/src/main/scala/com/worxbend/camx/tui/SessionFeed.scala`
- `tui/src/main/scala/com/worxbend/camx/tui/CommandSink.scala`
- `tui/src/test/scala/com/worxbend/camx/tui/CamxTuiTest.scala`

Slice 6 may edit only:

- `app/src/main/scala/com/worxbend/camx/Main.scala`
- `README.md`

No slice adds a module, a dependency, or a file that is not on its list.

## Toolchain

Mill's own JVM is Temurin 25 (`.mill-jvm-version`). Compile and native-image JVM is `graalvm-community:25.0.2`, on every module, because `-release:25` is valid only when scalac runs on a JVM that new.

Compiler flags on `CamxModule`:

```scala
"-deprecation", "-feature", "-unchecked",
"-Wunused:all",
"-Wconf:msg=@nowarn annotation does not suppress any warnings:s",
"-Wvalue-discard", "-Wnonunit-statement",
"-language:strictEquality",
"-Werror", "-release:25"
```

The `-Wconf` line is required. Kyo's inlined `@nowarn("msg=anonymous")` fails `-Wunused:all -Werror` with no source position (`kyo-core.md` section 2). Do not "fix" this by dropping `-Wunused:all`. A grep gate bans `@nowarn` in our sources, which is the check the silence removes.

Turn `-language:strictEquality` off only if `./mill __.compile` fails on glyphora or Kyo types that have no `CanEqual`. If that happens, delete the flag and put the compiler error on the `CamxModule` Scaladoc. Our own case classes and enums `derive CanEqual`.

JDK 25 prints four `sun.misc.Unsafe` warnings from `scala.runtime.LazyVals$`. On a TUI those lines land inside the alternate screen. Every module:

```scala
def forkArgs = super.forkArgs() ++ Seq(
  "--sun-misc-unsafe-memory-access=allow",
  "--enable-native-access=ALL-UNNAMED",
)
```

The same `forkArgs` go on the test trait. Native image options exist only on `app`:

```scala
"--no-fallback",
"--enable-native-access=ALL-UNNAMED",
"-J--sun-misc-unsafe-memory-access=allow"
```

Do not add `-march=compatibility` in this cut. The binary targets the build machine.

`build.mill` shape:

- Header: `//| mvnDeps: ["com.goyeau::mill-scalafix::0.6.2"]`
- Imports: `mill.*`, `mill.javalib.*`, `mill.scalalib.SbtModule`, `com.goyeau.mill.scalafix.ScalafixModule`
- Trait `CamxModule extends SbtModule with ScalafixModule` holds `scalaVersion`, `jvmVersion`, flags, `forkArgs`, and nested `trait CamxTests extends SbtTests with TestModule.Munit with ScalafixModule`.
- `CamxTests` adds MUnit through `extraTestDeps` plus `mvn"org.scalameta::munit:1.3.6"`. A module test object overrides `extraTestDeps` only. It does not override `mvnDeps` (Mill cannot resolve a second `super.mvnDeps` chain).
- Scaladoc on every override that is not obvious: why the flag, the hook, or the fork exists.
- Only `tui`'s test object sets `testForkGrouping = Task { discoveredTestClasses().map(Seq(_)) }`. `RenderThread` and `AnimationClock` are process-global. Core tests must not touch them.
- `app` extends `CamxModule with NativeImageModule`. `mainClass = Some("com.worxbend.camx.Main")`.
- `moduleDeps`: `io`, `cmd`, and `tui` depend on `core`. `app` depends on `core`, `io`, `cmd`, `tui`. Nothing else.

Do not run `mill` inside `cli/.spikes/kyo-core` or `cli/.spikes/glyphora`. Orphan daemons hold those `out/` directories.

## Domain

Wire types are private to the parse/encode file and `derive Schema`. Domain types do not. One public type per file. A small sealed family shares the file of its root.

`epoch` and `seq` are opaque `Long`s, never `Int`. The live camera has reported epoch `102426358`. The maximum is `4294967295`.

| Type | File | Rule |
| --- | --- | --- |
| `Epoch` | `protocol/Epoch.scala` | `1` to `4294967295`. `0` is rejected. |
| `Seq` | `protocol/Seq.scala` | `0` to `4294967295`, so a device seq of `0` fits. `next` returns `Left(SeqExhausted)` when `value + 1` would exceed the max. No wrap. |
| `Slot` | `protocol/Slot.scala` | `0` to `7`. |
| `PresetName` | `protocol/PresetName.scala` | 0 to 16 chars, each `0x20` to `0x7E`, not `"` and not `\`. Empty is valid. |
| `JogComponent` | `protocol/JogComponent.scala` | `0`, or magnitude `0.025` to `1`, finite, sign kept. |
| `JogVector` | `protocol/JogVector.scala` | `pan` and `tilt` components, exact `==`, Chebyshev `distance`, `Zero`, `shapeJog`. |
| `Scale` | `protocol/Scale.scala` | finite, `0.05` to `1` inclusive. |
| `DeviceId` | `protocol/DeviceId.scala` | `[0-9a-f]{12}`. Upper case rejected. |
| `Port` | `protocol/Port.scala` | `1` to `65535`. |
| `ApiToken` | `protocol/ApiToken.scala` | see below |
| `WhenBusy` | `protocol/WhenBusy.scala` | `Refuse`, `Retarget`. The JSON boolean appears only in the encoder. |
| `ResultCode` | `protocol/ResultCode.scala` | `Ok`, `Busy`, `NotArmed`, `NotReferenced`, `Stopped`, `Stale`, `Storage`, `TimingFault`, `Range`, `Invalid`, `Other(text)`. |
| `FaultCode` | `protocol/FaultCode.scala` | `Ok`, `Stopped`, `TimingFault`, `Other(text)`. |
| `Command` | `protocol/Command.scala` | the enum below |
| `Axis`, `Axes`, `MotionScales`, `Pose`, `Preset`, `Presets`, `DeviceState` | one file each | `Axes(pan, tilt)`, not a list. `Presets` is eight slots, not a raw list. |
| `ProtocolError` | `protocol/ProtocolError.scala` | constructor failures. Not an abort. |
| `Reply` | `protocol/Reply.scala` | `State`, `Unauthorized`, `Timeout`, `Failed` |
| `Messages` | `protocol/Messages.scala` | the strings below |
| `StateJson` | `protocol/StateJson.scala` | parse only |
| `CommandJson` | `protocol/CommandJson.scala` | encode only |

Do not import `scala.collection.immutable.Seq` in `protocol`. The opaque type is named `Seq` because that is the firmware word. Other packages write `protocol.Seq`. Collections are `Chunk`.

`ApiToken` is a `final class` with a private constructor, not an opaque type. An opaque `String` erases, and `toString` would print the secret. `toString` is `ApiToken(<redacted>)`. The only reader is `private[camx] def secret: String`, and the only caller allowed to use it is `KyoHttpTransport`. `fromUntrusted` rejects empty. There is no `unapply`.

`Command` cases: `Stop`, `Heartbeat`, `Arm`, `Disarm`, `Reference`, `Move`, `Relative`, `Center`, `PresetMove`, `Jog`, `Motion`, `Settings`, `PresetSet`, `PresetSave`, `PresetClear`. Every case except `Stop` carries `epoch` and `seq`. Motion cases that need ownership are `Jog`, `Move`, `Relative`, `Center`, `PresetMove`. `Heartbeat` is not a user command; the loop builds it. `encode` of `Stop` is `{"op":"stop"}` even when an epoch is known.

`CommandJson.encode` returns `Either[ProtocolError, String]`. It rejects a non-positive seq, a non-finite number, a bad slot, a bad name, a bad scale, and a bad jog component before any socket exists. Field order is `op`, `epoch`, `seq`, then the op fields. Omit `speed` when absent. Omit `retarget` when `Refuse`; write `true` when `Retarget`. Integers come from `Long`, never from `Double` text. The encoder must not emit `\`, `\u`, `NaN`, or `Infinity`.

Oracle bodies (`protocol.md` 4.6), asserted equal as strings:

```text
{"op":"stop"}
{"op":"arm","epoch":12346,"seq":1}
{"op":"heartbeat","epoch":7,"seq":3}
{"op":"jog","epoch":12346,"seq":4,"pan":0.5,"tilt":-1.0}
{"op":"reference","epoch":1,"seq":2,"pan":0.0,"tilt":12.5}
{"op":"center","epoch":1,"seq":2}
{"op":"motion","epoch":1,"seq":2,"speed":0.25}
{"op":"preset_move","epoch":1,"seq":2,"slot":3}
{"op":"preset_clear","epoch":1,"seq":2,"slot":7}
{"op":"preset_save","epoch":1,"seq":2,"slot":0,"name":"Desk wide"}
```

Also assert a `Relative` with speed present and absent, matching `kyo-io.md`: absent speed omits the field, present `0.5` includes `"speed":0.5`.

`StateJson.parse` ignores unknown keys, requires the fields in `protocol.md` 3.4, and applies those defaults in this one function. `axes` length other than 2 is `Left`. `{"error":...}` is `Left`. A successful parse of `docs/research/sample-state-1.2.0.json` (path from the `cli/` working directory) must keep firmware `camx-mini-1.2.0`, epoch `102426358`, seq `0`, two axes, tilt maximum `50`, and eight presets. That epoch is the proof that `Epoch` is not an `Int`.

`Reply.parse(status, body)`:

- `401`, any body: `Unauthorized`
- otherwise a parsed state whose status is `200`, `400`, or `409`: `State`
- anything else: `Failed("Unexpected reply (HTTP <status>)")` with the status interpolated, and no body text

`State.accepted` is `status == 200 && result == Ok`. Both. `storage` is not `Ok`. The state is still a `State`, so the session can adopt it.

`Messages` holds the Kotlin sentences. Use the CLI column of `protocol.md` section 11. `friendlyResult` and `msgTimeout` are verbatim. No other module invents a camera sentence.

`shapeJog` uses dead zone `0.15`, axis lock `0.4`, and steps of `1/20`, as `protocol.md` section 5. The TUI keyboard does not call it. The function exists because the behaviour tests are in scope.

Discovery types in `core`, because they are pure:

- `parseBeacon` returns `Option`. Rejection rules are `protocol.md` 10.2, including payload length, non-ASCII, `camx` not the integer `1`, and a bad id or port. Host is the datagram source. `api_minor` absent defaults to `0`.
- `DeviceRegistry` is an immutable case class. `onBeacon`, `expire`, `addManual`, and `removeManual` return a new value. Expiry is `now - lastSeen >= 5 seconds` (kept at 4999 ms, dropped at 5000 ms). Manual devices have no `lastSeen` and never expire. Order: beacon devices by name, then manual devices in insertion order. `baseUrl` omits port 80.
- `parseManualAddress` is `protocol.md` 10.3. IPv4 only. Hostnames are `None`.

## Session

The public port is frozen. Slice 2 implements it. Tests call the pure functions. They do not sleep, and they do not open a port.

```scala
trait Transport:
  def readState(): Reply < Async
  def command(body: String): Reply < Async

trait CamxSession:
  def snapshot: SessionState < Sync
  def start(): Unit < (Async & Scope)
  def close(): Unit < Sync
  def onBackground(): Unit < Async
  def setJog(vector: JogVector): Unit < Sync
  def requestStop(): Unit < Sync
  def stop(): Unit < Async
  def send(command: Command): Boolean < Async

object SessionFactory:
  def open(transport: Transport, timing: SessionTiming, now: () => Instant): CamxSession < Sync
```

`Instant` is `java.time.Instant`. `SessionTiming` uses Kyo `Duration`. There is no default argument. `SessionTiming.default` is the companion value: tick `50.millis`, poll `700.millis`, heartbeat `1.second`, jog renew `200.millis`, jog settle `120.millis`, jog settle max `400.millis`, idle poll `150.millis`, re-aim `0.5`.

`JogAction` is `Idle`, `WaitIdle`, `Send(vector)`. `Idle` is the protocol's "do nothing" branch. It is not named `None`, because that is `Option`.

`SessionState` is the published snapshot: `link`, `device`, `owned`, `jogActive`, `pendingOp`, `notice`. `Notice.id` increases on every new notice so a repeated sentence still repaints. `jogActive` is `activeJog` non-zero.

`LiveSession.open` keeps that signature. Slice 2 may add a test-only overload with an injected `sleep: Duration => Unit < Async`. Production sleep is `Async.sleep`. Core never calls `Instant.now` or `System.currentTimeMillis`. `Main` passes the clock.

### Model

`SessionModel` is immutable. One `AtomicRef[SessionModel]` is the only session cell. `snapshot` projects that cell. No second copy that can tear.

Fields: `link`, `known`, `owned`, `needsRefresh`, `lastSentSeq`, `lastReadAt`, `lastReadAttemptAt`, `lastMutationAt`, `lastJogAt`, `activeJog`, `desiredJog`, `desiredSince`, `engagedAt`, `jogBlocked`, `stopGeneration`, `pendingOp`, `notice`, `nextNoticeId`, `running`.

Absence of a time is `None`, not a sentinel. `isDue(last, gap, now)` is true when `last` is `None` or the elapsed time is `>= gap`. `now` must not go backwards. A settling window treats `None` as "not young": both `desiredSince` and `engagedAt` must be present and younger than their gaps (`protocol.md` 9.4).

### Loop

Follow `protocol.md` 7.2, 8, and 9.2-9.6 in that order. Kotlin wins over the web remote and over `camx.py` (`protocol.md` section 12). Do not reorder `decide`.

One request at a time, except STOP. Take a permit from a one-token `Channel` around every non-STOP exchange. Do not put the permit inside `Transport`: STOP has to run while another request holds it. `Channel` capacity rounds up to a power of two; still put only one token.

`requestStop()` is the synchronous half of STOP. On the caller it `updateAndGet`s `prepareStop`: generation `+ 1`, both jogs `Zero`, `jogBlocked = false`, `owned = false`, publish, and it wakes the single writer. `start()` parks that writer. It is not created per key. A wake that arrives first is kept until the writer sends it. A second `requestStop` while that attempt is open does not bump the generation again and does not start a second body. `stop()` calls `requestStop()`, then completes only when the STOP bytes are written or the attempt has failed terminally (`Timeout`, `Failed`, or `Unauthorized`). No retry. The write takes no permit, so a blocked mutation does not delay it. `stop()` does not fork a write that its caller does not join, and it does not return while that attempt is open. A later `stop()` joins the open attempt, or returns with no body once the attempt has finished. The render thread never calls `stop()`.

`lastJogAt` is the `sentAt` taken **before** the jog request, not the time the reply arrives. A 150 ms round trip still renews inside the 500 ms firmware lease. A timed-out mutation sets `needsRefresh`, drops the jog, notices, and does not resend. `dropJog` clears local `jogActive`. That is not proof the camera lease has ended. Do not treat `jogActive == false` after a timed-out zero as confirmation.

`onBackground` joins a STOP attempt that is already open, even though `prepareStop` has cleared ownership and both jogs. Otherwise, if `owned && known.armed`, or either jog is non-zero, it calls `stop()`. Then it calls `close()`. Idle, and no open attempt, sends nothing. `close()` sends nothing. It runs only after that attempt has finished, and it must not cancel the write. Scope release runs `onBackground` to the end. `Async.uninterruptible` does not keep its caller waiting (`kyo-core.md` section 7), so `Main` also joins the same attempt. If the session fiber fails while `owned` or either jog is non-zero, the session calls `stop()` once. A second failure does not send another body.

`send(Stop)` and `send(Heartbeat)` are defects (panic), not typed errors. Callers use `stop()` and the loop. A command that needs ownership is refused locally when not owned: jog goes silent to zero; anything else notices `MSG_NOT_OWNED` and sends nothing.

After `Unauthorized`, the loop sends nothing. The 401 call is the last transport call.

Do not predict an epoch. Adopt it from every state reply, including a refused one, when the generation matches.

### Harness

`SessionHarness` applies `SessionStep` and `FakeCamera` on a fake clock. Latency moves `now` forward by the scripted delay before the next decide, then the harness sleeps one tick. That is the production order: wait for the reply, then sleep `tick`. No `Thread.sleep`. No real camera.

`FakeCamera` is the in-memory double from `protocol.md` 13.5. It records `"GET"` or the raw body. It does not bind a socket.

The STOP-while-in-flight test is the one concurrency test. The fake blocks the first request on a latch. The test calls `stop()`, then releases the latch. Assert exactly one stop body went out without waiting for the first reply. The late reply is the separate generation assertion on that latch, including when the caller is scope release rather than `stop()` itself.

## Transport, discovery, token

`KyoHttpTransport.open(baseUrl, token): Transport < (Async & Scope)` is the signature slice 3 keeps. Config, from `kyo-io.md` section 2, installed with the value form of `HttpClient.withConfig` so a caller cannot inherit redirects:

- `timeout` and `connectTimeout`: `2.seconds`
- `followRedirects(false)`
- `withoutAutoFilters`
- bearer filter from `token.secret` in this file only
- `failOnError = false` on the text response calls
- do not set `retrySchedule`
- `java.lang.System.setProperty("kyo.net.backend", "nio")` in `Main`, before the first Kyo net call

`Content-Type` on POST is exactly `application/json`. No charset. GET has no body. `Content-Length` on GET is absent or `0`. Slice 3's fake camera fails the test if it sees a digit in a header name, `Upgrade`, `Transfer-Encoding`, `Expect`, a charset, a body over 768 bytes, a GET `Content-Length` that is present and not `0`, or a second request that is a retry. Wrong token: `401` and `{"error":"unauthorized"}`. Every response sends `Connection: close`. Bind `127.0.0.1` and port `0` only.

Map a transport failure at the boundary: timeout becomes `Reply.Timeout`, connect and I/O failures become `Reply.Failed(reason)`. Reason is the exception class name, not the request and not the headers. Never catch `Throwable`. `401` goes through `Reply.parse`. Do not retry.

`UdpBeaconListener.listen(window): Chunk[Datagram] < Async` binds UDP `47800`. `Datagram` is `(payload, sourceHost)` and lives next to the listener. Parsing stays in `core`. A test sends a datagram to itself on `127.0.0.1`. It does not wait for `192.168.1.147`.

`TokenLoader.fromSources(env, credentialsText): Either[ConfigError, ApiToken]` is pure. `$CAMX_TOKEN` wins. Empty means absent. Otherwise the first match of `API_TOKEN\[\]\s*=\s*"([^"]*)"` in the file text. Empty capture means absent. Both absent is `TokenMissing`. `TokenLoader.readText(path: Path): Either[ConfigError, Option[String]] < Sync` is the other frozen signature. A missing file is `Right(None)`. An unreadable file is `Left(CredentialsUnreadable(path, exceptionClass))`: the exception class name, never the message and never the bytes. The two layers are absence and failure. `fromSources` does not read. Slice 1 freezes both signatures and that constructor. `TokenLoaderTest` uses a temp path. Tests use the literal `test-token`. They must not open `firmware/include/credentials.h`.

`Main` walks from the current directory to its parents, calls `readText` on `firmware/include/credentials.h`, then `fromSources`. It does not read the file itself. No token flag. No token on a command line. No token in a log, an error, a fixture, or a `toString`.

## CLI

No interactive console. `tui` replaces it. Verbs match `tools/camx.py`. `quit` is not a subcommand.

```text
camx discover [--wait SECONDS]
camx tui [--host A.B.C.D] [--port N]
camx state|config|arm|disarm|stop|center [--host A.B.C.D] [--port N]
camx ref [PAN TILT]
camx move PAN TILT [SPEED] [--retarget]
camx rel PAN TILT [--speed S] [--retarget]
camx center [--speed S] [--retarget]
camx jog PAN TILT SECONDS
camx save N
camx go N [--speed S] [--retarget]
camx set KEY=VALUE ...
camx motion KEY=VALUE ...
camx help
```

`--port` defaults to `80`. `--wait` defaults to `3` seconds and applies when a host is not given. `--host` is an IPv4 address (`parseManualAddress`). A hostname exits `5`. There is no `--serial` and no `--token`. `--retarget` maps to `WhenBusy.Retarget`; omitted maps to `Refuse`. `ref` with no angles sends `0, 0`. `save` is `preset_save` with no name. `go` is `preset_move`.

`Invocation`, `ExitCode`, and `Format` are frozen in slice 1. `Format.summary` matches `camx.py`'s `summary`: result, pan, tilt, flags, optional fault. `Format.config` matches `config`. Stdout gets that text. Stderr gets errors.

Exit codes, only in `ExitCode`:

| Code | When |
| --- | --- |
| 0 | accepted, help, or a discover scan (including zero cameras) |
| 1 | device refused, friendly result printed |
| 2 | usage |
| 3 | timeout or unreachable |
| 4 | unauthorized |
| 5 | token missing, credentials unreadable, bad address, no camera when a host is required, TUI with no terminal |

Discover with an empty scan prints `no camera heard on UDP 47800 in <n> s` and exits `0`, as `camx.py` does. A missing camera when a command needs a host exits `5`.

One-shot lifecycle (`Main`, slice 6):

- `state`, `config`, `stop`, `disarm`, `ref`, `set`, `motion`, `save`: one session exchange, print, exit. No background STOP on that success path. These do not leave a jog running.
- `arm`: same, then one stderr line that an armed camera latches STOP about 5 s after this process exits, because a one-shot process does not heartbeat and does not STOP on a normal exit. Exit code still follows the reply.
- `move`, `rel`, `center`, `go`, `jog`: this process starts unowned and must not auto-arm. Do not POST. Print the CLI `MSG_NOT_OWNED` sentence to stderr and exit `1`. No body. Do not wait on `moving` or `jogActive`.
- A signal during an exchange is not a normal exit. It takes the waited STOP path when this process is owned or a jog is non-zero.
- Do not keep the process alive to heartbeat after exit. Do not disarm on the way out. Do not arm in order to make a motion verb legal.

`preset_set` and `preset_clear` stay on the domain `Command` enum so the session can send them. They are not CLI verbs in this cut. `camx.py` does not have them.

## TUI

`Main` calls `CamxTui.run()` on the main thread, after the session exists. Do not call `run()` inside a Kyo fiber, and do not wrap `run()` in `Scope.run`. One-shot commands use `KyoApp.Unsafe.runAndBlock` and do not start glyphora. Wiring is in App wiring.

No TTY: glyphora returns `RunnerError.Backend(UnsupportedTerminal)`. Print `error.message` to stderr and exit `5`. Do not hang.

The TUI holds a `class`, new per run and per test. `onStart` captures `RenderThread` and starts `SessionFeed`. It does not open the transport. `onStop` sets the shutdown flag, interrupts the feed, and tolerates a feed that never started, including after a handler crash. It does not call `onBackground`, `stop()`, or any HTTP. `view` is pure. No I/O and no blocking on the render thread.

`SessionFeed` polls `snapshot` on one Kyo fiber and posts one immutable `SessionState` through `UiDispatch`. Log `UiOverloaded`. Do not drop it. Handlers only enqueue. `CommandSink.submit` is the only render-thread door for arm, disarm, center, reference, presets, jog, and stop. `submit` does not block and does not perform HTTP. `setJog` and `requestStop` are direct `Sync` writes on that thread, so a press cannot be applied after its release and a full command queue cannot drop them. The session cell keeps the latest jog vector. A transition to `Zero` is a real write. The other commands go to one channel, drained in offer order by the session loop between requests. Do not use `Fiber.Unsafe.init` per key. A failed offer is a visible notice that the command was not sent, not a success. For stop, the door is `requestStop`, not a channel offer. The render thread never calls `stop()`. The session's joined `stop()` sends the one body and does not wait behind that channel.

No file imports both `kyo.*` and `io.worxbend.tui.dsl.*`.

Keys (`RunnerConfig.Default.withKeyEventTypes`, jog surface focused, because a release never reaches `bindings`):

| Key | Action |
| --- | --- |
| Left, Right, Up, Down | Hold to jog. Left `-0.5` pan, Right `+0.5` pan, Up `+0.5` tilt, Down `-0.5` tilt. Opposites cancel. Release recomputes the sum. None held sends `setJog(Zero)`. |
| Space, Esc | `requestStop()` on this thread. The session writer sends the one STOP body. |
| `q` | `quit()`. `onStop` does not send. After `run()` returns, scope release runs `onBackground`. |
| `a`, `d` | `arm`, `disarm` |
| `c` | `center`, no speed, `Refuse` |
| `r` | `reference` at the displayed pan and tilt degrees |
| `0` to `7` | `preset_move` that slot |
| `s` then `0` to `7` | `preset_save` that slot, no name |
| `?` | help overlay |

Deadman, on a tick, if no release event arrives: `setJog(Zero)` when `now - lastPress` exceeds `600.millis` before the first repeat, and `150.millis` after repeats have begun. Deadman does not call `stop()` or `requestStop()`. A release is an extra path to `setJog(Zero)`, not the only one. Show the words `auto-stop after release` when the terminal is not sending releases. Ctrl+C stays the framework quit. Do not bind it again.

Layout: `scaffold` with a top bar (name and host), a status bar from the bindings, axes as gauges plus degrees, and a state panel. Every mode (armed, stopped, offline, fault) is a colour **and** a word. Notices use `Notice.id`. No settings editor and no mouse pad in this cut.

`CamxTuiTest` uses `Pilot` and `HeadlessBackend`. Inject a fake session. Assert rendered text and keys, not node internals. One JVM per suite is already set in `build.mill`. Cover: press then release ends at zero even when the command channel is full; opposite arrows cancel; a release is not applied before its press; no key-up by `600.millis` calls `setJog(Zero)` and does not call `stop()` or `requestStop()`; Esc calls `requestStop` and does not wait on HTTP; `q` quits with no HTTP on the render thread and `onStop` does not call `onBackground`; a refused arm's friendly sentence is on screen. No real camera.

## App wiring

`Main` is the only `sys.exit`. Recover the typed error before the edge so a `KyoApp` failure does not print a stack for `TokenMissing` or `Unauthorized`. A panic may print a stack. That is a defect.

One-shot order: set `kyo.net.backend`, parse argv, load the token, resolve the host, then `KyoApp.Unsafe.runAndBlock` on one scope. The scope acquires the transport, then opens and starts the session, then runs the command. Help never opens a socket. `run()` is not called. Acquire the client before the session so release is LIFO: `onBackground`, then the client closes.

TUI order: the same startup, then one sibling fiber. That fiber's body is `Scope.run`: acquire `KyoHttpTransport`, then `SessionFactory.open` and `start`, publish the session or a typed failure, then park. It does not call `run()`. `Main` waits for the publication on the main thread. On failure it does not call `run()`, the scope closes, and `Main` exits with `ExitCode`. On success `Main` constructs `CamxTui` and calls `run()` on the main thread, outside that fiber. After `run()` returns, `Main` releases the park and joins the fiber. That join includes `onBackground`: the one STOP attempt, then `close`. `Async.uninterruptible` wraps only the POST, so a second signal does not cancel the bytes. Because that wrapper does not keep an interrupted caller, `Main` joins the same attempt with a fresh `runAndBlock` when the scope waiter was interrupted. The attempt's deadline is the 2 s client timeout. That is the bound. It is not a second body.

`Main` installs SIGINT, SIGTERM, and SIGHUP with the same `sun.misc.Signal` mechanism Kyo uses, after any Kyo install, so they replace Kyo's SIGINT and SIGTERM handlers. `KyoApp` does not install SIGHUP, and its handlers do not wait (`kyo-core.md` sections 5 and 11). Do not treat that set as covering SIGHUP. Do not add a reflect-config file. The handler requests shutdown, tells a running TUI to quit, and then takes the same waited STOP path, for one-shot and for the TUI. After the attempt, exit `130`, `143`, or `129`. Those codes are not `ExitCode` entries. A hard abort cannot send STOP. Glyphora `onStop` is not the non-TUI path.

Typed startup failures use `ExitCode`. The scope still closes.

`README.md` (slice 6) covers what the binary does, the token sources, the real-camera rule, the one-shot watchdog warning, the motion-verb refusal, and the commands `./mill __.compile`, `./mill <module>.test`, `./mill __.fix --check`, `./mill mill.scalalib.scalafmt.ScalafmtModule/checkFormatAll __.sources`, and `./mill app.nativeImage`. Do not paste a token. Do not document serial.

Native-image gate, from `cli/`, with no TTY: the binary prints help and exits `0`; `state` is not run against `192.168.1.147` by the gate. A TUI start with stdin closed prints the terminal message and exits non-zero. The spike image is not evidence for this binary (`kyo-io.md` sections 4 and 5). This gate does not grow a header probe.

## Safety

- Against `192.168.1.147`, the only allowed calls are `GET /api/state` and a UDP listen on port `47800`. No POST. No arm, disarm, stop, jog, move, reference, settings, or heartbeat. Automated tests never use that host. Mutating tests use `127.0.0.1`.
- Never retry a mutation. A timeout reads state.
- STOP on TUI quit, Ctrl+C, SIGINT, SIGTERM, SIGHUP, and a TUI handler crash or a failed session loop, when this process owns an armed session or a jog is non-zero. Wait for that one attempt, then close. A normal `arm` exit does not STOP. A hard abort cannot send STOP.
- Jog lease renewal uses `sentAt` from before the write. Local `jogActive == false` after a timed-out zero is not a stopped camera.
- The token never appears on a command line, in a log, in an error, in a fixture, or in `toString`.

## Behaviour map

Each row is one MUnit test. Names are the behaviour sentences. Kotlin names are in `protocol.md` section 13.

| # | Behaviour | Test |
| --- | --- | --- |
| 1 | reads state before the first command and sends that epoch and seq + 1 | `SessionTest` |
| 2 | adopts epoch and seq from every reply, including a rotation | `SessionTest` |
| 3 | heartbeats every second while owned and armed, and not while idle | `SessionTest` |
| 4 | never auto-arms and never heartbeats a session it did not arm | `SessionTest` |
| 5 | a foreign seq on a GET drops ownership; afterwards only GETs | `SessionTest` |
| 6 | renews an unchanged jog (at least 7 in 2 s, pan 0.5), sends no heartbeat while jogging, and on release sends zero within 60 ms with `jogActive` false | `SessionTest` |
| 7 | jog renewal gaps stay within 200 to 350 ms | `SessionTest` |
| 8 | a jog change below 0.5 does not brake | `SessionTest` |
| 9 | the first jog waits until the vector settles | `SessionTest` |
| 10 | a 150 ms link still renews from send time, gaps at most 300 ms | `SessionTest` |
| 11 | a lapsed lease resumes after the brake with no notice | `SessionTest` |
| 12 | a timed-out arm is sent once and not again for 3 s; the next call is a GET; the session is not owned | `SessionTest` |
| 13 | a timed-out jog is not resent while the input stays held (exactly one more jog than before); the next call is a GET; release clears `jogActive` and sends no further jog | `SessionTest` |
| 14 | STOP goes out while a request is in flight; the last body is `{"op":"stop"}`; the camera ends stopped and not owned | `SessionTest` |
| 15 | background while armed sends STOP as the last request, then nothing for 6 s; the camera is stopped | `SessionTest` |
| 16 | background while idle sends nothing | `SessionTest` |
| 17 | a wrong token stops the session after one call | `SessionTest` |
| 18 | a refused command shows the friendly sentence | `SessionTest` |
| 19 | encodes the oracle bodies, including STOP with no epoch | `CommandEncodeTest` |
| 20 | refuses, before send, seq 0, seq past the max, a bad name, slot 8, scale 0.01 | `CommandEncodeTest` |
| 21 | jog shaping: dead zone, clamp, snap | `JogShapeTest` |
| 22 | jog shaping locks a nearly straight drag to one axis | `JogShapeTest` |
| 23 | parses a firmware state, rejects an error object, parses the sample file | `StateParseTest` |
| 24 | parses a firmware beacon | `BeaconParseTest` |
| 25 | rejects other beacon versions | `BeaconParseTest` |
| 26 | rejects garbage and non-ASCII | `BeaconParseTest` |
| 27 | rejects a bad id or port | `BeaconParseTest` |
| 28 | rejects a payload over 256 bytes | `BeaconParseTest` |
| 29 | host comes from the datagram, port from `http` | `BeaconParseTest` |
| 30 | a beacon expires at 5 s and not at 4999 ms | `RegistryTest` |
| 31 | a new beacon refreshes host and last-seen | `RegistryTest` |
| 32 | manual devices never expire, and port 80 is omitted | `RegistryTest` |
| 33 | manual address parsing trims, defaults, and rejects | `RegistryTest` |

Gaps (`protocol.md` 13.6):

| Behaviour | Test |
| --- | --- |
| 400 with a state is a refused `State`; `bad_request` and 404 are `Failed`; 401 is `Unauthorized`; 200 with a non-ok result is not accepted | `ReplyParseTest` |
| epoch and seq `4294967295` round-trip | `StateParseTest` and `CommandEncodeTest` |
| seq exhaustion sends nothing and notices | `SessionGapTest` |
| `storage` is refused for the notice, and the state is adopted | `SessionGapTest` |
| STOP timeout notices `MSG_STOP_UNCONFIRMED` and is not retried | `SessionGapTest` |
| a jog change of 0.5 or more sends zero first, waits for rest, then the new vector | `SessionGapTest` |
| a reply from before STOP is not adopted; scope release on that same latch leaves exactly one STOP body | `SessionGapTest` (separate generation assertion from row 14; same latch) |
| the encoder emits no backslash, `NaN`, `Infinity`, or a fractional seq | `CommandEncodeTest` |

Slice 3 owns the framing checks in the transport section. Those are not in the table above because `protocol.md` 13 does not number them. `TokenLoaderTest` owns "env wins, empty means absent, file regex, unreadable file, `toString` has no secret".

## Rejected

| Alternative | Why |
| --- | --- |
| `core` + `app` only | Blocks the parallel lanes. |
| JDK `HttpClient` as the client | Default headers include `HTTP2-Settings`. The firmware returns 400. |
| Hand codec first | The derived codec already matched command bytes and ran in a `--no-fallback` image. |
| `kyo-direct` | Fails `-Wunused:all -Werror` at our call site. |
| `kyo-test` or ScalaTest | A second framework. Pure session functions plus MUnit cover both Kyo-free tests and Pilot. |
| Serial, `--token`, REPL, hostnames | Serial can reset the board. `--token` lands in shell history. The REPL is a second UI. Hostnames are rejected by the reference parser. |
| Disarm on quit | Leaves no latched STOP. The reference clients STOP. Coils stay energised until an explicit disarm. |
| Heartbeat a one-shot process after exit | The process would not be one-shot. The warning is the contract. |
| One-shot `move`, `rel`, `center`, `go`, or `jog` without this process having armed | Posts onto a session this process does not own. `protocol.md` 7.3 refuses it. |
| Fire-and-forget STOP fiber | The caller can return before the bytes exist. `close` can then cancel the write. |
| `Async.uninterruptible` as the process wait | The caller stops waiting at once (`kyo-core.md` section 7). |
| `run()` inside `Scope.run` | Pins a scheduler worker, or closes the session before the UI exists. |
| `Fiber.Unsafe.init` per key | A press can land after its release. A dropping `offer` can lose zero or STOP. |
| Deadman calls `stop()` | A missed key-up latches STOP and drops ownership. The release path is `setJog(Zero)`. |
| Mouse pad, settings screen, `preset_set` / `preset_clear` verbs | Not needed to match `camx.py` plus a jog TUI. |

## Gates

Every slice, for the modules it touched (`conventions.md` section 0):

1. `./mill __.compile`
2. `./mill <module>.test`, one module at a time
3. `./mill __.fix --check`
4. `./mill mill.scalalib.scalafmt.ScalafmtModule/checkFormatAll __.sources`
5. The grep gates in `conventions.md` section 9, plus `rg -n '@nowarn' cli/*/src` empty
6. No test contacted `192.168.1.147`

Slice 6 also builds `./mill app.nativeImage` and runs the no-TTY help gate. Do not weaken a flag to get green.

## Design review

Revision 2026-12-07. Rulings on the review notes. Not a second contract.

1. Accept. `stop()` could return before the write, and a second caller then saw a closed session and sent nothing.
2. Accept. Per-key fibers and a dropping offer can apply a press after a release or lose zero. Deadman is a jog release, not STOP.
3. Accept the no-POST refusal. A new process is not the owner, so those verbs were a move on someone else's arm. Reject the heartbeat-until-still branch: no one-shot arms and then moves, and adding one would auto-arm.
4. Accept the signal and dead-loop hooks. Reject bare `uninterruptible` as the wait: the caller stops waiting at once, so `Main` joins the attempt. A hard abort still cannot send STOP.
5. Accept. The short rows let a renew-after-release or a re-own-after-STOP pass. The Android bounds are back on rows 6, 12, 13, 14, and 15, and the generation check stays a separate assertion.
6. Accept. `run()` inside `Scope.run` either pins a worker or runs `onBackground` before the UI exists. A sibling fiber keeps `run()` on the main thread and releases LIFO.
7. Accept. `onStop` cannot POST, `KyoApp` does not install SIGHUP, and a handler that calls `send` can block the render thread for the 2 s client timeout.
8. Accept. Slices 3 and 6 cannot edit each other's files, and the read effect had no frozen signature. `readText` is now on the slice 1 stub. `fromSources` stays pure.
9. Reject. The prescription is cut off at "Add the GET Content-Length value (a". The fake camera now fails a GET `Content-Length` other than absent or `0`, which the transport section already required. The native gate stays help and no-TTY.
