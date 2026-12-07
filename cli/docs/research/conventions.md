# Conventions for `cli/` (Scala 3, Mill, Kyo, glyphora)

Status: research output, 2026-12-07. Normative for every source file under `cli/`.

Sources: glyphora `build.mill`, `CLAUDE.md`, `SCALA_CODE_STYLE.md`, `.scalafmt.conf`, `.scalafix.conf`; skills `code-perfection`, `clean-code-guard`, `code-complete`, `scala-type-system`, `scala-functional-patterns`, `mill-linting`; sibling spikes in `cli/.spikes/`.

Where a rule names a Kyo API, confirm the exact name against the Kyo research notes before use. This file fixes the *shape*, not Kyo spellings.

---

## 0. Definition of done (every change)

All green, run, not assumed:

1. `./mill __.compile` (warnings are errors)
2. `./mill <module>.test` for each module, one at a time
3. `./mill __.fix --check`
4. `./mill mill.scalalib.scalafmt.ScalafmtModule/checkFormatAll __.sources`
5. `./mill <app>.nativeImage`, then the binary runs `--help` and one non-TTY command and exits 0, with no TTY attached
6. Grep gates (section 9) return nothing
7. No test or command touched the real camera except `GET /api/state` and the UDP listen

Report a failure with its exact error text. Never weaken a flag, rule or test to go green.

---

## 1. Toolchain and build

| Item | Value | Source |
|---|---|---|
| Mill launcher | copy of `/home/worxbend/Projects/glyphora/mill` at `cli/mill` | glyphora |
| `.mill-version` | `1.1.9` | glyphora |
| `.mill-jvm-version` | `temurin:25` (Mill's own JVM) | glyphora |
| `scalaVersion` | `"3.9.0"` | glyphora `TuiModule` |
| `jvmVersion` (compile + native) | `"graalvm-community:25.0.2"`; Mill downloads it | glyphora `TuiExampleModule` |
| Native image | `NativeImageModule`, `nativeImageOptions = Seq("--no-fallback", "--enable-native-access=ALL-UNNAMED")` | glyphora |
| Scalafix plugin | `//| mvnDeps: ["com.goyeau::mill-scalafix::0.6.2"]`, `ScalafixModule` on main **and** test modules | glyphora |
| Kyo | `io.getkyo::kyo-*:1.0.0-RC7` | task |
| glyphora | `com.worxbend::tui-dsl:0.20.0` (Maven Central; `tui-test:0.20.0` for tests) | task, sibling spike |

Compiler flags. glyphora's set is the floor:

```scala
"-deprecation", "-feature", "-unchecked", "-Wunused:all", "-Werror", "-release:25"
```

Add the Kyo flags the `kyo-core` spike compiled with, because a discarded `A < S` is a silently dropped effect:

```scala
"-Wvalue-discard", "-Wnonunit-statement"
```

`-language:strictEquality` is in the `kyo-core` spike. Turn it on only if the glyphora + Kyo build compiles with it; otherwise record why it is off in a Scaladoc on the build trait.

`-release:25` and `jvmVersion` move together (glyphora `build.mill` explains: scalac accepts `-release:N` only on a JVM `>= N`).

Build file shape (glyphora conventions):

- One shared trait (`CamxModule`) holds Scala version, flags, Scalafix, and the nested test trait. Each module's body then fits on a screen.
- Each module declares exactly the `moduleDeps` it imports. No extra edges.
- Test-only deps go through a hook (`extraTestDeps`), not a second `super.mvnDeps` override in a nested test object (Mill cannot resolve that chain).
- Scaladoc on every build override that is not obvious, stating *why* (glyphora style).
- If tests touch glyphora's process-global state (`RenderThread` registry, `AnimationClock`), fork one JVM per test class (`testForkGrouping`), as glyphora does.

Proposed module split (architect decides):

| Module | Holds | Deps |
|---|---|---|
| `core` | protocol types, flat JSON encoder, state parser, beacon parser, registry, session state machine | `kyo-core` (+ JSON lib if chosen) |
| `app` | HTTP transport, UDP listener, token loading, CLI parser, TUI views, `Main`; native image | `core`, `tui-dsl`, `kyo-http`/chosen client |

Why split: the Mill edge makes "UI and transport never leak into the protocol rules" a compile error, and `core` tests run without a terminal stack.

---

## 2. Formatting

`cli/.scalafmt.conf` is a byte-for-byte copy of glyphora's:

```
version = "3.11.5"
runner.dialect = scala3
maxColumn = 120
rewrite.trailingCommas.style = multiple
rewrite.scala3.convertToNewSyntax = true
align.preset = more
align.multiline = true
```

Rules that follow:

- Scalafmt owns whitespace, alignment, trailing commas. Never hand-format against it.
- Scala 3 indentation syntax. No braces in Scala sources unless syntax needs them. (`build.mill` keeps glyphora's brace style.)
- 120 columns is a hard limit.
- Trailing commas in multi-line parameter, argument and collection lists.
- Developer command: `./mill mill.scalalib.scalafmt.ScalafmtModule/reformatAll __.sources`. CI gate: `checkFormatAll`. A rewrite is not a check.

---

## 3. Lint

`cli/.scalafix.conf`: glyphora's syntactic rules, plus the four bans glyphora leaves off only for its own render-loop and widget-constructor reasons.

| Rule | On | Diagnostic id for suppression |
|---|---|---|
| `DisableSyntax.noNulls` | yes | `DisableSyntax.null` |
| `DisableSyntax.noReturns` | yes | `DisableSyntax.return` |
| `DisableSyntax.noIsInstanceOf` | yes | `DisableSyntax.isInstanceOf` |
| `DisableSyntax.noAsInstanceOf` | yes | `DisableSyntax.asInstanceOf` |
| `DisableSyntax.noFinalize` | yes | |
| `DisableSyntax.noVars` | **yes (stricter than glyphora)** | `DisableSyntax.var` |
| `DisableSyntax.noThrows` | **yes** | `DisableSyntax.throw` |
| `DisableSyntax.noDefaultArgs` | **yes** | `DisableSyntax.defaultArgs` |
| `DisableSyntax.noWhileLoops` | **yes** | `DisableSyntax.while` |
| `NoValInForComprehension` | yes | |

Verified in `cli/.spikes/lint-config`: all four new bans fire on a dirty file; a clean file passes; the suppression form below passes; scalafmt `checkFormatAll` parses the config (v3.11.5).

Exception form (one line, diagnostic id, reason):

```scala
var count = 0 // scalafix:ok DisableSyntax.var; <why, and when to revisit>
```

An exception without a reason is a review finding. Semantic rules (`ExplicitResultTypes`, `OrganizeImports`) stay off, as in glyphora: they need SemanticDB. Explicit result types are a review rule instead (section 5).

---

## 4. Packages, files, layout

- Package root `com.worxbend.camx`. Concept packages under it (the sibling spikes already use `com.worxbend.camx.*`).
- Proposed concepts: `protocol` (wire types, encoder, parser), `session` (ownership/lease/epoch state machine), `discovery` (beacon, registry), `transport` (HTTP adapter), `config` (token, address, timing), `cli` (argument parsing, one-shot output), `tui` (glyphora views), plus `Main` at `com.worxbend.camx.Main`.
- No `utils`, `helpers`, `common`, `misc`, `Types.scala`, `Models.scala`.
- File named after its primary type. One public type per file; a small sealed family shares one file.
- Source layout `src/main/scala/com/worxbend/camx/<concept>/` (`SbtModule`, as glyphora).
- Dependency direction: `protocol` <- `session` <- (`transport`, `tui`, `cli`). `tui` and `cli` talk to the session's published snapshot and its commands, never to `transport`.
- The transport abstraction lives in `session` (the client of it), not next to the HTTP implementation (DIP).
- Narrow visibility first: `private[camx]` or `private[<concept>]` until a real outside caller exists.

---

## 5. Names and types

Names:

- Types and constants `UpperCamelCase` (constants in the owning companion: `SessionTiming.JogRenew`, not `JOG_RENEW_MS`). Methods and vals `lowerCamelCase`. Acronyms as words: `HttpTransport`, `JsonEncoder`.
- Predicates `is`/`has`/`can`. Side effects: active verb + parentheses (`sendStop()`). Pure accessors: no parentheses.
- No `get`/`set` prefixes. No type words in names (`commandList` -> `commands`).
- Use the firmware's words and only those: `epoch`, `seq`, `reference`, `arm`, `disarm`, `jog`, `lease`, `heartbeat`, `watchdog`, `preset`, `slot`, `motion scales`, `retarget`, `owned`, `stop` (latched). Do not say "home", "calibrate", "session id", "speed factor" for these.
- Units in names when a raw number remains: `timeoutMillis` only at a Java boundary; inside, use duration types.

Types (worxbend rules, `scala-type-system`):

- Every public and protected member has an explicit result type.
- Opaque types with validating constructors returning `Either[ProtocolError, A]` for every bounded wire value:
  - `Epoch` (uint32, non-zero, over `Long`), `Seq` (uint32 over `Long`; `next: Either[SeqExhausted, Seq]`)
  - `Slot` (0..7), `PresetName` (<= 16 printable ASCII, no `"` or `\`)
  - `JogComponent` (0 or 0.025..1 magnitude), `JogVector`; `Scale` (0.05..1)
  - `DeviceId` (12 lowercase hex), `Port` (1..65535), `ApiToken` (redacted)
- `epoch` and `seq` are never `Int`: they exceed `Int.MaxValue`.
- Closed sets are Scala 3 `enum`s: `Command`, `ResultCode` (with `Other(raw: String)` so unknown firmware results survive), `FaultCode`, `Link`, `Reply`, `JogAction`. Matches over them are exhaustive with no wildcard.
- No boolean parameters that select behaviour. The firmware's `retarget: Boolean` becomes an enum in the domain (`WhenBusy.Refuse | WhenBusy.Retarget`) and turns back into a boolean only in the encoder.
- Fixed-shape data gets a type, not a collection: `Axes(pan: Axis, tilt: Axis)`, not `List[Axis]` of length 2; presets indexed by `Slot`.
- Wire DTO and domain type stay apart. Parse JSON into the domain type in one place (`protocol`), validating `axes.size == 2` and the optional-field defaults of `protocol.md` 3.4.
- Case classes are data only. No `var`, no default arguments (lint enforces), constructors through companions when validation is needed.
- Durations, not bare numbers: `SessionTiming(tick = 50.millis, poll = 700.millis, ...)`. The Kotlin `...Ms: Long` fields port to duration-typed fields.
- No sentinels. Kotlin's `NEVER = Long.MIN_VALUE / 4` becomes `Option[Instant]` (or a sealed "never" case) with a named predicate `isDue(last, gap, now)`.

---

## 6. Errors

Layers, each a sealed `enum`:

| Layer | Example cases | Carried as |
|---|---|---|
| Local validation (before sending) | `SlotOutOfRange`, `InvalidPresetName`, `ScaleOutOfRange`, `JogOutOfRange`, `SeqExhausted` | `Either[ProtocolError, A]` from constructors |
| Exchange outcome | `State(status, device)`, `Unauthorized`, `Timeout`, `Failed(reason)` | the `Reply` value. Every outcome is handled by the session, so it is a value, not an abort. |
| Device refusal | `ResultCode` other than `Ok` on a state reply | inside `Reply.State`; `accepted = status == 200 && result == Ok` |
| Startup and config | `TokenMissing`, `CredentialsUnreadable`, `BadAddress`, `NoTerminal` | typed abort at `Main`, mapped to an exit code and one message |
| Defect | broken invariant | Kyo's untyped panic channel; never a typed error, never caught to continue |

Rules:

- Catch the most specific exception at the boundary and convert it at once (`HttpTimeoutException` -> `Timeout`, `ConnectException`/`IOException` -> `Failed(reason)`). Never catch `Throwable`. Never swallow. Interruption and fiber cancellation propagate.
- Never return a fake success. A transport that cannot complete returns `Timeout`/`Failed`. A command that is not implemented does not exist in the parser.
- Never `Option` for a failure. `Option` only for real absence (no known state yet). No `Either[E, Option[A]]` unless the layers mean different things.
- No `Option#get`, no `.head` on a possibly empty collection, no `throw` (lint enforces).
- Never retry a mutation automatically (protocol rule). Retry logic of any kind needs an explicit protocol citation.
- Error text never contains the token, a full request, or a header dump.
- CLI exit codes (proposal): `0` accepted, `1` device refused (result printed), `2` usage error, `3` unreachable or timeout, `4` unauthorized, `5` config error. One table in `cli`, nowhere else.

---

## 7. Effects, state, concurrency

- Pure core, effectful shell. Port `CamxSession` as a pure state machine: `jogAction`, `adopt`, `afterJog`, ownership and due-time decisions are pure functions over an immutable `SessionModel` and a `now`. The shell (Kyo fibers) does the I/O and feeds replies back. Most protocol tests then need no clock at all.
- One owner for session state: a single Kyo ref (atomic cell) or a single fiber. No shared mutable state outside it.
- One request at a time per camera (mutex/semaphore of 1). STOP alone bypasses it and bumps the STOP generation; replies from older generations are not adopted (`protocol.md` 8).
- Time is injected (Kyo `Clock` or an explicit `now` parameter). No `System.currentTimeMillis` or `Instant.now()` in `core`.
- Every fiber has an owner scope and a shutdown path. Quit, SIGINT, SIGTERM and SIGHUP run the background-STOP rule (`protocol.md` 8), then close the session. Resource release order is visible in code.
- No raw `Thread`, no ad hoc executors.
- glyphora threading (from its `CLAUDE.md`): one render thread; `Signal.set` off that thread throws while a runner is registered. Background work captures the render loop with `RenderThread.capture()` **before** going async and posts results back through it. The TUI reads the session snapshot; it never calls the transport.

---

## 8. Secrets and the real camera

- Token sources: `$CAMX_TOKEN`, else `firmware/include/credentials.h` (`API_TOKEN\[\]\s*=\s*"([^"]*)"`; empty means absent). No token flag in argv (shell history, `ps`); stdin is acceptable if an override is needed.
- `ApiToken` is an opaque type whose `toString` is `ApiToken(<redacted>)`. The `Authorization` header is built in exactly one function.
- Never print, log, echo, commit or put the token in a test fixture. Tests use a fake token against the fake camera.
- Against `192.168.1.147` only `GET /api/state` and the UDP 47800 listen are allowed. Every mutating test runs against a fake camera on `127.0.0.1` with an ephemeral port.

---

## 9. Native image and grep gates

- No runtime reflection (glyphora rule; keeps `--no-fallback` builds config-free). JSON through a hand-written flat encoder/parser or compile-time (macro/`Mirror`) codecs only.
- `java.net.http` needs no extra native config on this toolchain (glyphora examples prove it). Any other HTTP client must build with `--no-fallback`.
- One-shot CLI commands run with no TTY and exit with the right code. The TUI, started without a TTY, prints one clear message and exits non-zero; it must not hang or crash.
- Grep gates over `cli/*/src/main/scala` (must print nothing):
  - `rg -n 'java\.lang\.reflect|Class\.forName' cli/*/src/main/scala`
  - `rg -n '\bnull\b|asInstanceOf|isInstanceOf' cli/*/src/main/scala` (backs up Scalafix)
  - `rg -n 'printStackTrace|System\.exit' cli/*/src/main/scala` outside `Main`
  - `rg -n 'catch\s*(case\s*)?(_|t|e)\s*:\s*Throwable' cli/*/src`

---

## 10. Functions and control flow

From `clean-code-guard`, `code-complete`, `code-perfection`:

- One function, one job, one level of abstraction. Target <= 20 lines; never > 50.
- At most 4 parameters; past that, a parameter object.
- No flag arguments; no output parameters; command or query, not both.
- Cyclomatic complexity <= 10, nesting <= 5. Guards at the top, main path last, positive conditions.
- Boundary validation in one place (parsers and smart constructors). Inside, trust the types; no re-checks.
- For-comprehensions sequence one effect/monad type; no branching in the generator list; no `val` in them (lint).
- Collection operations over index loops; no `while` (lint).
- No speculative hooks, flags, traits with one implementation, or "someday" exports. Strip dead code before delivery.
- Comments explain why, a constraint, or a protocol citation (`// protocol.md 5: renew from send time, not reply time`). No narration, no commented-out code.
- Scaladoc on public types: contract, failure behaviour, ownership, threading.

---

## 11. Tests

- One framework for the whole build. glyphora uses ScalaTest, the glyphora spike MUnit, the Kyo spike `kyo-test`. Pick the one the Kyo research proves can run Kyo effects and glyphora `Pilot` in one suite, and record the choice in `build.mill` Scaladoc.
- One scenario per test. Test names are behaviour sentences (port the Kotlin names: "renews an unchanged jog within the lease and sends zero on release").
- Port every behaviour in `protocol.md` section 13, plus the gap tests in 13.6.
- Fakes over mocks: an in-memory `FakeCamera` transport for session rules; a fake HTTP camera on `127.0.0.1` (ephemeral port) for transport tests that also enforces the framing rules of `protocol.md` 2.2.
- No real sleeps for timing rules. Use a controllable clock or the pure state machine.
- Failure paths tested as deliberately as success paths: timeouts, 401, 400 `bad_request`, 409 refusals, lapsed lease, seq exhaustion.
- TUI: glyphora `Pilot` + `HeadlessBackend` (exact buffers). Assert on rendered text and key handling, not on node internals.
- Never touch the real camera from a test.

---

## 12. Review checklist (copy into each review)

- [ ] Gates of section 0 run and green, with output shown.
- [ ] No `var`/`null`/`throw`/`asInstanceOf`/default args, or each has a one-line reasoned suppression.
- [ ] Public members have explicit result types; visibility is the narrowest that works.
- [ ] Bounded wire values are opaque types with validating constructors; `epoch`/`seq` are `Long`-based.
- [ ] Every failure is a typed value or a reasoned panic; no catch-all; no fake success.
- [ ] Protocol rules cite `protocol.md` sections where the code is non-obvious.
- [ ] Token never reaches output, logs, errors or fixtures.
- [ ] Real camera untouched beyond `GET /api/state` and the UDP listen.
- [ ] Native image builds `--no-fallback`; binary runs without a TTY.
