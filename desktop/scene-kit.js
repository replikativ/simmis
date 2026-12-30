// What most scenes need, so that their own code is about their subject.
// import {stage, label, follow} from 'simmis/scene'
import * as THREE from 'three';
import {OrbitControls} from 'three/addons/controls/OrbitControls.js';

export function stage({size = 60, sky = '#dfe7ea', from = [0.75, 0.75, 1.05], manual = false} = {}) {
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
  const skyLight = new THREE.HemisphereLight('#f4f8ff', '#8a7f6a', 1.5);
  scene.add(skyLight);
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
  // The draft camera may ask for several perspectives of the same frame.
  // Draw all of them before advancing the scene again.
  let panels;
  function draw() {
    if (!panels) return renderer.render(scene, camera);
    renderer.clear();
    renderer.setScissorTest(true);
    for (const {x, y, w, h, eye} of panels) {
      renderer.setViewport(x, y, w, h);
      renderer.setScissor(x, y, w, h);
      renderer.render(scene, eye);
    }
    renderer.setScissorTest(false);
    renderer.setViewport(0, 0, innerWidth, innerHeight);
  }
  if (!manual) renderer.setAnimationLoop(() => {
    const dt = Math.min(clock.getDelta(), 0.1);
    controls.update();
    steps.forEach(f => f(dt, clock.elapsedTime));
    draw();
  });
  // For one picture: let movements come to their end without drawing them.
  addEventListener('simmis:look', ({detail: {from, at, views}}) => {
    for (let i = 1; i <= 60; i++) steps.forEach(f => f(0.05, clock.elapsedTime + i * 0.05));
    if (at) controls.target.set(...at);
    if (from) camera.position.set(...from);
    panels = null;
    if (views) {
      const cols = Math.ceil(Math.sqrt(views.length)), rows = Math.ceil(views.length / cols);
      const w = Math.floor(innerWidth / cols), h = Math.floor(innerHeight / rows);
      panels = views.map((point, i) => {
        const eye = camera.clone(false);
        eye.position.set(...point);
        eye.lookAt(controls.target);
        eye.aspect = w / h;
        eye.updateProjectionMatrix();
        return {x: i % cols * w, y: (rows - 1 - Math.floor(i / cols)) * h, w, h, eye};
      });
    }
    // An idle scene may never request another frame on its own.
    if (manual) {
      controls.update();
      draw();
    }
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
  return {THREE, scene, camera, controls, renderer, sun, skyLight, draw, each: f => steps.add(f), onClick, onMove};
}

// Colour maps use sRGB. Normal, roughness and other data maps stay linear.
export async function texture(world, name, {data = false} = {}) {
  const file = await world.file(name);
  const url = URL.createObjectURL(file);
  try {
    const map = await new THREE.TextureLoader().loadAsync(url);
    if (!data) map.colorSpace = THREE.SRGBColorSpace;
    return map;
  } finally {
    URL.revokeObjectURL(url);
  }
}

// Pixel edges on the original image start at its top left. Keep one decoded
// source for all the materials and use the same coordinates for mesh UVs.
export function atlas(map) {
  const image = map?.image;
  const width = image?.naturalWidth ?? image?.width;
  const height = image?.naturalHeight ?? image?.height;
  if (!map?.isTexture || ![width, height].every(n => Number.isInteger(n) && n > 0)) {
    throw new TypeError('An atlas needs a loaded image texture.');
  }
  const v = y => map.flipY ? 1 - y / height : y / height;
  function uv(x, y) {
    if (!(Number.isFinite(x) && x >= 0 && x <= width &&
          Number.isFinite(y) && y >= 0 && y <= height)) {
      throw new RangeError(`Atlas point (${x}, ${y}) outside ${width} × ${height} pixels.`);
    }
    return [x / width, v(y)];
  }
  function region(x, y, w, h) {
    if (![x, y, w, h].every(Number.isInteger) || w <= 0 || h <= 0) {
      throw new RangeError('An atlas region needs integer coordinates and positive pixel dimensions.');
    }
    uv(x, y);
    uv(x + w, y + h);
    const part = map.clone();
    part.offset.set(x / width, v(map.flipY ? y + h : y));
    part.repeat.set(w / width, h / height);
    part.rotation = 0;
    part.center.set(0, 0);
    part.updateMatrix();
    return part;
  }
  return {width, height, uv, region};
}

// A local art direction preset. Always start from the authored dry appearance
// so changing a slider or replaying the same tick never accumulates changes.
export function weather({scene, sun, skyLight}, {surfaces = [], haze = '#b8c6cb'} = {}) {
  const direct = sun.intensity, diffuse = skyLight.intensity, clear = scene.fog;
  const mist = new THREE.FogExp2(haze, 0);
  const dry = surfaces.map(m => {
    if (!m?.color?.isColor || !Number.isFinite(m.roughness)) {
      throw new TypeError('Weather surfaces need materials with colour and roughness.');
    }
    return {m, color: m.color.clone(), roughness: m.roughness};
  });
  return ({cloud = 0, wetness = 0, visibility = Infinity} = {}) => {
    if (![cloud, wetness].every(x => Number.isFinite(x) && x >= 0 && x <= 1) ||
        typeof visibility !== 'number' || !(visibility > 0)) {
      throw new RangeError('Cloud and wetness must be between 0 and 1. Visibility must be positive.');
    }
    sun.intensity = direct * (1 - 0.85 * cloud);
    skyLight.intensity = diffuse * (1 + 0.2 * cloud);
    // At the requested distance, 95% of the fragment colour comes from fog.
    mist.density = Math.sqrt(-Math.log(0.05)) / visibility;
    scene.fog = visibility === Infinity ? clear : mist;
    for (const {m, color, roughness} of dry) {
      m.color.copy(color).multiplyScalar(1 - 0.32 * wetness);
      m.roughness = roughness * (1 - 0.65 * wetness);
    }
  };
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

// Play snapshots in tick time. The model and its input acknowledgements
// always use the latest frame. Only the poses drawn by the scene lag behind.
export function follow(world, {bufferTicks = 1, continuous = () => true} = {}) {
  if (!Number.isInteger(bufferTicks) || bufferTicks < 1 || bufferTicks > 5) {
    throw new RangeError('Choose a buffer of 1 to 5 ticks');
  }
  const frames = [];
  let cursor, at, received, rate = 1;
  function advance(time, last) {
    // Hold at the last known tick through an outage. Never predict an action.
    cursor = Math.min(last.tick, cursor + (time - at) * last.hz * rate / 1000);
    at = time;
    while (frames.length > 1 && frames[1].tick <= cursor) frames.shift();
  }
  function reset(frame, time) {
    frames.length = 0;
    frames.push(frame);
    cursor = frame.tick - bufferTicks;
    at = time;
    rate = 1;
  }
  world.onFrame(frame => {
    const time = performance.now(), last = frames.at(-1);
    const stalled = last && (time - received) * last.hz > 5000;
    received = time;
    if (!last || stalled || frame.branch !== last.branch || frame.hz !== last.hz ||
        frame.live === false || last.live === false || frame.running === false || last.running === false ||
        frame.tick < last.tick || frame.tick - last.tick > 5 || !continuous(last, frame)) {
      reset(frame, time);
      return;
    }
    advance(time, last);
    if (frame.tick === last.tick) {
      frames[frames.length - 1] = frame;
      return;
    }
    const excess = frame.tick - cursor - bufferTicks;
    if (excess > 5) return reset(frame, time);
    // Recover the requested delay gradually, without rewinding on a late packet.
    rate = 1 + Math.max(-0.1, Math.min(0.1, excess * 0.1));
    frames.push(frame);
  });
  // An agent's picture is evidence about the requested tick.
  addEventListener('simmis:look', () => {
    if (frames.length) reset(frames.at(-1), performance.now());
  }, {capture: true});
  return () => {
    if (!frames.length) return null;
    advance(performance.now(), frames.at(-1));
    const [before, now] = frames;
    if (!now || cursor <= before.tick) return {before, now: before, part: 1};
    return {before, now, part: (cursor - before.tick) / (now.tick - before.tick)};
  };
}
