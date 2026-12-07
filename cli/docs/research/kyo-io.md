# Kyo I/O: client and codec (Kyo 1.0.0-RC7)

Status: research output, 2026-12-07. Decision for `cli/`.

Tags: **[V]** run in `cli/.spikes/kyo-io` this session. **[S]** read in the RC7 sources jar, not executed as a separate program. **[R]** taken from the RC7 README (`kyo-http`, `kyo-schema-json`).

The spike already contained both HTTP clients and `kyo-schema-json`. This session did not rebuild the native image: `out/spike/nativeImage.dest/native-executable` is an ELF binary and it ran. One compile fix was required before the current sources would run on the JVM (`SelfTest.scala`, unused `seq` parameters changed to `_`). That change does not alter the five POST bodies. They are still `{"op":"stop"}`.

## Decision

Use **kyo-http** for the camera client and **kyo-schema-json** for command JSON and for state and beacon decode.

Native-image success is the gate. The existing `--no-fallback` image contains both clients and the schema codec, and it ran. `Schema.derived` is a compile-time macro, so the codec also meets the "no runtime reflection in our sources" rule in `conventions.md`. A hand-written codec was not added.

`java.net.http` wrapped in Kyo is a working fallback, not the choice. It passes the same checks only when the builder forces `HTTP_1_1`. The default client emits a header name that contains a digit. The firmware rejects that.

## 1. Commands and exit codes

Working directory: `cli/.spikes/kyo-io`. Token loaded inside the program (`CAMX_TOKEN`, else `firmware/include/credentials.h`). Nothing below printed it.

| Command | Exit | Result |
| --- | --- | --- |
| `./out/spike/nativeImage.dest/native-executable selftest` | 0 | 15 checks passed. This binary was built before the sequential-POST and default-JDK header checks existed. |
| `./out/spike/nativeImage.dest/native-executable state http://192.168.1.147 kyo` | 0 | `result=ok armed=false referenced=false axes[0].degrees=0.000`. stderr empty. |
| `./out/spike/nativeImage.dest/native-executable state http://192.168.1.147 jdk` | 0 | Same summary line. |
| `./out/spike/nativeImage.dest/native-executable beacons 3` | 0 | `0 beacon(s) in 3s`. Bind succeeded. No datagram arrived, so beacon decode did not run. |
| `./mill spike.run selftest` (sources before the `_` fix) | 1 | `-Werror` on unused explicit parameter at `SelfTest.scala:77` and `:80`. |
| `./mill spike.run selftest` (after the fix) | 0 | 18 checks passed. Four `sun.misc.Unsafe` warnings on stderr, then the PASS lines. |
| `./mill spike.run state http://192.168.1.147 kyo` | 0 | Same summary as the native GET. Same four Unsafe warnings. |
| `./mill spike.run state http://192.168.1.147 jdk` | 0 | Same summary. Same four Unsafe warnings. |
| `./mill spike.nativeImage` | not run | Binary already ran. |

The live subset matches `sample-state-1.2.0.json` on `result`, `armed`, `referenced`, and `axes[0].degrees`. The spike does not decode the rest of that document. The camera was reachable. Mutating calls stayed on `127.0.0.1`.

`./mill -q` is not a Mill 1.1.9 selector (`Cannot resolve -q`). Do not record that invocation as a camera failure.

## 2. kyo-http vs JDK `HttpClient`

Both clients, configured as in the spike, did the same work against `FakeCamera` and against `GET /api/state` on `192.168.1.147`.

| Check | kyo-http | JDK wrapped in Kyo |
| --- | --- | --- |
| GET fake state, extra JSON fields ignored | [V] native and JVM | [V] native and JVM |
| Wrong bearer -> `ProbeError.Unauthorized`, no header dump | [V] native and JVM | [V] native and JVM |
| POST `relative` -> 200 `result=ok`, body verbatim, one `Content-Type: application/json` | [V] native and JVM | not this row (the JDK POST is the 409 row) |
| POST `arm` -> 409 `result=not_referenced` | not this row | [V] native and JVM |
| Five sequential POSTs while the fake sends `Connection: close` | [V] JVM only | [V] JVM only |
| Silent TCP accept, no bytes, fails as `Transport` in under 3000 ms | [V] native ~2000 ms, JVM 2008 ms. `HttpTimeoutException` | [V] native 1999 ms, JVM 2001 ms. `HttpTimeoutException`, message `request timed out` |
| GET real camera | [V] native and JVM, exit 0 | [V] native and JVM, exit 0 |
| Header names on the fake (GET) | `Host`, `Authorization`, `Content-length`. No `User-agent` | `Host`, `User-agent`, `Authorization`. No `Content-length` |
| A header name contains a digit | no, on the requests above [V] | no, when `version` is `HTTP_1_1` [V]. The **default** client does [V] JVM: `Http2-settings`, `Upgrade`, `Connection`, `Host`, `User-agent` |

The fake's `HttpServer` may rewrite header-name case. `Http2-settings` is that form of the JDK `HTTP2-Settings` header. The digit is the failure. `protocol.md` already recorded a 400 from the real camera for that header. This spike did not repeat that real-camera call.

Why kyo-http wins:

- The module is an HTTP/1.1 client [R]. It cannot emit the h2c upgrade header that fails the firmware. The JDK client can, and does, unless `HTTP_1_1` is set [V].
- Timeouts, the bearer filter, and `Abort[ProbeError]` sit in the same effect row as the rest of the CLI.
- The native image linked it with `--no-fallback` and no reflect-config written by us, and the real GET ran [V].

What the spike must keep, because the defaults are wrong for this firmware [S] (`HttpClientConfig` in the RC7 sources):

- `timeout` and `connectTimeout` both `2.seconds`. Defaults are 5 s and 30 s. The silent-server check is the evidence that the 2 s budget is the one that fires [V].
- `followRedirects(false)`. Default is true, up to 10 hops. A redirect would send the bearer to the next host.
- `withoutAutoFilters`. Default `autoFilters = true` loads ServiceLoader client filters. Not tested. Leave them off so a filter cannot add a header the firmware rejects, and so native-image does not depend on ServiceLoader discovery.
- `retrySchedule` stays unset. Default is no retries [S]. Do not add one. A retry of POST is a second command.
- `failOnError = false` on `getTextResponse` / `postTextResponse`. Otherwise 401, 400, and 409 become `HttpStatusException` and the state body is dropped [R]. The spike maps 401 to `Unauthorized` and decodes a state body for 200, 400, and 409 [V].
- `HttpClient.withConfig(config)(call)` is the value form. It replaces the ambient config. The function form stacks [S]. Use the value form so a caller cannot inherit `followRedirects = true`.
- `java.lang.System.setProperty("kyo.net.backend", "nio")` before the first Kyo net call, as `Main` does. With that set, the native kyo GET wrote nothing on stderr [V]. This session did not remove the property to reproduce the io_uring warning the source comment describes.

JDK fallback, if a later kyo-http fails `--no-fallback` or grows a bad header:

- `HttpClient.Version.HTTP_1_1`, connect timeout 2 s, never follow redirects.
- Do not call `Async.fromCompletionStage` on a failed stage. `kyo-core.md` records that `fromCompletionStage` turns failure into a panic [S]. The spike settles the `CompletableFuture` with `handle` first, then bridges a successful stage [V].
- Own the client with `Scope.acquire`. `HttpClient` is `AutoCloseable` since JDK 21.

`Content-length` on the kyo GET is a name only. The value was not recorded. The real camera still returned 200 for that request [V], so this firmware accepted it. `protocol.md` allows `Content-Length` on GET only when it is absent or 0. Confirm the value is 0 before relying on that.

## 3. kyo-schema-json vs a hand-written codec

The codec that ran is `derives Schema` plus `Json.encode` / `Json.decode`. It is compile-time. In the RC7 `kyo-schema` sources, `kyo/Schema.scala` defines [S]:

```scala
inline given derived[A]: Schema[A] = ${ internal.SchemaDerivedMacro.derivedImpl[A] }
```

No hand-written codec was compiled. Native-image success is why. The schema codec is already inside the running `--no-fallback` image, and it decoded the live state document [V]. A second codec would duplicate `@rename`, `@omit`, and `@discriminator("op")` without a failing gate to justify it.

Verified encodings, JVM and the older native image [V]:

| Value | JSON |
| --- | --- |
| `CameraCommand.Stop()` | `{"op":"stop"}` |
| `CameraCommand.Arm(12346, 1)` | `{"op":"arm","epoch":12346,"seq":1}` |
| `Relative(12346, 2, 1.0, 0.0, Absent)` | `{"op":"relative","epoch":12346,"seq":2,"pan":1.0,"tilt":0.0}` |
| `Relative(1, 3, -0.25, 2.0, Present(0.5))` | `{"op":"relative","epoch":1,"seq":3,"pan":-0.25,"tilt":2.0,"speed":0.5}` |

`Absent` speed is omitted. `Present` speed is included. Decode of the fake state ignored `epoch`, `seq`, `stopped`, `moving`, `presets`, and the extra axis fields, and kept both `degrees` values [V]. Decode of the live body produced the summary in section 1 [V]. `Json.decode` failure becomes `ProbeError.Malformed`. A panic stays a panic [V] (the match in `StatusReply`).

What a hand codec would have been: one writer per command case, and one reader for `result`, `armed`, `referenced`, and `axes[].degrees`, plus the 401 / 400 / 409 split. That is smaller on paper (the image log attributes 552.00 kB of code area to `kyo-schema`). It was not written, because the macro codec already matched those bytes and survived native image. Revisit a hand codec only if a future type fails `--no-fallback` or encodes a command the firmware rejects.

`Beacon.apiMinor` is `@rename("api_minor")` and `Maybe[Int]`. The listener bound UDP 47800 in the native image [V]. Zero datagrams arrived, same as `protocol.md` (host firewall). The optional field was not decoded from the wire.

### Snippets that ran

kyo-http config, `KyoHttpProbe.scala`. `RequestTimeout` is `2.seconds`. The value form of `withConfig` installs this object for one call [V]:

```scala
private def config(token: ApiToken): HttpClientConfig =
  HttpClientConfig()
    .timeout(RequestTimeout)
    .connectTimeout(RequestTimeout)
    .followRedirects(false)
    .withoutAutoFilters
    .filter(HttpFilter.client.bearerAuth(token.secret))
```

JDK client, `JdkHttpProbe.scala`. `RequestTimeout` is `java.time.Duration.ofSeconds(2)`, set on the client and on each request [V]:

```scala
JdkClient
  .newBuilder()
  .version(JdkClient.Version.HTTP_1_1)
  .connectTimeout(RequestTimeout)
  .followRedirects(JdkClient.Redirect.NEVER)
  .build()
```

Command and state shapes, compiled in the same run [V]. `Beacon` uses the same `derives Schema` and `Json.decode`:

```scala
@discriminator("op")
sealed trait CameraCommand derives Schema

final case class CameraState(result: String, armed: Boolean, referenced: Boolean, axes: Chunk[AxisState])
    derives Schema, CanEqual
```

## 4. Native image

Builder log `out/spike/nativeImage.log`, for the binary that ran. Not a rebuild from this session.

- GraalVM CE 25.0.2+10.1. Command shape is Mill `NativeImageModule` with `nativeImageOptions` = `--no-fallback`, `--enable-native-access=ALL-UNNAMED`, `-Dsun.misc.unsafe.memory.access=allow`.
- Finished in 37.3 s. Peak RSS 4.32 GB. File size 51,120,544 bytes (the log's 51.12 MB). `file` says ELF 64-bit LSB pie executable, dynamically linked, stripped. Not a JVM fallback script.
- Code area named in the log: `java.net.http` 1.47 MB, `kyo-net` 1.41 MB, `kyo-http` 788.67 kB, `kyo-schema` 552.00 kB, `camx.spike` 382.10 kB. Both clients are linked, so this size is the union, not the size of a kyo-only image.
- Reachable reflection reported by the builder: 3,035 types, 101 fields, 2,485 methods. This spike ships no `reflect-config.json`. Features the builder listed: `ScalaFeature` and `GsonFeature`. Gson is not a direct dependency in `resolvedMvnDeps`. `kyo-ffi` unlocked `-H:+SharedArenaSupport` via its own `native-image.properties`. The image still ran the codec and both clients.
- Native kyo GET stderr was empty. JVM runs of the same program printed four warnings from `sun.misc.Unsafe::objectFieldOffset` (`scala.runtime.LazyVals$`). This spike does not set `forkArgs`. glyphora and `kyo-core.md` pass `--sun-misc-unsafe-memory-access=allow` on the forked JVM and `-J--sun-misc-unsafe-memory-access=allow` to the builder. This image used `-D` inside `nativeImageOptions` instead, and that was enough to produce a binary that ran. The CLI build should still copy glyphora's `-J` and `forkArgs` forms so the TUI does not print those four lines.

Scalac in this spike is `-deprecation -feature -unchecked -Wunused:all -Werror -release:25` plus one `-Wconf` that silences `@nowarn annotation does not suppress any warnings` from inlined Kyo schema factories. It does **not** pass `-Wvalue-discard`, `-Wnonunit-statement`, or `-language:strictEquality`. `conventions.md` requires the first two. This session did not recompile the spike with them.

JVM classpath includes `kyo-core`, `kyo-http`, `kyo-schema-json`, `kyo-system`, and transitives `kyo-net`, `kyo-ffi`, `kyo-scheduler`, `kyo-prelude`, `kyo-data`, `kyo-kernel`, `kyo-config`, `kyo-stats-registry`, plus JMH (a Kyo transitive). No extra JSON library.

## 5. Not checked

- Native image of the sources after the sequential-POST check and the unused-parameter fix. Client sources (`KyoHttpProbe`, `JdkHttpProbe`) are older than the binary. `SelfTest` and `FakeCamera` are newer. The five-POST result is JVM-only.
- Numeric `Content-Length` on the kyo GET. Header name only.
- `autoFilters = true`, redirect following, and retries. The spike turns the first two off and leaves retries unset.
- A real datagram. Beacon JSON, including absent `api_minor`, was not decoded from the network.
- POST, arm, disarm, stop, jog, move, reference, settings, or heartbeat against `192.168.1.147`.
- `./mill __.fix` and scalafmt on the spike.
- Image size with kyo-http removed, or with `java.net.http` removed.
- Startup latency of the native binary.

## 6. Next action

1. Put the section 2 config on the CLI client (`2.seconds`, no redirects, no auto filters, bearer filter, `failOnError = false`, `kyo.net.backend=nio`).
2. Keep `derives Schema` for commands, state, and beacons. Do not add a hand codec unless native image of a new type fails.
3. Add `-Wvalue-discard` and `-Wnonunit-statement` on the CLI module, and glyphora's Unsafe `forkArgs` / `-J` flag.
4. Do not POST the real camera. New mutating tests stay on `127.0.0.1`.
