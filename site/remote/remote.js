import { Session, httpTransport, shapeJog } from './session.js';

const $ = (id) => document.getElementById(id);
const STORE = 'camx-remote';
const saved = JSON.parse(localStorage.getItem(STORE) ?? '{}');
let session = null;
let lastNotice = 0;

$('host').value = saved.host ?? '';
$('token').value = saved.token ?? '';

// Served by tools/web_remote.py on this computer: go through its same-origin proxy (no CORS needed).
const LOCAL_PROXY = ['127.0.0.1', 'localhost'].includes(location.hostname);

function baseUrl(host) {
  return LOCAL_PROXY ? `/camera/${host}` : `http://${host}`;
}

$('connect-form').addEventListener('submit', (event) => {
  event.preventDefault();
  const host = $('host').value.trim();
  const token = $('token').value.trim();
  if ($('remember').checked) localStorage.setItem(STORE, JSON.stringify({ host, token }));
  else localStorage.removeItem(STORE);
  connect(host, token);
});

function connect(host, token) {
  session?.close();
  $('connect-error').textContent = '';
  setLink(`Connecting to ${host}…`);
  session = new Session(httpTransport(baseUrl(host), token), render);
  session.host = host;
  session.start();
}

function disconnect(message = '') {
  session?.onHidden();
  session?.close();
  session = null;
  show(false);
  setLink('');
  $('connect-error').textContent = message;
}

function show(remote) {
  $('connect').hidden = remote;
  $('remote').hidden = !remote;
  $('stop').hidden = !remote;
}

function setLink(text) {
  $('link').textContent = text;
}

const fmt = (deg) => `${deg >= 0 ? '+' : '−'}${Math.abs(deg).toFixed(1)}°`;

function render(s) {
  if (s !== session) return;
  if (s.notice && s.notice.id !== lastNotice) {
    lastNotice = s.notice.id;
    toast(s.notice.text);
  }
  if (s.link === 'unauthorized') return disconnect('The camera refused this token.');
  const d = s.known;
  if (!d) {
    if (s.link === 'offline') $('connect-error').textContent = s.notice?.text ?? '';
    return;
  }
  show(true);
  setLink(`${s.host} · ${s.link === 'online' ? 'Online' : 'Offline'}`);

  const [pan, tilt] = d.axes;
  $('pan').textContent = d.referenced ? fmt(pan.degrees) : '—';
  $('tilt').textContent = d.referenced ? fmt(tilt.degrees) : '—';
  $('pan-range').textContent = `${pan.minimum}° … ${pan.maximum}°`;
  $('tilt-range').textContent = `${tilt.minimum}° … ${tilt.maximum}°`;

  const chips = [
    [d.armed ? 'Armed' : 'Released', d.armed ? 'good' : ''],
    [d.referenced ? 'Referenced' : 'No reference', d.referenced ? 'good' : 'warn'],
    [d.stopped ? 'STOP latched' : d.moving ? 'Moving' : 'At rest', d.stopped ? 'bad' : ''],
  ];
  if (d.fault && d.fault !== 'ok' && d.fault !== 'stopped') chips.push([`Fault: ${d.fault}`, 'bad']);
  if (d.armed && !s.owned) chips.push(['Armed by another controller', 'warn']);
  $('chips').replaceChildren(...chips.map(([text, tone]) => {
    const chip = document.createElement('span');
    chip.className = `chip ${tone}`;
    chip.textContent = text;
    return chip;
  }));

  const online = s.link === 'online';
  $('arm').textContent = d.armed ? 'Disarm' : 'Arm';
  $('arm').disabled = !online || (!d.armed && (!d.referenced || d.stopped));
  $('reference').disabled = !online || d.armed;
  $('center').disabled = !online || !s.owned || d.stopped || !d.referenced;

  const hint = padHint(s, d);
  $('pad').classList.toggle('enabled', !hint);
  $('pad-hint').textContent = hint;

  const scale = d.motion?.speed ?? 1;
  if (document.activeElement !== $('speed')) $('speed').value = scale;
  updateSpeedLabel(Number($('speed').value), pan.speed, tilt.speed);
}

function padHint(s, d) {
  if (s.link !== 'online') return 'Camera offline';
  if (d.stopped && d.fault === 'timing_fault') return 'Timing fault: position lost. Disarm, align the head, set the reference.';
  if (d.stopped) return 'STOP latched. Disarm, then set the reference.';
  if (!d.referenced) return 'Set the reference to begin';
  if (!d.armed) return 'Arm the motors to move';
  if (!s.owned) return 'Armed by another controller. Disarm, then arm here.';
  return '';
}

function updateSpeedLabel(scale, panMax, tiltMax) {
  $('speed-value').textContent = `${Math.round(scale * 100)} %`;
  $('speed-detail').textContent = panMax && tiltMax
    ? `Full pad: pan ${(panMax * scale).toFixed(1)}°/s · tilt ${(tiltMax * scale).toFixed(1)}°/s` : '';
}

let toastTimer = 0;
function toast(text) {
  $('toast').textContent = text;
  $('toast').classList.add('shown');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => $('toast').classList.remove('shown'), 3500);
}

// Controls
$('arm').addEventListener('click', () => session?.send(session.known?.armed ? 'disarm' : 'arm'));
$('center').addEventListener('click', () => session?.send('center'));
$('stop').addEventListener('click', () => session?.stop());
$('disconnect').addEventListener('click', () => disconnect());
$('speed').addEventListener('input', () => {
  const [pan, tilt] = session?.known?.axes ?? [{}, {}];
  updateSpeedLabel(Number($('speed').value), pan.speed, tilt.speed);
});
$('speed').addEventListener('change', () => session?.send('motion', { speed: Number($('speed').value) }));

$('reference').addEventListener('click', () => {
  const pose = session?.known?.last_pose;
  $('ref-last').hidden = !pose?.valid;
  if (pose?.valid) $('ref-last').textContent = `Use last rest pose ${fmt(pose.pan)} / ${fmt(pose.tilt)}`;
  $('reference-dialog').showModal();
});
$('ref-last').addEventListener('click', () => {
  const pose = session.known.last_pose;
  $('ref-pan').value = pose.pan;
  $('ref-tilt').value = pose.tilt;
});
$('reference-dialog').addEventListener('close', () => {
  if ($('reference-dialog').returnValue !== 'ok' || !session) return;
  session.send('reference', { pan: Number($('ref-pan').value), tilt: Number($('ref-tilt').value) });
});

// Jog pad: drag maps to a vector; lifting or cancelling sends zero.
const pad = $('pad');
const knob = $('knob');
let dragging = null;

function padVector(event) {
  const r = pad.getBoundingClientRect();
  const radius = r.width / 2;
  let x = (event.clientX - r.left - radius) / radius;
  let y = (event.clientY - r.top - radius) / radius;
  const length = Math.hypot(x, y);
  if (length > 1) { x /= length; y /= length; }
  knob.style.transform = `translate(${x * radius * 0.72}px, ${y * radius * 0.72}px)`;
  return shapeJog(x, -y);
}

pad.addEventListener('pointerdown', (event) => {
  if (!pad.classList.contains('enabled')) return;
  dragging = event.pointerId;
  pad.setPointerCapture(event.pointerId);
  pad.classList.add('active');
  session?.setJog(padVector(event));
});
pad.addEventListener('pointermove', (event) => {
  if (event.pointerId === dragging) session?.setJog(padVector(event));
});
function release(event) {
  if (event.pointerId !== dragging) return;
  dragging = null;
  pad.classList.remove('active');
  knob.style.transform = '';
  session?.setJog({ pan: 0, tilt: 0 });
}
pad.addEventListener('pointerup', release);
pad.addEventListener('pointercancel', release);
pad.addEventListener('lostpointercapture', release);

// Keyboard: arrows jog at half speed while held; Escape is STOP.
const held = new Set();
const KEYS = { ArrowLeft: [-0.5, 0], ArrowRight: [0.5, 0], ArrowUp: [0, 0.5], ArrowDown: [0, -0.5] };
function keyJog() {
  let pan = 0, tilt = 0;
  for (const key of held) { pan += KEYS[key][0]; tilt += KEYS[key][1]; }
  session?.setJog({ pan, tilt });
}
document.addEventListener('keydown', (event) => {
  if (event.key === 'Escape' && session && !$('reference-dialog').open) return void session.stop();
  if (!(event.key in KEYS) || event.target.closest('input, dialog') || !pad.classList.contains('enabled')) return;
  event.preventDefault();
  if (!held.has(event.key)) { held.add(event.key); keyJog(); }
});
document.addEventListener('keyup', (event) => {
  if (held.delete(event.key)) keyJog();
});

// Leaving the page or tab: STOP if this page could be moving the head (the 5 s watchdog backs it).
document.addEventListener('visibilitychange', () => {
  if (document.hidden) { held.clear(); session?.onHidden(); }
});
window.addEventListener('pagehide', () => session?.onHidden());
