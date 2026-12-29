// Exercise the scene kit with a controlled clock, without a renderer or wall-time sleeps.
const assert = require('node:assert/strict');
const vm = require('node:vm');
const code = require('esbuild').buildSync({
  entryPoints: [require.resolve('../scene-kit.js')],
  bundle: true, write: false, format: 'iife', globalName: 'kit'
}).outputFiles[0].text;

function viewer(options) {
  let time = 0, receive, look;
  const context = {AbortController, performance: {now: () => time}, addEventListener(type, f) {
    if (type === 'simmis:look') look = f;
  }};
  vm.runInNewContext(code, context, {filename: 'scene-kit.js'});
  const sample = context.kit.follow({onFrame(f) { receive = f; }}, options);
  return {
    send(at, tick, extra) {
      time = at;
      const frame = {branch: 0, hz: 10, running: true, live: true, tick, ...extra};
      receive(frame);
      return frame;
    },
    tick(at) {
      time = at;
      const {before, now, part} = sample();
      assert.equal(before.branch, now.branch);
      assert.ok(part >= 0 && part <= 1);
      return before.tick + (now.tick - before.tick) * part;
    },
    sample, look
  };
}

for (const bufferTicks of [0, 1.5, 6]) {
  assert.throws(() => viewer({bufferTicks}), /buffer/);
}

{
  const v = viewer();
  assert.equal(v.sample(), null);
  v.send(0, 0);
  const poses = [];
  for (let i = 1; i <= 10; i++) {
    v.send(i * 100, i);
    for (let j = 0; j < 3; j++) poses.push(v.tick(i * 100 + j * 100 / 3));
  }
  poses.forEach((tick, i) => assert.ok(Math.abs(tick - i / 3) < 1e-8));
  assert.equal(v.tick(1500), 10);
  // A reconnect after a long silence may advance by just one tick.
  v.send(1800, 11);
  assert.equal(v.tick(1800), 11);
}

{
  const v = viewer({bufferTicks: 2});
  v.send(0, 0);
  v.send(100, 1);
  v.send(200, 2);
  // Missing tick 3. At 4, play from 2 to 4 over two ticks.
  v.send(400, 4);
  assert.equal(v.tick(450), 2.5);
  const duplicate = v.send(460, 4, {viewers: ['someone']});
  assert.equal(v.sample().now, duplicate);
  assert.equal(v.tick(500), 3);
  v.look();
  assert.equal(v.tick(500), 4);
}

{
  const v = viewer({bufferTicks: 2});
  let previous = 0;
  for (let i = 0; i < 120; i++) {
    const t = i * 100 + [0, 35, 5, 55][i % 4];
    if (i % 17 !== 16) v.send(t, i);
    const tick = v.tick(t);
    assert.ok(previous <= tick && tick <= i && i - tick < 3);
    previous = tick;
  }
  // A burst of individually adjacent frames must also bound retained history.
  for (let i = 120; i <= 200; i++) v.send(12000, i);
  assert.ok(v.tick(12000) >= 193);
}

for (const [tick, extra] of [
  [9], [16], [11, {branch: 1}], [11, {running: false}], [11, {live: false}],
  [11, {hz: 20}], [11, {state: 'seek'}]
]) {
  const v = viewer({continuous: (a, b) => a.state === b.state});
  v.send(0, 9);
  v.send(100, 10);
  assert.equal(v.tick(150), 9.5);
  const frame = v.send(170, tick, extra);
  assert.equal(v.sample().before, frame);
  assert.equal(v.sample().now, frame);
  if (extra?.running === false || extra?.live === false) {
    const resumed = v.send(250, tick + 1);
    assert.equal(v.sample().before, resumed);
  }
}
// A single image can cover several materials and a custom mesh.
{
  const context = {AbortController};
  vm.runInNewContext(code, context, {filename: 'scene-kit.js'});
  const THREE = require('three');
  const map = new THREE.Texture({naturalWidth: 128, naturalHeight: 64, width: 32, height: 16});
  map.colorSpace = THREE.SRGBColorSpace;
  map.repeat.set(3, 4);
  map.rotation = 0.2;
  const sheet = context.kit.atlas(map);
  assert.deepEqual([...sheet.uv(0, 0)], [0, 1]);
  assert.deepEqual([...sheet.uv(128, 64)], [1, 0]);
  assert.deepEqual([...sheet.uv(32.5, 16)], [32.5 / 128, 0.75]);
  const a = sheet.region(32, 8, 64, 16);
  const b = sheet.region(0, 32, 128, 32);
  assert.equal(a.source, map.source);
  assert.equal(a.colorSpace, map.colorSpace);
  assert.deepEqual(a.repeat.toArray(), [0.5, 0.25]);
  assert.deepEqual(a.offset.toArray(), [0.25, 0.625]);
  assert.deepEqual(new THREE.Vector2(0, 1).applyMatrix3(a.matrix).toArray(), [0.25, 0.875]);
  a.offset.set(1, 1);
  assert.deepEqual(b.offset.toArray(), [0, 0]);
  assert.deepEqual(map.repeat.toArray(), [3, 4]);
  assert.equal(map.rotation, 0.2);
  for (const args of [[-1, 0, 1, 1], [64, 0, 65, 1], [0, 63, 1, 2], [0, 0, 1, 0], [1.2, 1, 1, 1]]) {
    assert.throws(() => sheet.region(...args), /atlas/i);
  }
  assert.throws(() => sheet.uv(NaN, 1), /outside/);
  assert.throws(() => context.kit.atlas(new THREE.Texture()), /loaded/);
  const unflipped = map.clone();
  unflipped.flipY = false;
  const raw = context.kit.atlas(unflipped);
  assert.deepEqual([...raw.uv(32, 8)], [0.25, 0.125]);
  assert.deepEqual(raw.region(32, 8, 64, 16).offset.toArray(), [0.25, 0.125]);
}

// Weather always starts from the captured dry state, even after many frames.
{
  const context = {AbortController};
  vm.runInNewContext(code, context, {filename: 'scene-kit.js'});
  const THREE = require('three');
  const mat = new THREE.MeshStandardMaterial({color: '#7799aa', roughness: 0.8});
  const dry = mat.color.clone(), original = {};
  const stage = {scene: {fog: original}, sun: {intensity: 4}, skyLight: {intensity: 1}};
  const apply = context.kit.weather(stage, {surfaces: [mat]});
  const rain = {cloud: 0.7, wetness: 1, visibility: 80};
  apply(rain);
  const wet = mat.color.clone();
  assert.ok(wet.r < dry.r && mat.roughness < 0.8);
  assert.ok(stage.sun.intensity < 4 && stage.skyLight.intensity > 1);
  assert.ok(Math.abs(Math.exp(-((stage.scene.fog.density * 80) ** 2)) - 0.05) < 1e-9);
  apply(rain);
  assert.ok(mat.color.equals(wet));
  assert.throws(() => apply({cloud: 2}), /Cloud/);
  assert.throws(() => apply({visibility: 0}), /Visibility/);
  assert.throws(() => context.kit.weather(stage, {surfaces: [{}]}), /roughness/);
  apply();
  assert.ok(mat.color.equals(dry));
  assert.equal(mat.roughness, 0.8);
  assert.equal(stage.sun.intensity, 4);
  assert.equal(stage.skyLight.intensity, 1);
  assert.equal(stage.scene.fog, original);
}
console.log('S3 scene playback, timing, copy boundaries, camera samples, texture atlases and weather passed');
