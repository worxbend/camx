// node --test site/remote/
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Session, shapeJog } from './session.js';

/** In-memory camera with the firmware's epoch/seq, arm and 500 ms jog-lease rules. */
class FakeCamera {
  constructor(clock) {
    Object.assign(this, { clock, epoch: 1000, seq: 0, armed: false, referenced: true, stopped: false, moving: false });
    this.jog = null; // { pan, tilt, leaseUntil }
    this.log = [];
    this.scripted = [];
  }
  get jogging() { return this.jog !== null && this.clock.t < this.jog.leaseUntil; }
  state(result = 'ok') {
    if (this.jog && !this.jogging) { this.jog = null; this.moving = true; } // lease lapsed: braking
    return { result, epoch: this.epoch, seq: this.seq, armed: this.armed, referenced: this.referenced,
      stopped: this.stopped, moving: this.moving || this.jogging, jogging: this.jogging };
  }
  reply(status, result) { return { kind: 'state', status, accepted: status === 200, state: this.state(result) }; }
  async readState() { this.log.push({ op: 'GET', t: this.clock.t }); return this.reply(200, 'ok'); }
  async command(body) {
    const c = JSON.parse(body);
    this.log.push({ ...c, t: this.clock.t });
    if (this.scripted.length) return this.scripted.shift();
    if (c.op === 'stop') { this.stopped = true; this.epoch++; this.seq = 0; return this.reply(200, 'ok'); }
    if (c.epoch !== this.epoch || c.seq <= this.seq) return this.reply(409, 'stale');
    this.seq = c.seq;
    if (c.op === 'arm') { this.armed = true; return this.reply(200, 'ok'); }
    if (c.op === 'jog') {
      if (!this.armed) return this.reply(409, 'not_armed');
      if (c.pan === 0 && c.tilt === 0) { this.jog = null; return this.reply(200, 'ok'); }
      const renewal = this.jogging && this.jog.pan === c.pan && this.jog.tilt === c.tilt;
      if (!renewal && this.state().moving) return this.reply(409, 'busy');
      this.jog = { pan: c.pan, tilt: c.tilt, leaseUntil: this.clock.t + 500 };
      return this.reply(200, 'ok');
    }
    return this.reply(200, 'ok');
  }
  ops(op) { return this.log.filter((e) => e.op === op); }
}

async function setup({ arm = true } = {}) {
  const clock = { t: 0 };
  const camera = new FakeCamera(clock);
  const session = new Session(camera, null, () => clock.t);
  const run = async (ms) => {
    for (const end = clock.t + ms; clock.t < end;) {
      await session.step(clock.t);
      clock.t += 50;
    }
  };
  await run(50);
  if (arm) {
    assert.equal(await session.send('arm'), true);
    camera.log.length = 0;
  }
  return { clock, camera, session, run };
}

test('reads state before the first command and never auto-arms', async () => {
  const { camera, session, run } = await setup({ arm: false });
  assert.equal(camera.log[0].op, 'GET');
  await run(3000);
  assert.equal(camera.ops('arm').length + camera.ops('heartbeat').length, 0);
  assert.equal(session.owned, false);
});

test('a held jog is renewed every 200-250 ms and never lapses', async () => {
  const { camera, session, run } = await setup();
  session.setJog({ pan: 0.6, tilt: 0 });
  await run(3000);
  const times = camera.ops('jog').map((e) => e.t);
  const gaps = times.slice(1).map((t, i) => t - times[i]);
  assert.ok(gaps.length > 8 && gaps.every((g) => g >= 200 && g <= 250), `gaps ${gaps}`);
  assert.ok(camera.jogging);
  session.setJog({ pan: 0, tilt: 0 });
  await run(100);
  assert.deepEqual([camera.ops('jog').at(-1).pan, camera.ops('jog').at(-1).tilt], [0, 0]);
});

test('a moderate speed change during a jog does not brake', async () => {
  const { camera, session, run } = await setup();
  session.setJog({ pan: 0.8, tilt: 0 });
  await run(500);
  session.setJog({ pan: 0.55, tilt: 0 });
  await run(1000);
  assert.ok(camera.ops('jog').every((e) => e.pan === 0.8));
});

test('a lapsed lease resumes after the brake without a notice', async () => {
  const { clock, camera, session, run } = await setup();
  session.setJog({ pan: 0.5, tilt: 0 });
  await run(300);
  clock.t += 600; // a stall: the next renewal arrives after the lease
  await run(100);
  assert.equal(session.notice, null);
  camera.moving = false; // brake finished
  await run(800);
  assert.ok(camera.jogging, 'jog resumed');
});

test('shapeJog has a dead zone and locks to an axis', () => {
  assert.deepEqual(shapeJog(0.1, 0.05), { pan: 0, tilt: 0 });
  assert.deepEqual(shapeJog(1, 0), { pan: 1, tilt: 0 });
  assert.equal(shapeJog(0.9, 0.2).tilt, 0);
  const d = shapeJog(0.6, 0.6);
  assert.ok(d.pan > 0 && d.tilt > 0);
});
