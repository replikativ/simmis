// What most scenes need, so that their own code is about their subject.
// import {stage, label, follow} from 'simmis/scene'
import * as THREE from 'three';
import {OrbitControls} from 'three/addons/controls/OrbitControls.js';

export function stage({size = 60, sky = '#dfe7ea', from = [0.75, 0.75, 1.05]} = {}) {
  const renderer = new THREE.WebGLRenderer({antialias: true, powerPreference: 'low-power'});
  renderer.setPixelRatio(Math.min(devicePixelRatio, 2));
  renderer.shadowMap.enabled = true;
  renderer.shadowMap.type = THREE.PCFSoftShadowMap;
  renderer.toneMapping = THREE.ACESFilmicToneMapping;
  document.body.append(renderer.domElement);
  const scene = new THREE.Scene();
  scene.background = new THREE.Color(sky);
  scene.fog = new THREE.Fog(sky, size * 2.4, size * 5.5);
  const camera = new THREE.PerspectiveCamera(38, 1, size / 100, size * 12);
  camera.position.set(...from.map(x => x * size * 1.4));
  const controls = new OrbitControls(camera, renderer.domElement);
  controls.enableDamping = true;
  controls.maxPolarAngle = Math.PI * 0.48;
  controls.minDistance = size * 0.2;
  controls.maxDistance = size * 4;
  scene.add(new THREE.HemisphereLight('#f4f8ff', '#8a7f6a', 1.5));
  const sun = new THREE.DirectionalLight('#ffe9c7', 3.2);
  sun.position.set(-size * 0.9, size * 1.3, size * 0.5);
  sun.castShadow = true;
  sun.shadow.mapSize.set(2048, 2048);
  Object.assign(sun.shadow.camera, {left: -size * 1.2, right: size * 1.2, top: size * 1.2, bottom: -size * 1.2, far: size * 5});
  sun.shadow.normalBias = 0.05;
  scene.add(sun);
  const fit = () => {
    const w = Math.max(1, innerWidth), h = Math.max(1, innerHeight);
    renderer.setSize(w, h);
    camera.aspect = w / h;
    camera.updateProjectionMatrix();
  };
  addEventListener('resize', fit); fit();
  const steps = new Set(), clock = new THREE.Clock();
  renderer.setAnimationLoop(() => {
    const dt = Math.min(clock.getDelta(), 0.1);
    controls.update();
    steps.forEach(f => f(dt, clock.elapsedTime));
    renderer.render(scene, camera);
  });
  // For one picture: let movements come to their end without drawing them.
  addEventListener('simmis:look', ({detail: {from, at}}) => {
    for (let i = 1; i <= 60; i++) steps.forEach(f => f(0.05, clock.elapsedTime + i * 0.05));
    if (at) controls.target.set(...at);
    if (from) camera.position.set(...from);
  });
  const ray = new THREE.Raycaster(), at = new THREE.Vector2();
  const hit = (event, objects) => {
    at.set(event.clientX / innerWidth * 2 - 1, 1 - event.clientY / innerHeight * 2);
    ray.setFromCamera(at, camera);
    return ray.intersectObjects(objects, true)[0];
  };
  // A click, not the end of turning the camera.
  let down = null;
  const onClick = (objects, f) => {
    renderer.domElement.addEventListener('pointerdown', e => { down = [e.clientX, e.clientY]; });
    renderer.domElement.addEventListener('pointerup', e => {
      if (down && Math.hypot(e.clientX - down[0], e.clientY - down[1]) < 5) { const h = hit(e, objects()); if (h) f(h); }
      down = null;
    });
  };
  const onMove = (objects, f) => renderer.domElement.addEventListener('pointermove', e => { if (!e.buttons) f(hit(e, objects()) || null, e); });
  return {THREE, scene, camera, controls, renderer, sun, each: f => steps.add(f), onClick, onMove};
}

export function label(text, {size = 3, color = '#1f2a30', back = '#ffffffe6'} = {}) {
  const canvas = document.createElement('canvas'), g = canvas.getContext('2d');
  const sprite = new THREE.Sprite(new THREE.SpriteMaterial({map: new THREE.CanvasTexture(canvas), depthTest: false, transparent: true, toneMapped: false, fog: false}));
  sprite.renderOrder = 10;
  sprite.write = next => {
    if (next === sprite.text) return;
    sprite.text = next;
    const font = '600 44px system-ui, sans-serif', lines = next.split('\n');
    g.font = font;
    canvas.width = Math.ceil(Math.max(...lines.map(l => g.measureText(l).width))) + 44;
    canvas.height = lines.length * 54 + 26;
    g.fillStyle = back; g.beginPath(); g.roundRect(0, 0, canvas.width, canvas.height, 22); g.fill();
    g.font = font; g.fillStyle = color; g.textBaseline = 'middle'; g.textAlign = 'center';
    lines.forEach((l, i) => g.fillText(l, canvas.width / 2, 13 + 27 + i * 54));
    sprite.material.map.dispose();
    sprite.material.map = new THREE.CanvasTexture(canvas);
    sprite.material.map.colorSpace = THREE.SRGBColorSpace;
    sprite.scale.set(size * canvas.width / 80, size * canvas.height / 80, 1);
  };
  sprite.write(text);
  return sprite;
}

// Between two ticks things move on. Gives the last two frames and how far we are.
export function follow(world) {
  let before = null, now = null, at = 0, length = 100;
  world.onFrame(frame => {
    const t = performance.now(), jump = !now || frame.branch !== now.branch || Math.abs(frame.tick - now.tick) > 5;
    before = jump ? frame : now;
    now = frame; at = t; length = 1000 / frame.hz;
  });
  return () => now && {before, now, part: Math.min(1, (performance.now() - at) / length)};
}
