# CAMX API v1: client specification for the Scala CLI/TUI

Status: research output, 2026-12-07. Normative for `cli/`.

Sources, read in full:

- `firmware/docs/api.md` (prose contract)
- `firmware/include/camx/{protocol,controller,status,discovery,config,axis,mechanics,json,http}.hpp`, `firmware/src/main.cpp` (actual behaviour; wins over prose)
- `android/shared/src/commonMain/kotlin/dev/camx/remote/**` (reference client; the Scala port follows it)
- `android/shared/src/commonTest/kotlin/dev/camx/remote/*.kt` (behaviour the port must keep)
- `site/remote/session.js` (second client, same rules, small differences in section 12)
- `tools/camx.py` (bench console; weaker rules, not a reference)
- `docs/known-issues.md` (bench findings)

When prose and code disagree, this file follows the code and says so.

---

## 0. Next action for implementers

1. Model the types in sections 3-6 first (pure, no I/O).
2. Port the session loop in section 9 against a fake transport.
3. Port the test list in section 13 one by one.
4. Only then write the HTTP transport (section 2) and check its bytes with `cli/.spikes/protocol-headers/capture.py`.

---

## 1. Transport facts verified on the real camera

Read-only probe of `192.168.1.147` (GET `/api/state` and UDP listen only):

| Fact | Observed |
|---|---|
| Firmware | `camx-mini-1.2.0`, `api` 1, `api_minor` 1 |
| GET latency | 29-40 ms, body 1441 bytes |
| Response headers | `Content-Type: application/json`, `Content-Length`, `Connection: close`, `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`. No CORS header: CORS arrived in 1.3.0. |
| No token | `401`, body `{"error":"unauthorized"}` (not a state object) |
| Java `HttpClient` default (`HTTP_2`) headers | `Connection: Upgrade, HTTP2-Settings`, `Upgrade: h2c`, `HTTP2-Settings: ...` |
| Same GET with those h2c headers | **`400`, body `{"error":"bad_request"}`** |
| GET with `Content-Type: application/json; charset=utf-8` | **`400`, body `{"error":"bad_request"}`** |
| UDP beacons in 8 s | 0. Expected: the host `ufw` drops UDP 47800 (`docs/known-issues.md`). HTTP by IP works. |

Raw body saved byte-for-byte at `cli/docs/research/sample-state-1.2.0.json`. Use it as a parser fixture.

Consequences (hard requirements):

- **Force HTTP/1.1.** The firmware allows only letters and `-` in header names. `HTTP2-Settings` has a digit, so the whole request is refused. With `java.net.http`, set `HttpClient.Version.HTTP_1_1`. With kyo-http or any other client, prove the bytes with the capture listener before the first real request.
- **`Content-Type` must be exactly `application/json`.** No `charset` parameter. Send it on POST only.

---

## 2. HTTP contract

### 2.1 Routes

| Method, path | Auth | Success |
|---|---|---|
| `GET /api/state` | Bearer token | `200` + state object |
| `POST /api/command` | Bearer token | `200/400/409` + state object |
| `OPTIONS *` (1.3.0+) | none | `204`, CORS preflight. The CLI never needs it. |
| anything else | Bearer token | `404` `{"error":"not_found"}` |

Base URL: `http://<host>` when port is 80, else `http://<host>:<port>` (`FoundDevice.baseUrl`).

### 2.2 Request rules (firmware `http.hpp`, `json.hpp`)

Every rule below makes the firmware answer `400 {"error":"bad_request"}` (framing) or `400` + state with `result:"invalid"` (body).

Framing:

- Request line method `GET`, `POST` or `OPTIONS`; version `HTTP/1.1` or `HTTP/1.0`; path starts with `/`.
- Header block (request line + headers) at most 1536 bytes before `\r\n\r\n`. Whole request buffer 2304 bytes.
- Header names: ASCII letters and `-` only. Values: no control chars (< 32, 127). No NUL byte anywhere.
- Exactly one non-empty `Host`. At most one `Authorization`, `Content-Type`, `Content-Length`.
- `Transfer-Encoding` (any value) and `Expect` are refused. So: no chunked body, no `Expect: 100-continue`.
- POST needs `Content-Length` (1-4 digits, value 1..768) and `Content-Type: application/json` exactly.
- GET must carry no body (`Content-Length` absent or 0).
- `Authorization: Bearer <token>`: exact prefix `Bearer ` (one space), constant-time compare. No query-string token.

Timing:

- One TCP connection is serviced at a time. Others wait in the accept queue.
- The whole request must arrive within **1 s** of accept; the response must drain within **2 s**. Then the socket is closed.
- Every response has `Connection: close`. Do not rely on keep-alive.

Body dialect (flat JSON, `parsePacket`):

- One object. No nesting, arrays, `null`, escapes (`\` anywhere is refused), duplicate keys.
- At most 24 fields, body at most 768 bytes.
- Strings (keys and values) at most 32 chars (a 33rd char fails), no control chars.
- Numbers: JSON grammar (`-`, no leading zeros, optional fraction, optional exponent), at most 63 chars, finite. `NaN`/`Infinity` refused.
- `true`/`false` are booleans. A boolean in a number field, or a number in a boolean field, is `invalid`.
- Integer fields (`epoch`, `seq`, `slot`): number, `0 <= n <= 4294967295`, integral (`1.0` passes, `1.5` fails).
- Unknown fields for the op are `invalid` (`Packet::only`).

Client encoder rules that follow:

- Write the flat encoder by hand or prove a library's bytes. It must never escape `/`, `<`, `>`, `&` or emit `\u....`. Preset names never need escaping by construction (section 4.4).
- Integers from `Long`, never from `Double` text.
- Doubles: reject non-finite before encoding. `java.lang.Double.toString` output (`0.5`, `-0.0`, `1.0E-4`) is inside the grammar.
- Field order: `op`, then `epoch`, `seq`, then op fields (matches Kotlin; firmware does not care, tests read it easier).

### 2.3 Response status mapping (`main.cpp` `route()`)

| HTTP | Body | When | Client reply |
|---|---|---|---|
| 200 | state, `result:"ok"` | accepted | `State(accepted = true)` |
| 400 | state, `result` `invalid` or `range` | body or value refused | `State(accepted = false)` |
| 409 | state, any other `result` | state/session/storage conflict | `State(accepted = false)` |
| 400 | `{"error":"bad_request"}` | framing refused (2.2) | `Failed` (no state) |
| 401 | `{"error":"unauthorized"}` | token missing or wrong | `Unauthorized` |
| 404 | `{"error":"not_found"}` | unknown path | `Failed` |
| timeout | none | 2 s client deadline | `Timeout` |
| I/O error | none | refused, reset, DNS | `Failed(reason)` |

Rule copied from `CamxClient.exchange` and `Reply.State.accepted`:

- `401` maps to `Unauthorized`, whatever the body.
- Otherwise parse the body as a state. A state with exactly 2 axes **and** status in {200, 400, 409} maps to `State(status, state)`. Anything else maps to `Failed("Unexpected reply (HTTP <status>)")`.
- `accepted = (status == 200 && state.result == "ok")`. Use both conditions (the web remote uses only the status; Kotlin wins).

`409` results: `busy`, `not_armed`, `not_referenced`, `stopped`, `stale`, `storage`, `timing_fault`.

**`storage` is special.** It is returned *after* the operation succeeded, when the follow-up flash write failed (`main.cpp execute`: persist only when the result was ok, the device is dirty and released). The action happened. Do not treat it as "nothing changed". Read state.

### 2.4 Client deadlines

- `REQUEST_TIMEOUT_MS = 2000` for connect, whole request and socket idle (Kotlin `camxDefaults`). No redirects.
- One request at a time per camera, except STOP (section 8).
- Never retry a request automatically. Implementations of the transport never retry.

---

## 3. State object (`status.hpp writeStatus`)

Body of `GET /api/state` and of every `POST /api/command` reply that has a state. Formatting: doubles `%.6f`, `eta` `%.3f`. Field order is fixed but clients must not depend on it.

### 3.1 Top level

| Field | JSON type | Scala type | Meaning |
|---|---|---|---|
| `firmware` | string | `String` | e.g. `camx-mini-1.2.0` |
| `api` | int | `Int` | always 1 |
| `api_minor` | int | `Int` | 1 since fw 1.1.0. **Absent in 1.0.0: default 0.** |
| `result` | string | `ResultCode` | outcome of this request; `ok` for GET |
| `epoch` | uint32 | `Long` (opaque `Epoch`) | 1..4294967295, never 0 |
| `seq` | uint32 | `Long` (opaque `Seq`) | 0..4294967295; last accepted seq in this epoch |
| `armed` | bool | | coils energised |
| `referenced` | bool | | position estimate trusted |
| `stopped` | bool | | STOP latched |
| `moving` | bool | | any axis moving, or a queued retarget |
| `jogging` | bool | | jog lease active |
| `queued` | bool | | retarget waiting for brake (1.1.0+) |
| `fault` | string | `FaultCode` | `ok`, `stopped`, `timing_fault` |
| `commissioned` | bool | | wide limits allowed |
| `storage_ok` | bool | | last flash write succeeded |
| `settings_dirty` | bool | | presets/pose changed, flash write pending until release |
| `eta` | double s | | seconds of planned motion left, incl. queued move |
| `motion` | object | `MotionScales` | `speed`, `accel`, `jerk`, each 0.05..1 |
| `axes` | array[2] | | index 0 = pan, 1 = tilt |
| `max_tick_gap_us` | uint64 | `Long` | bench diagnostics |
| `max_tick_cost_us` | uint64 | `Long` | bench diagnostics (1.1.0+) |
| `timing_faults` | uint32 | `Long` | count |
| `last_pose` | object | `Pose` | `valid`, `pan`, `tilt` (1.1.0+) |
| `presets` | array[8] | | slots 0..7 |

`epoch` and `seq` exceed `Int.MaxValue`. **Use `Long` (or a validated opaque type over `Long`), never `Int`.** The real camera reported `epoch: 102426358`; a random boot epoch can be anywhere in uint32.

### 3.2 Axis object

| Field | Unit | Meaning |
|---|---|---|
| `degrees` | deg | open-loop estimate `steps / stepsPerDegree` |
| `target` | deg | commanded destination (queued target while queued) |
| `steps` | half-steps, int32 | emitted position |
| `velocity` | deg/s | planned velocity now |
| `accel_now` | deg/s^2 | present acceleration |
| `motor_steps` | half-steps per geared motor turn | setting, 2000..6000 |
| `reduction` | ratio | fixed: pan 4, tilt 1 |
| `minimum`, `maximum` | deg | travel limits |
| `speed` | deg/s | configured ceiling |
| `acceleration` | deg/s^2 | configured ceiling |
| `jerk` | deg/s^3 | configured ceiling |
| `inverted` | bool | direction flip |

Position fields mean something only when `referenced:true`. No slip detection.

### 3.3 Preset and pose

- Preset: `{"valid":bool,"pan":deg,"tilt":deg,"name":string}`. `name` up to 16 chars, empty when unnamed. Firmware always sends 8.
- `last_pose`: `{"valid":bool,"pan":deg,"tilt":deg}`. A hint where an armed session was last released at rest. Never restores a reference.

### 3.4 Parsing rules (port of `parseDeviceState`)

- Ignore unknown keys (forward compatibility, api.md says so).
- Required: `epoch`, `seq`, `armed`, `referenced`, `stopped`, `moving`, `axes` (and per axis `degrees`, `minimum`, `maximum`).
- Defaults when absent (Kotlin `DeviceState`): `firmware ""`, `api 1`, `api_minor 0`, `result "ok"`, `jogging false`, `queued false`, `fault "ok"`, `commissioned false`, `storage_ok true`, `settings_dirty false`, `eta 0`, `motion 1/1/1`, `last_pose invalid`, `presets []`, axis `target = degrees`, axis `speed 0`.
- `axes` must have exactly 2 entries, else it is not a state (`Failed`).
- Unknown `result`/`fault` strings must survive parsing (keep the raw text in an `Other(text)` case) so the friendly message can say `Camera answered "<text>".`
- A body that is not a state object (`{"error":...}`) is not a state.

Feature detection: `api_minor >= 1` means 1.1.0 features (`speed`, `retarget`, `motion`, named presets, `preset_save`, `last_pose`).

---

## 4. Commands

### 4.1 Dispatch order inside the firmware (`Device::execute`)

This order decides which `result` a client sees and whether a seq is consumed.

1. Body fails `parsePacket` -> `invalid`. **No seq consumed.**
2. `op` missing or not a string -> `invalid`. No seq consumed.
3. `op == "stop"` and only fields from {`op`,`epoch`,`seq`} -> latch STOP, `ok`. No session check. (Extra fields make it fall through to step 5 and fail as `invalid` after authorisation.)
4. `op == "state"` with only `op` -> `ok`, nothing changes. (Serial use; HTTP uses GET.)
5. `epoch` or `seq` missing / not an integer in range -> `invalid`. No seq consumed.
6. `authorize`: `epoch != current` or `seq == 0` or `seq <= current seq` -> `stale`. Else **seq consumed and the watchdog renewed**, even if the op is then refused.
7. Per-op field check (`only`, types) -> `invalid`. Seq already consumed.
8. Controller rules -> `ok` or a 409/400 result.

Adapter layer (`main.cpp`) before step 1: when the physical stop switch was opened, every op except `stop`, `disarm`, `state` returns `stopped`. After step 8: an `ok` op that left the device dirty and released writes flash; failure turns the result into `storage` (section 2.3).

### 4.2 Command table

`E` = needs `epoch` + `seq`. "Owned" = the Kotlin client refuses it locally unless it owns the armed session (section 7).

| op | Fields | Owned | Refusals (in check order) | Effect on success |
|---|---|---|---|---|
| `stop` | none (epoch/seq allowed, ignored) | no | none | cancel motion, `stopped=true`, `fault="stopped"`, `jogging=false`, queue cleared, `referenced=false` if it was moving, **epoch+1, seq 0**. Coils stay energised (`armed` stays true). |
| `heartbeat` | E | sent only when owned | `stale` | renews 5 s watchdog (any authorised command does) |
| `arm` | E | no | `stopped`, `busy` (already armed), `not_referenced` | `armed=true`; erases `last_pose` from flash first |
| `disarm` | E | no | none | when armed, records `last_pose` (valid only if referenced and at rest, else "no pose"); cancels motion; `armed=false`, `referenced=false`, `jogging=false`; **epoch+1, seq 0** |
| `reference` | E, `pan`, `tilt` (deg) | no | `busy` (armed), `range` (outside limits or non-finite) | `referenced=true`, `stopped=false`, `fault="ok"`; **epoch+1, seq 0** |
| `move` | E, `pan`, `tilt` (deg); opt `speed` 0.05..1, `retarget` bool | yes (port rule, see 7.3) | `stopped`, `not_armed`, `busy` (jogging), `busy` (moving and no retarget), `range` (speed), `range` (target outside limits), `invalid` (plan failed) | absolute move, synchronised arrival |
| `relative` | same as `move`, offsets | yes (port rule) | same | offsets add to the **newest target** (queued target, else last requested), not to the measured position |
| `center` | E; opt `speed`, `retarget` | yes | same as move | move to 0/0 |
| `preset_move` | E, `slot` 0..7; opt `speed`, `retarget` | yes | `invalid` (slot, empty slot), then move refusals | move to preset |
| `jog` | E, `pan`, `tilt` (normalised) | yes | `stopped`, `not_armed`, `range`, `busy`, `invalid` | section 5 |
| `motion` | E; any of `speed`, `accel`, `jerk` (0.05..1); at least one | no | `invalid` (no field, wrong type, unknown field), `range` (outside 0.05..1) | runtime scales for later moves; any time; not stored; reset to 1 at boot |
| `settings` | E; any keys of 4.3 | no | `invalid` (unknown key, wrong type), `busy` (armed), `invalid` (any value out of range) | persist; `referenced=false`; queue cleared; presets/pose outside new limits cleared; **epoch+1, seq 0** |
| `preset_set` | E, `slot`, `pan`, `tilt`; opt `name` | no | `invalid` (slot/fields), `busy` (armed), `range` (pan/tilt missing, non-number or outside limits), `invalid` (name) | store explicit pose; name absent keeps old name, `""` clears |
| `preset_save` | E, `slot`; opt `name` | no | `invalid` (slot/fields/name), `not_referenced`, `busy` (moving or jogging) | store present estimate; works armed (flash write deferred to release) |
| `preset_clear` | E, `slot` | no | `invalid` (slot/fields) | forget slot; idempotent |

Notes:

- Range errors are `400`; `invalid` is `400`; the rest are `409`.
- Note the asymmetry: an out-of-range **settings** value is `invalid`, not `range` (`configure` returns `Invalid`).
- `move`/`relative`/`center`/`preset_move` while a move runs return `busy` unless `retarget:true`. With retarget the axes brake and the newest target starts from rest. Repeating the target already being approached changes nothing. A jog cannot be retargeted over (`busy`).
- Unsupported ops with valid epoch/seq return `invalid` and consume the seq.

### 4.3 Settings keys (`Device::settings`, `validConfig`)

All optional; omitted keys keep current values; any invalid value leaves the whole config unchanged.

| Key | Type | Range |
|---|---|---|
| `pan_steps`, `tilt_steps` | number | 2000..6000 half-steps per geared motor turn |
| `pan_min`, `tilt_min` | number deg | `>= CAD min` (pan -170, tilt -30) and `<= 0` |
| `pan_max`, `tilt_max` | number deg | `<= CAD max` (pan 170, tilt 50) and `>= 0` |
| (range) | | `max - min >= 1` (range includes 0, spans at least 1 deg) |
| `pan_speed`, `tilt_speed` | number deg/s | `>= 0.1` and `speed * stepsPerDegree <= 800` half-steps/s |
| `pan_accel`, `tilt_accel` | number deg/s^2 | 0.1..20 |
| `pan_jerk`, `tilt_jerk` | number deg/s^3 | 1..500 (default 80) |
| `pan_inverted`, `tilt_inverted` | boolean | |
| `commissioned` | boolean | |

`stepsPerDegree = motor_steps * reduction / 360`. With defaults (4096 steps): pan `4096*4/360 = 45.51` -> max pan speed 17.58 deg/s; tilt `4096/360 = 11.38` -> max tilt speed 70.3 deg/s.

Uncommissioned (`commissioned:false` after the update) extra limits: pan within -20..20, tilt within -15..15, speed <= 4, accel <= 8, jerk <= 80. Setting `commissioned:true` alone does not widen travel.

Bench-verified refusals (`invalid`): `pan_speed=50`, `tilt_accel=25`, `tilt_max=60`, `pan_steps=1500`.

Client-side: validate the obvious ranges before sending for a good message, but treat the firmware as the authority (the step-rate and uncommissioned rules depend on the current config).

### 4.4 Preset names

Up to 16 chars, each in `' '..'~'` (0x20..0x7E), not `"` and not `\`. Therefore never needs escaping. Kotlin `isValidPresetName`; firmware `validPresetName`.

### 4.5 Motion scales and per-move speed

Each of `speed`, `accel`, `jerk`, and a move's `speed`, must be finite and in `[0.05, 1]` (`minScale = 0.05`). A move's `speed` multiplies the runtime speed scale for that move only.

### 4.6 Wire examples (exact Kotlin output, `CommandTest`)

```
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

STOP encodes as `{"op":"stop"}` even when an epoch/seq is known.

---

## 5. Jog

Firmware (`Controller::jog`, `tick`):

- Components `pan`, `tilt` normalised speed. Each is `0` or `0.025 <= |v| <= 1`, finite. Else `range`.
- `stopped` -> `stopped`; not armed -> `not_armed`.
- Zero vector: brake both axes, cancel queued retarget, `jogging=false`, `ok` (also when not jogging).
- Same vector while `jogging` (exact `==`): **lease renewal only**, no profile restart.
- Any other non-zero vector: if `moving || jogging` -> `busy`. So a running jog cannot change direction or speed; brake first, wait for `moving:false`, then send the new vector.
- Accepted jog sets the lease clock `jogAt = now` (receive time) and renews the watchdog.
- **Lease 500 ms:** in `tick`, when `jogging && now - jogAt >= 500 ms`, both axes brake and `jogging=false`. `moving` stays true while braking (about 0.5-0.7 s from full speed).
- Jog axes are independent (no synchronised arrival). The goal of a jogging axis is its travel limit.

**Lapsed lease.** A renewal that arrives after 500 ms finds `jogging=false, moving=true`. The firmware treats it as a new jog over a moving axis and answers `409 busy`. This is the network's fault, not the user's: no notice, wait for rest, resend (section 9.6).

Client constants (`SessionTiming`):

| Name | Value | Rule |
|---|---|---|
| `jogRenewMs` | 200 ms | renew 200 ms after the previous jog was **sent** (`sentAt` taken before the request), not answered. Keeps renewals inside the lease on a slow link. |
| `jogSettleMs` | 120 ms | a new drag must hold the same vector 120 ms before the first send |
| `jogSettleMaxMs` | 400 ms | a vector that keeps changing is sent anyway 400 ms after engagement |
| `idlePollMs` | 150 ms | while waiting for rest before a new jog, read state this often |
| `reaimThreshold` | 0.5 | Chebyshev distance `max(|dPan|, |dTilt|)`; below it keep the running vector, at or above it brake and re-aim |

Jog shaping for a touch pad (`shapeJog`, Kotlin and JS identical; useful if the TUI maps mouse drag):

```
radius = hypot(x, y); if radius <= deadZone(0.15) -> Zero
scale  = (min(radius,1) - deadZone) / (1 - deadZone) / radius
pan    = |x| < axisLock(0.4) * |y| ? 0 : x * scale
tilt   = |y| < axisLock(0.4) * |x| ? 0 : y * scale
step(v)= round(clamp(v,-1,1) * 20) / 20; |step| < 0.025 -> 0
```

Keyboard jog in the web remote: each held arrow adds 0.5 on its axis (Left -0.5 pan, Right +0.5 pan, Up +0.5 tilt, Down -0.5 tilt); release recomputes the sum; Escape is STOP. Opposite keys cancel to 0. Every result is 0 or 0.5 or 1.0 magnitude, so always valid.

---

## 6. Session ordering: epoch and seq

- Read state first. Every mutation except STOP carries the current `epoch` and `seq = known.seq + 1`.
- `seq` is uint32, maximum 4294967295, **no wrap**. If `known.seq + 1 > 4294967295`, do not send; notice `MSG_SEQ_EXHAUSTED` ("press STOP": STOP rotates the epoch).
- Adopt `epoch` and `seq` from **every** state reply (accepted or not, including `stale` replies: they carry the current values).
- Epoch rotation (`Controller::invalidate`): `epoch = epoch + 1` (0 skipped to 1), `seq = 0`. Triggered by: successful `reference`, `disarm`, successful `settings`, every `stop` (HTTP STOP, watchdog STOP, timing-fault STOP). Boot picks a random non-zero epoch. api.md says "rotate"; the code increments. **Clients must never predict it; always adopt.**
- `arm`, moves, jogs, heartbeat, presets, motion do not rotate.
- A syntactically valid, authorised request consumes its seq even when refused (4.1 step 6).
- Repeated or lower seq -> `stale`.
- Never auto-retry a mutation after a timeout. The physical action may have started. Read state instead.
- One active controller per camera. Two clients share one seq space and will make each other `stale`.

Watchdog:

- While `armed && !stopped`, `now - lastAuthorised >= 5 s` -> STOP (latched, `fault "stopped"`, epoch+1).
- Any authorised command renews it (heartbeat, jog renewal, move, ...). **GET /api/state does not.**
- Client heartbeat: every 1000 ms since the last mutation reply, only while it owns an armed, non-stopped session.

Recovering from a latched STOP: `disarm` -> physically realign -> `reference` -> `arm`. (`arm` refuses while stopped; `reference` refuses while armed; `reference` clears the latch.) After a timing fault or a STOP during motion, `referenced` is false and the estimate is untrusted: realign by hand before `reference` (`docs/known-issues.md`).

---

## 7. Ownership

### 7.1 Definition

`owned` is true only after **this client** armed the session and nobody else has touched it since. Start is always `owned = false`. **Never auto-arm**, also not on reconnect.

### 7.2 Adoption rule (`CamxSession.adopt`, evaluated in this order on every state reply)

Precondition: the reply's generation equals the current STOP generation (section 8). If not: set `needsRefresh = true`, adopt nothing, return.

```
owned =
  !next.armed || next.stopped                      -> false
  command == Arm && accepted                        -> true
  !owned                                            -> false
  previous != null && previous.epoch != next.epoch  -> false
  next.result == "stale"                            -> false
  command == null (a GET)
    && next.seq != previous.seq
    && next.seq != lastSentSeq                      -> false   // foreign controller
  else                                              -> true
if !owned: dropJog()
known = next; needsRefresh = false; link = Online; lastReadAt = now
```

`lastSentSeq` is the seq of the last mutation this client sent (set before sending).

### 7.3 Local refusal

Commands with `needsOwnership` are refused locally when not owned:

- `jog`: silently (`activeJog = Zero`, no notice).
- others: notice `MSG_NOT_OWNED`, return false, nothing sent.

Kotlin marks `jog`, `center`, `preset_move`. Kotlin has no `move`/`relative` command. **Port rule:** every op that starts motion needs ownership: `jog`, `move`, `relative`, `center`, `preset_move`. `heartbeat` is never user-sent; the loop sends it only when owned.

---

## 8. STOP

- Body exactly `{"op":"stop"}`. No epoch/seq. Works from any session, even stale ones; never refused by the firmware (except framing/auth).
- **Bypasses the request mutex**: goes out at once, even while another request is in flight. The firmware serialises connections, so it is serviced right after the in-flight one.
- **Never retried.** If the reply is not a state (timeout/failure): notice `MSG_STOP_UNCONFIRMED`. On `401`: unauthorized handling.
- Before sending (synchronously): `stopGeneration += 1`; `desiredJog = activeJog = Zero`; `jogBlocked = false`; `owned = false`; publish.
- Reply: adopt with `command = Stop` and the generation captured at send time.
- Any reply of a request that started before this STOP (older generation) is **not adopted**; it sets `needsRefresh` so the loop reads fresh state.
- STOP keeps holding torque. The coils stay energised until `disarm`. The watchdog does not run while stopped.

Background STOP (`onBackground`):

```
armedHere = owned && known?.armed == true
if armedHere || !activeJog.isZero || !desiredJog.isZero: stop()
close()   // no more requests after this
```

Idle background sends nothing. CLI mapping (proposal for the architect): run `onBackground` on TUI quit, Ctrl-C/SIGINT, SIGTERM, SIGHUP (terminal closed). `tools/camx.py` disarms on `quit` instead; the reference clients STOP. Recommendation: follow the reference clients (STOP), and offer `disarm` as an explicit user action.

---

## 9. Session loop (port of `CamxSession`)

### 9.1 State

```
link: Connecting | Online | Offline | Unauthorized
known: Option[DeviceState]; owned; needsRefresh = true; lastSentSeq: Option[Seq]
lastReadAt, lastReadAttemptAt, lastMutationAt, lastJogAt = NEVER
activeJog = desiredJog = Zero; desiredSince = engagedAt = NEVER
jogBlocked = false; stopGeneration = 0; pendingOp: Option[op]; notice: Option[Notice(id, text)]
```

`NEVER` must make every `t - NEVER >= gap` true without overflow (Kotlin uses `Long.MIN_VALUE / 4`). In Scala prefer `Option[Instant]`/a sealed "never" case over a sentinel.

Published snapshot: `SessionState(link, device, owned, jogActive = !activeJog.isZero, pendingOp, notice)`. `Notice.id` increases on every new notice so a UI can show a repeated text again.

Timing (`SessionTiming`): `tickMs 50`, `pollMs 700`, `heartbeatMs 1000`, `jogRenewMs 200`, `jogSettleMs 120`, `jogSettleMaxMs 400`, `idlePollMs 150`, `reaimThreshold 0.5`.

### 9.2 Lifecycle

- `start()`: if running, no-op. Else `owned=false`, `needsRefresh=true`, jogs zero, `link=Connecting`, publish, launch loop.
- Loop: `while active && link != Unauthorized { withMutex { step(now) }; sleep(tickMs) }`. After `Unauthorized` nothing more is sent (test: exactly 1 call).
- `close()`: cancel the loop. Sends nothing.

### 9.3 `step(t)` priority (first match wins, one request per tick at most)

1. `known == None || needsRefresh`: refresh if `t - lastReadAttemptAt >= (link == Offline ? pollMs : 0)`. Return.
2. `jogAction(t, known)`:
   - `Send(v)` -> `mutate(Jog(v))`, return.
   - `WaitIdle` -> refresh if `t - lastReadAt >= idlePollMs`, return.
   - `None` -> continue.
3. `activeJog != Zero && t - lastJogAt >= jogRenewMs` -> `mutate(Jog(activeJog))` (renewal).
4. else `owned && known.armed && !known.stopped && t - lastMutationAt >= heartbeatMs` -> `mutate(Heartbeat)`.
5. else `t - lastReadAt >= pollMs` -> refresh.

### 9.4 `jogAction(t, device)`

```
desired.isZero         -> activeJog.isZero ? None : Send(Zero)
jogBlocked || !owned   -> None
!activeJog.isZero      -> distance(desired, activeJog) < reaimThreshold ? None : Send(Zero)  // brake, re-aim at rest
t - desiredSince < jogSettleMs && t - engagedAt < jogSettleMaxMs -> None   // settling
device.moving || device.jogging -> WaitIdle
else                   -> Send(desired)
```

`setJog(v)`:

```
if v == desiredJog: return
if v.isZero: jogBlocked = false
if desiredJog.isZero && !v.isZero: engagedAt = now
if activeJog.isZero && !v.isZero: desiredSince = now
desiredJog = v
```

### 9.5 `refresh()`

```
lastReadAttemptAt = now; gen = stopGeneration
readState():
  State      -> adopt(state, command = None, gen, accepted)
  Unauthorized -> unauthorized()
  Timeout | Failed -> if link != Offline: notice(MSG_OFFLINE); link = Offline; dropJog()
publish
```

### 9.6 `mutate(command)`

```
base = known or return false
if command.needsOwnership && !owned:
  Jog -> activeJog = Zero (silent) ; else notice(MSG_NOT_OWNED)
  return false
seq = base.seq + 1; if seq > 4294967295: notice(MSG_SEQ_EXHAUSTED); return false
gen = stopGeneration; lastSentSeq = seq; sentAt = now
reply = command(encode(base.epoch, seq))
State:
  lastMutationAt = now
  lapsed = command is Jog && !accepted && result == "busy" && !v.isZero && v == activeJog
  adopt(state, command, gen, accepted)
  if !accepted && command != Heartbeat && !lapsed: notice(friendlyResult(result))
Unauthorized: unauthorized(); accepted = false
Timeout | Failed:
  needsRefresh = true; dropJog(); notice(msgTimeout(op)); accepted = false   // never resend
if Jog: afterJog(v, accepted, lapsed, sentAt)
publish; return accepted
```

`afterJog`:

```
accepted -> activeJog = v; lastJogAt = sentAt
lapsed   -> activeJog = Zero          // finger still down: jogAction waits for rest, then resends
else     -> activeJog = Zero; if !v.isZero: jogBlocked = true   // wait for release before trying again
```

`dropJog()`: `activeJog = Zero; if !desiredJog.isZero: jogBlocked = true`.

`unauthorized()`: `link = Unauthorized; owned = false; dropJog(); notice(MSG_UNAUTHORIZED)`.

### 9.7 `send(command)` (user action)

```
require(command != Stop)   // use stop()
withMutex:
  if known == None || needsRefresh: refresh()
  if still None || needsRefresh: notice(MSG_OFFLINE); publish; false
  else pendingOp = op; publish; r = mutate(command); pendingOp = None; publish; r
```

### 9.8 Concurrency model

All session state is confined to one single-threaded executor (Kotlin: Main dispatcher / test scheduler). Requests are serialised by one mutex; only STOP bypasses it. A Kyo port needs the same: one fiber owns the state (or an atomic/actor-style cell), a mutex/semaphore of 1 for requests, STOP outside it, and an injected clock so tests run on virtual time. Kotlin tests depend on virtual time (`advanceTimeBy`); the Scala tests need an equivalent controllable clock, not real sleeps.

---

## 10. Discovery

### 10.1 Beacon (`discovery.hpp`)

- UDP broadcast to `255.255.255.255:47800`, every 1000 ms, while on Wi-Fi.
- One flat JSON object, under 256 bytes, ASCII:

```json
{"camx":1,"model":"CAMX Mini","name":"camx-mini","id":"a1b2c30de5f6","fw":"camx-mini-1.3.0","api":1,"api_minor":1,"http":80}
```

- `camx` beacon format version (1). `id` Wi-Fi MAC as 12 lowercase hex. `http` API port. Device address = datagram source IP. No token in the beacon: discovery grants nothing.
- Networks with client isolation, broadcast filtering, or a host firewall drop it (this host's `ufw` does). Always offer connect-by-IP.

### 10.2 Beacon parser (port of `parseBeacon`, returns `Option`)

Reject (None) when:

- payload empty or longer than 256 bytes;
- any byte >= 0x80 (ASCII only);
- not a JSON object;
- `camx` is not the JSON integer 1 (a string `"1"` is rejected; missing is rejected);
- `id` missing, not a string, or not `[0-9a-f]{12}` (uppercase rejected);
- `http` missing, not an integer, or outside 1..65535.

Defaults: `name` -> `"CAMX"`, `model` -> `"CAMX"`, `fw` -> `""`. Host = source address. Read `name`/`model`/`fw` only when they are JSON strings.

### 10.3 Registry (port of `DeviceRegistry`)

- `BEACON_EXPIRY_MS = 5000`. A beacon device is removed when `now - lastSeen >= 5000` (4999 keeps it, 5000 drops it).
- Key = beacon `id`. A newer beacon replaces host/port/name/firmware and `lastSeen`.
- Manual devices: key `ip:<host>:<port>`, name = host, firmware `""`, `lastSeen = None`; never expire; removable.
- Published order: beacon devices sorted by name, then manual devices in insertion order.
- `baseUrl`: `http://host` when port 80, else `http://host:port`.

`parseManualAddress(input)`: trim; split on `:` (at most 2 parts); host must be IPv4 dotted quad, 4 parts, each 1-3 digits, value <= 255; optional port 1..65535, default 80. Hostnames (`camx.local`) rejected. Returns `(host, port)` or None.

---

## 11. User-visible texts

`friendlyResult(result)` (Kotlin, verbatim):

| result | text |
|---|---|
| `busy` | Camera is busy. Wait for the motion to finish. |
| `not_armed` | Arm the motors first. |
| `not_referenced` | Set the reference first. |
| `stopped` | STOP is latched. Disarm, then set the reference again. |
| `stale` | Another controller used this camera. Session refreshed; arm again to move. |
| `range` | That is outside the camera's limits. |
| `invalid` | The camera rejected this request. |
| `storage` | The camera could not save to its storage. |
| `timing_fault` | Motor timing fault. Disarm and set the reference again. |
| other | Camera answered "`<result>`". |

Fixed messages (Kotlin; adapt the device word for a terminal, keep the meaning):

| Constant | Kotlin text | CLI text (proposed) |
|---|---|---|
| `MSG_UNAUTHORIZED` | Wrong API token. Enter the token for this camera. | Wrong API token. Set CAMX_TOKEN or pass the token for this camera. |
| `MSG_OFFLINE` | Can't reach the camera. Check that the phone is on the same Wi-Fi. | Can't reach the camera. Check that this computer is on the same network. |
| `MSG_NOT_OWNED` | Arm the motors from this phone to move. | Arm the motors from this client to move. |
| `MSG_STOP_UNCONFIRMED` | STOP was not confirmed. Press STOP again or cut power. | same |
| `MSG_SEQ_EXHAUSTED` | Session counter is exhausted. Press STOP to start a new session. | same |
| `msgTimeout(op)` | No reply in 2 s. "`<op>`" was not retried; reading the camera state. | same |

Never put the token in any message, log line, exception text or `toString`. Wrap it in a type whose `toString` is redacted.

Token source order (from `camx.py` and the task rules): `$CAMX_TOKEN`, else `firmware/include/credentials.h`, line matching `API_TOKEN[] = "<token>"` (regex `API_TOKEN\[\]\s*=\s*"([^"]*)"`; empty means absent). A `--token` flag would land in shell history and `ps`: prefer env/file, or read from stdin.

---

## 12. Kotlin vs web vs Python differences (the port follows Kotlin)

| Topic | Kotlin (reference) | Web `session.js` | `camx.py` |
|---|---|---|---|
| `accepted` | `200 && result == "ok"` | `200` only | n/a |
| STOP reply | adopted with its generation | not adopted; `needsRefresh = true` | adopted as `last` |
| Timeout text | "No reply in 2 s. ..." | "No reply. ..." | raises |
| `stale` text | "... Session refreshed; arm again to move." | "... Arm again to move." | n/a |
| Background | STOP if armed-here or any jog, then close | STOP only if owned and armed; keeps polling | n/a |
| Request queue | coroutine `Mutex` | `inFlight` flag + 10 ms spin | thread lock |
| Jog renew | 200 ms from send | 200 ms from send | 250 ms sleep after reply |
| Heartbeat | owned && armed && !stopped, 1 s since last mutation | same | any armed state, even foreign: violates "never heartbeat a session you did not arm" |
| Quit | STOP (background) | STOP on hide | `disarm` |
| HTTP timeout | 2 s | 2 s | 3 s |

---

## 13. Behaviours the Scala port must keep (from `commonTest`)

Each line is one test in the Scala suite. Names in parentheses are the Kotlin test names.

### 13.1 Session (`SessionTest`, 18 tests)

1. The first command is preceded by a GET; it uses the read epoch and `seq + 1` (epoch 77, seq 9 -> arm with 77/10). (`readsStateBeforeTheFirstCommand`)
2. Seq increases and the epoch is adopted from every reply: arm 500/4, disarm 500/5 (device rotates to 501/0), reference 501/1; not owned afterwards. (`seqIncreasesAndEpochIsAdoptedFromEveryReply`)
3. While owned and armed, heartbeats go out every second: 4 or 5 in 5.1 s. (`heartbeatsEverySecondWhileOwnedAndArmed`)
4. A camera already armed by someone else: never owned, never heartbeat, only GETs for 5 s. (`neverAutoArmsOrHeartbeatsASessionItDidNotArm`)
5. A foreign seq jump seen on a GET drops ownership within 800 ms; afterwards only GETs. (`foreignSequenceDropsOwnership`)
6. An unchanged jog is renewed (>= 7 jogs in 2 s, all pan 0.5); no heartbeats while jogging; release sends a zero jog within 60 ms and `jogActive` becomes false. (`renewsAnUnchangedJogWithinTheLeaseAndSendsZeroOnRelease`)
7. Jog renewal gaps stay within 200..350 ms. (`jogRenewalGapsStayUnderTheLease`)
8. Changing the jog from 0.8 to 0.55 (distance 0.25 < 0.5) neither brakes nor restarts: every jog sent is 0.8. (`moderateSpeedChangesDuringAJogDoNotBrake`)
9. The first jog waits for the vector to settle: 0.2, 0.5 (80 ms apart), 0.9 -> the first jog sent is 0.9. (`firstJogWaitsForTheFingerToSettle`)
10. With 150 ms latency, renewal gaps stay <= 300 ms. (`aSlowLinkStillRenewsTheJogWellInsideTheLease`)
11. A lapsed lease (renewal answered `409 busy` while braking) shows no notice; once `moving` is false the same vector resumes and `jogActive` is true. (`lapsedJogLeaseResumesAfterTheBrakeWithoutANotice`)
12. A timed-out mutation (arm) is sent once, never again in 3 s; the next request is a GET; not owned. (`timedOutMutationIsNotRetriedAndStateIsReadInstead`)
13. A timed-out jog renewal is not resent; the next request is a GET; no new jog while the input is held (exactly one more jog than before); release clears `jogActive`. (`timedOutJogIsNotResent`)
14. STOP needs no session and goes out while a slow heartbeat is in flight; the last logged body is exactly `{"op":"stop"}`; afterwards `stopped` is true and not owned. (`stopNeedsNoSessionAndGoesOutWhileARequestIsInFlight`)
15. Background while armed sends STOP as the last request, then nothing in 6 s; the camera is stopped. (`backgroundWhileArmedSendsStopAndStopsHeartbeats`)
16. Background while idle sends nothing (only the initial GET). (`backgroundWhileIdleSendsNothing`)
17. A wrong token ends the session: link `Unauthorized`, exactly 1 transport call in 3 s. (`wrongTokenStopsTheSession`)
18. A refused command shows the friendly text: arm on an unreferenced camera -> "Set the reference first." (`rejectedCommandShowsAFriendlyNotice`)

### 13.2 Commands (`CommandTest`, 5 tests)

19. Exact wire bodies of section 4.6, including STOP without epoch/seq even when given. (`encodesFlatObjectsWithExactFieldNames`)
20. Refused before sending: missing epoch, seq 0, seq 4294967296, name with `"`, name with `\`, 17-char name, slot 8, motion speed 0.01. In Scala these are construction/encoding errors as values (`Either`), not exceptions. (`refusesValuesTheFirmwareWouldReject`)
21. Jog shaping: dead zone -> Zero; (1,0) -> (1,0); (3,0) clamps to (1,0); (0,-1) -> (0,-1); (0.17, 0) has tilt 0; over a 200-point spiral every component is 0 or in 0.025..1. (`jogShapingHasDeadZoneAndSnaps`)
22. Axis lock: (0.9, 0.2) has tilt 0; (-0.15, 0.8) has pan 0; (0.6, 0.6) keeps both positive. (`jogShapingLocksToAnAxisWhenTheDragIsNearlyStraight`)
23. Parses a full firmware state body (epoch 4021, seq 7, pan degrees 12.5, tilt max 50, last pose pan 1.5, preset 0 name "Desk"); `{"error":"unauthorized"}` is not a state. Add: `sample-state-1.2.0.json` parses. (`parsesTheFirmwareStateBody`)

### 13.3 Beacon (`BeaconTest`, 6 tests)

24. Parses the firmware beacon into (id, name, model, fw, host, port). (`parsesTheFirmwareBeacon`)
25. Rejects `camx` 2, `camx` "1", missing `camx`. (`rejectsOtherBeaconVersions`)
26. Rejects empty, `hello`, `[1,2,3]`, truncated object, non-ASCII bytes. (`rejectsGarbage`)
27. Rejects uppercase id, short id, port 0, port 70000. (`rejectsBadIdOrPort`)
28. Rejects a payload over 256 bytes. (`rejectsOversizePayload`)
29. Host comes from the datagram source; port from `http` (8080). (`usesTheDatagramSourceAndHttpPort`)

### 13.4 Registry (`RegistryTest`, 4 tests)

30. Expires after 5 s of silence (kept at 4999 ms, gone at 5000 ms). (`expiresAfterFiveSecondsOfSilence`)
31. A newer beacon updates host and last-seen and keeps the device alive. (`aNewBeaconRefreshesAndUpdatesTheDevice`)
32. Manual devices never expire; base URL omits port 80. (`manualDevicesNeverExpire`)
33. Manual address parsing: trims, default port 80, explicit port, rejects 3 octets, octet 256, port 0, hostnames. (`parsesManualAddresses`)

### 13.5 Fake camera the tests need (port of `FakeCamera`)

In-memory transport with: `epoch` (default 1000), `seq` (0), `armed`, `referenced` (true), `stopped`, `moving` flags; a log of `"GET"` or raw bodies; a queue of scripted replies consumed one per command; a latency. Rules: GET -> 200 ok. `stop` -> `stopped=true`, epoch+1, seq 0, 200 ok. Else epoch mismatch or `seq <= current` -> 409 stale; then `seq = s`. `arm` -> 409 `not_referenced` if unreferenced or stopped, else armed. `disarm` -> unarmed, unreferenced, epoch+1/seq 0. `heartbeat` -> ok. `jog` -> 409 `not_armed` if unarmed, else store the vector (`jogging` = vector non-zero). Others -> ok. `expireJogLease()` zeroes the vector and sets `moving=true`. Axes: pan -170..170, tilt -30..50.

The fake HTTP camera on `127.0.0.1` (for transport and end-to-end tests) must additionally reproduce section 2.2: refuse `HTTP2-Settings`/`Upgrade` headers, `Transfer-Encoding`, `Expect`, a `charset` on Content-Type, and bodies over 768 bytes, with `400 {"error":"bad_request"}`; `401 {"error":"unauthorized"}` on a wrong token; `Connection: close`.

### 13.6 Extra tests the port should add (gaps in the Kotlin suite)

- Status mapping table (2.3): 400 with state is a refused `State`; 400 `bad_request` is `Failed`; 404 is `Failed`; 401 with any body is `Unauthorized`; 200 with `result != "ok"` is not accepted.
- `epoch`/`seq` above `Int.MaxValue` round-trip (e.g. 4294967295).
- Seq exhaustion: `known.seq == 4294967295` -> nothing sent, `MSG_SEQ_EXHAUSTED`.
- `storage` result: treated as refused for the notice, and state is adopted.
- STOP timeout -> `MSG_STOP_UNCONFIRMED`, not retried.
- Re-aim: a jog change with distance >= 0.5 sends a zero jog first, waits for rest, then the new vector.
- A reply from before a STOP is not adopted (generation check).
- Encoder never emits `\`, `NaN`, `Infinity`, or a non-integer seq.

---

## 14. Open questions for the architect

1. Quit semantics: STOP (reference clients) or disarm (`camx.py`)? Section 8 recommends STOP plus an explicit disarm action. STOP leaves coils energised until a disarm.
2. The CLI exposes ops the reference clients do not (`move`, `relative`, `settings`, `preset_set`, `motion accel/jerk`, `retarget`). They follow the same session rules; motion ops need ownership (7.3).
3. One-shot CLI commands (`camx arm`, `camx move ...`) cannot heartbeat after the process exits. An armed one-shot session will hit the 5 s watchdog and latch STOP. Either keep the process alive while armed (interactive/TUI), or document that one-shot commands are for released-motor work and status reads.
4. HTTP client choice: whichever is chosen must pass the capture check in section 1.
