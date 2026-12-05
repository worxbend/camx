import * as THREE from 'three';
import { OrbitControls } from 'three/addons/controls/OrbitControls.js';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { RoomEnvironment } from 'three/addons/environments/RoomEnvironment.js';

const el = (id) => document.getElementById(id);
const viewer = el('viewer');
const status = el('status');
const ui = { pan: el('pan'), tilt: el('tilt'), panOut: el('panOut'), tiltOut: el('tiltOut'),
             demo: el('demo'), xray: el('xray'), reset: el('reset') };
const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)').matches;

function fail(message) {
  status.hidden = false;
  status.textContent = message;
}

let renderer;
try {
  renderer = new THREE.WebGLRenderer({ antialias: true, alpha: true });
} catch {
  fail('This browser cannot show 3D (WebGL is unavailable). See the renders on GitHub.');
  throw new Error('WebGL unavailable');
}
renderer.setPixelRatio(Math.min(devicePixelRatio, 2));
renderer.toneMapping = THREE.NeutralToneMapping;
renderer.shadowMap.enabled = true;
viewer.appendChild(renderer.domElement);

const scene = new THREE.Scene();
scene.environment = new THREE.PMREMGenerator(renderer).fromScene(new RoomEnvironment(), 0.04).texture;
scene.environmentIntensity = 0.7;

const camera = new THREE.PerspectiveCamera(30, 1, 1, 5000);
const controls = new OrbitControls(camera, renderer.domElement);
controls.enableDamping = true;
controls.enablePan = false;
controls.minDistance = 160;
controls.maxDistance = 900;
controls.maxPolarAngle = Math.PI * 0.62;

const sun = new THREE.DirectionalLight(0xffffff, 1.2);
sun.position.set(160, 320, 220);
sun.castShadow = true;
sun.shadow.mapSize.set(2048, 2048);
sun.shadow.radius = 6;
Object.assign(sun.shadow.camera, { left: -150, right: 150, top: 150, bottom: -150, near: 10, far: 900 });
scene.add(sun);

const ground = new THREE.Mesh(new THREE.PlaneGeometry(2000, 2000), new THREE.ShadowMaterial({ opacity: 0.12 }));
ground.rotation.x = -Math.PI / 2;
ground.receiveShadow = true;
scene.add(ground);

// CAD is Z-up in millimetres; three.js is Y-up.
const root = new THREE.Group();
root.rotation.x = -Math.PI / 2;
scene.add(root);
const turretPivot = new THREE.Group();
const tiltPivot = new THREE.Group();
root.add(turretPivot);
turretPivot.add(tiltPivot);

const shellMaterials = [];
let meta;

function setPose(pan, tilt) {
  turretPivot.rotation.z = THREE.MathUtils.degToRad(pan);
  tiltPivot.rotation.x = -THREE.MathUtils.degToRad(tilt);  // matches Rot(-tilt, 0, 0) in cad/camx_mini/assembly.py
  ui.pan.value = Math.round(pan);
  ui.tilt.value = Math.round(tilt);
  ui.panOut.textContent = `${Math.round(pan)}°`;
  ui.tiltOut.textContent = `${Math.round(tilt)}°`;
}

function setXray(on) {
  ui.xray.setAttribute('aria-pressed', String(on));
  for (const m of shellMaterials) {
    m.transparent = on;
    m.opacity = on ? 0.14 : 1;
    m.depthWrite = !on;
    m.needsUpdate = true;
  }
}

let demo = false;
let demoClock = 0;
function setDemo(on) {
  demo = on;
  ui.demo.setAttribute('aria-pressed', String(on));
}

function frame() {
  const box = new THREE.Box3().setFromObject(root);
  const size = box.getSize(new THREE.Vector3());
  const target = new THREE.Vector3(0, size.y * 0.47, 0);
  controls.target.copy(target);
  camera.position.copy(target).add(new THREE.Vector3(0.55, 0.32, 1).normalize().multiplyScalar(size.y * 3.2));
  controls.update();
}

function resize() {
  const { clientWidth: w, clientHeight: h } = viewer;
  renderer.setSize(w, h, false);
  camera.aspect = w / h;
  camera.updateProjectionMatrix();
}
new ResizeObserver(resize).observe(viewer);

async function load() {
  meta = await (await fetch('model.json')).json();
  const gltf = await new GLTFLoader().loadAsync('model.glb');
  const [ox, oy, oz] = meta.tilt_axis.origin;
  tiltPivot.position.set(ox, oy, oz);
  root.add(gltf.scene);
  root.updateMatrixWorld(true);
  const meshes = [];
  gltf.scene.traverse((o) => { if (o.isMesh) meshes.push(o); });
  for (const mesh of meshes) {
    const name = meta.groups[mesh.name] ? mesh.name : mesh.parent?.name;
    mesh.castShadow = true;
    mesh.receiveShadow = true;
    mesh.material = mesh.material.clone();
    if (meta.shell.includes(name)) shellMaterials.push(mesh.material);
    const group = meta.groups[name];
    if (group === 'turret') turretPivot.attach(mesh);
    else if (group === 'tilt') tiltPivot.attach(mesh);
  }
  ui.pan.min = meta.pan_deg[0]; ui.pan.max = meta.pan_deg[1];
  ui.tilt.min = meta.tilt_deg[0]; ui.tilt.max = meta.tilt_deg[1];
  setPose(0, 0);
  frame();
  status.hidden = true;
  if (!reducedMotion) setDemo(true);
}

ui.pan.addEventListener('input', () => { setDemo(false); setPose(+ui.pan.value, +ui.tilt.value); });
ui.tilt.addEventListener('input', () => { setDemo(false); setPose(+ui.pan.value, +ui.tilt.value); });
ui.demo.addEventListener('click', () => setDemo(!demo));
ui.xray.addEventListener('click', () => setXray(ui.xray.getAttribute('aria-pressed') !== 'true'));
ui.reset.addEventListener('click', () => { setDemo(false); setXray(false); setPose(0, 0); frame(); });

const timer = new THREE.Timer();
renderer.setAnimationLoop((time) => {
  timer.update(time);
  const dt = timer.getDelta();
  if (demo && meta) {
    demoClock += dt;
    const [tMin, tMax] = meta.tilt_deg;
    const mid = (tMin + tMax) / 2;
    setPose(120 * Math.sin(demoClock * 0.45), mid + (tMax - mid) * 0.9 * Math.sin(demoClock * 0.8));
  }
  controls.update();
  renderer.render(scene, camera);
});

load().catch((err) => {
  console.error(err);
  fail('Could not load the 3D model. Try reloading, or see the renders on GitHub.');
});
