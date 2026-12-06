// CAMX Mini API v1 session for the web remote. Same rules as the Android app (CamxSession.kt):
// read state first; seq strictly increasing; adopt epoch/seq from every reply; heartbeat each second
// while this page owns an armed session; renew a jog 200 ms after it was sent (the device lease is
// 500 ms); never auto-arm; never retry a command (read state instead). STOP bypasses the queue.

export const TIMING = {
  tickMs: 50,
  pollMs: 700,
  heartbeatMs: 1000,
  jogRenewMs: 200,
  jogSettleMs: 120,
  jogSettleMaxMs: 400,
  idlePollMs: 150,
  reaimThreshold: 0.5,
};

const OWNED_OPS = new Set(['jog', 'center', 'preset_move']);
const zero = { pan: 0, tilt: 0 };
const isZero = (v) => v.pan === 0 && v.tilt === 0;
const distance = (a, b) => Math.max(Math.abs(a.pan - b.pan), Math.abs(a.tilt - b.tilt));

/** Pad position (x right, y up, unit disk) to a jog vector: dead zone, axis lock, 0.05 steps. */
export function shapeJog(x, y, deadZone = 0.15, axisLock = 0.4) {
  const radius = Math.hypot(x, y);
  if (radius <= deadZone) return zero;
  const scale = (Math.min(radius, 1) - deadZone) / (1 - deadZone) / radius;
  const step = (value) => {
    const snapped = Math.round(Math.max(-1, Math.min(1, value)) * 20) / 20;
    return Math.abs(snapped) < 0.025 ? 0 : snapped;
  };
  const pan = Math.abs(x) < axisLock * Math.abs(y) ? 0 : x * scale;
  const tilt = Math.abs(y) < axisLock * Math.abs(x) ? 0 : y * scale;
  return { pan: step(pan), tilt: step(tilt) };
}

/** Friendly text for a firmware `result` value. */
export function friendly(result) {
  return {
    busy: 'Camera is busy. Wait for the motion to finish.',
    not_armed: 'Arm the motors first.',
    not_referenced: 'Set the reference first.',
    stopped: 'STOP is latched. Disarm, then set the reference again.',
    stale: 'Another controller used this camera. Arm again to move.',
    range: "That is outside the camera's limits.",
    invalid: 'The camera rejected this request.',
    storage: 'The camera could not save to its storage.',
    timing_fault: 'Motor timing fault. Disarm and set the reference again.',
  }[result] ?? `Camera answered "${result}".`;
}

/**
 * transport: { readState(): Promise<Reply>, command(body: string): Promise<Reply> }
 * Reply: { kind: 'state', status, accepted, state } | { kind: 'unauthorized' } | { kind: 'failed', message }
 */
export class Session {
  constructor(transport, onChange, now = () => performance.now(), timing = TIMING) {
    Object.assign(this, { transport, onChange, now, timing });
    this.link = 'connecting'; // connecting | online | offline | unauthorized
    this.known = null;
    this.owned = false;
    this.notice = null;
    this.inFlight = false;
    this.needsRefresh = false;
    this.lastSentSeq = null;
    this.lastReadAt = this.lastReadAttemptAt = this.lastMutationAt = this.lastJogAt = -Infinity;
    this.activeJog = this.desiredJog = zero;
    this.desiredSince = this.engagedAt = -Infinity;
    this.jogBlocked = false;
    this.stopGeneration = 0;
    this.timer = null;
  }

  start() {
    if (!this.timer) this.timer = setInterval(() => this.tick(), this.timing.tickMs);
    this.tick();
  }

  close() {
    clearInterval(this.timer);
    this.timer = null;
  }

  /** Desired jog from the pad. Zero is sent promptly; non-zero follows the lease rules. */
  setJog(vector) {
    if (vector.pan === this.desiredJog.pan && vector.tilt === this.desiredJog.tilt) return;
    if (isZero(vector)) this.jogBlocked = false;
    if (isZero(this.desiredJog) && !isZero(vector)) this.engagedAt = this.now();
    if (isZero(this.activeJog) && !isZero(vector)) this.desiredSince = this.now();
    this.desiredJog = vector;
  }

  /** A user action (arm, reference, ...). Waits for the queue; never retried. */
  async send(op, fields = {}) {
    while (this.inFlight) await new Promise((r) => setTimeout(r, 10));
    this.inFlight = true;
    try {
      return await this.mutate(op, fields);
    } finally {
      this.inFlight = false;
    }
  }

  /** Latched STOP, sent at once even while another request is in flight. */
  async stop() {
    this.stopGeneration++;
    this.desiredJog = this.activeJog = zero;
    this.jogBlocked = false;
    this.owned = false;
    this.publish();
    const reply = await this.transport.command(JSON.stringify({ op: 'stop' }));
    if (reply.kind !== 'state') this.say('STOP was not confirmed. Press STOP again or cut power.');
    this.needsRefresh = true;
    this.publish();
  }

  /** Leaving the page: STOP if this page could be moving the head. */
  onHidden() {
    if (this.owned && this.known?.armed) this.stop();
  }

  async tick() {
    if (this.inFlight || this.link === 'unauthorized') return;
    this.inFlight = true;
    try {
      await this.step(this.now());
    } finally {
      this.inFlight = false;
    }
  }

  async step(t) {
    const device = this.known;
    if (!device || this.needsRefresh) {
      const gap = this.link === 'offline' ? this.timing.pollMs : 0;
      if (t - this.lastReadAttemptAt >= gap) await this.refresh();
      return;
    }
    const action = this.jogAction(t, device);
    if (action === 'wait') {
      if (t - this.lastReadAt >= this.timing.idlePollMs) await this.refresh();
      return;
    }
    if (action) return void (await this.mutate('jog', action));
    if (!isZero(this.activeJog) && t - this.lastJogAt >= this.timing.jogRenewMs) {
      await this.mutate('jog', this.activeJog);
    } else if (this.owned && device.armed && !device.stopped && t - this.lastMutationAt >= this.timing.heartbeatMs) {
      await this.mutate('heartbeat');
    } else if (t - this.lastReadAt >= this.timing.pollMs) {
      await this.refresh();
    }
  }

  /** Returns a vector to send, 'wait' (for rest before a new jog), or null. */
  jogAction(t, device) {
    const desired = this.desiredJog;
    if (isZero(desired)) return isZero(this.activeJog) ? null : zero;
    if (this.jogBlocked || !this.owned) return null;
    if (!isZero(this.activeJog)) {
      // The firmware cannot change a running jog: brake first, the new vector follows at rest.
      return distance(desired, this.activeJog) < this.timing.reaimThreshold ? null : zero;
    }
    if (t - this.desiredSince < this.timing.jogSettleMs && t - this.engagedAt < this.timing.jogSettleMaxMs) return null;
    if (device.moving || device.jogging) return 'wait';
    return desired;
  }

  async refresh() {
    this.lastReadAttemptAt = this.now();
    const generation = this.stopGeneration;
    const reply = await this.transport.readState();
    if (reply.kind === 'state') this.adopt(reply.state, null, generation, true);
    else if (reply.kind === 'unauthorized') this.unauthorized();
    else {
      if (this.link !== 'offline') this.say(reply.message);
      this.link = 'offline';
      this.dropJog();
    }
    this.publish();
  }

  async mutate(op, fields = {}) {
    const base = this.known;
    if (!base) return false;
    if (OWNED_OPS.has(op) && !this.owned) {
      if (op === 'jog') this.activeJog = zero;
      else this.say('Arm the motors from this page to move.');
      return false;
    }
    const seq = base.seq + 1;
    const generation = this.stopGeneration;
    this.lastSentSeq = seq;
    const sentAt = this.now();
    const reply = await this.transport.command(JSON.stringify({ op, epoch: base.epoch, seq, ...fields }));
    let accepted = false;
    let lapsed = false;
    if (reply.kind === 'state') {
      this.lastMutationAt = this.now();
      // A renewal that arrived after the lease: the camera is braking and calls it a new jog.
      lapsed = op === 'jog' && !reply.accepted && reply.state.result === 'busy' && !isZero(fields) &&
        fields.pan === this.activeJog.pan && fields.tilt === this.activeJog.tilt;
      this.adopt(reply.state, op, generation, reply.accepted);
      if (!reply.accepted && op !== 'heartbeat' && !lapsed) this.say(friendly(reply.state.result));
      accepted = reply.accepted;
    } else if (reply.kind === 'unauthorized') {
      this.unauthorized();
    } else {
      this.needsRefresh = true; // the action may have started: never resend it
      this.dropJog();
      this.say(`No reply. "${op}" was not retried; reading the camera state.`);
    }
    if (op === 'jog') {
      if (accepted) {
        this.activeJog = { pan: fields.pan, tilt: fields.tilt };
        this.lastJogAt = sentAt; // the device's lease runs from when it received this jog
      } else {
        this.activeJog = zero;
        if (!lapsed && !isZero(fields)) this.jogBlocked = true; // wait for the finger to lift
      }
    }
    this.publish();
    return accepted;
  }

  adopt(next, op, generation, accepted) {
    if (generation !== this.stopGeneration) {
      this.needsRefresh = true; // overtaken by a STOP
      return;
    }
    const previous = this.known;
    if (!next.armed || next.stopped) this.owned = false;
    else if (op === 'arm' && accepted) this.owned = true;
    else if (!this.owned) this.owned = false;
    else if (previous && previous.epoch !== next.epoch) this.owned = false;
    else if (next.result === 'stale') this.owned = false;
    else if (op === null && next.seq !== previous?.seq && next.seq !== this.lastSentSeq) this.owned = false; // foreign controller
    if (!this.owned) this.dropJog();
    this.known = next;
    this.needsRefresh = false;
    this.link = 'online';
    this.lastReadAt = this.now();
  }

  dropJog() {
    this.activeJog = zero;
    if (!isZero(this.desiredJog)) this.jogBlocked = true;
  }

  unauthorized() {
    this.link = 'unauthorized';
    this.owned = false;
    this.dropJog();
    this.say('Wrong API token. Enter the token for this camera.');
  }

  say(text) {
    this.notice = { id: (this.notice?.id ?? 0) + 1, text };
  }

  publish() {
    this.onChange?.(this);
  }
}

/** HTTP transport. `targetAddressSpace: 'local'` lets Chrome/Edge reach an http LAN camera from https. */
export function httpTransport(baseUrl, token, timeoutMs = 2000) {
  async function exchange(path, init) {
    const abort = new AbortController();
    const timer = setTimeout(() => abort.abort(), timeoutMs);
    try {
      const response = await fetch(baseUrl + path, {
        ...init,
        headers: { ...init.headers, Authorization: `Bearer ${token}` },
        cache: 'no-store',
        signal: abort.signal,
        targetAddressSpace: 'local',
      });
      if (response.status === 401) return { kind: 'unauthorized' };
      const state = await response.json().catch(() => null);
      if (state && [200, 400, 409].includes(response.status)) {
        return { kind: 'state', status: response.status, accepted: response.status === 200, state };
      }
      return { kind: 'failed', message: `Unexpected reply (HTTP ${response.status}).` };
    } catch (error) {
      return {
        kind: 'failed',
        message: error.name === 'AbortError'
          ? 'No reply in 2 s. Is the camera on and on this network?'
          : "Can't reach the camera. Allow local network access when the browser asks, and check the IP.",
      };
    } finally {
      clearTimeout(timer);
    }
  }
  return {
    readState: () => exchange('/api/state', { method: 'GET', headers: {} }),
    command: (body) => exchange('/api/command', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body }),
  };
}
