// Draws town.world.clj. The rules decide everything, this only shows it.
import {stage, label, follow} from 'simmis/scene';

export default function town(world) {
  const {THREE, scene, each, onClick, onMove} = stage({size: 60});
  const mat = (color, more) => new THREE.MeshStandardMaterial({color, roughness: 0.85, ...more});
  const add = (geometry, material, [x, y, z], parent = scene) => {
    const m = new THREE.Mesh(geometry, material);
    m.position.set(x, y, z); m.castShadow = m.receiveShadow = true; parent.add(m);
    return m;
  };
  const box = (w, h, d) => new THREE.BoxGeometry(w, h, d);
  const some = i => { const x = Math.sin(i * 127.1) * 43758.5453; return x - Math.floor(x); };

  const banks = [-1, 1].map(s => add(box(54, 4, 124), mat('#a9b88c'), [s * 34, -2, 0]));
  const water = add(new THREE.PlaneGeometry(600, 600, 1, 1), mat('#5f93a6', {roughness: 0.25, metalness: 0.1}), [0, -1.4, 0]);
  water.rotation.x = -Math.PI / 2;

  // Trees, away from the bridges.
  const spots = Array.from({length: 150}, (_, i) => [(some(i) < 0.5 ? -1 : 1) * (9.5 + 48 * some(i + 500) ** 1.3), some(i + 900) * 116 - 58])
    .filter(([x, z]) => Math.abs(x) > 14 || (Math.abs(z + 30) > 7 && Math.abs(z - 28) > 7));
  const crowns = new THREE.InstancedMesh(new THREE.IcosahedronGeometry(1.5, 1), mat('#6f8f5a', {flatShading: true}), spots.length);
  const trunks = new THREE.InstancedMesh(new THREE.CylinderGeometry(0.2, 0.28, 1.6, 6), mat('#7b6249'), spots.length);
  const o = new THREE.Object3D();
  spots.forEach(([x, z], i) => {
    const s = 0.7 + 0.7 * some(i + 77);
    o.rotation.set(0, i, 0); o.scale.setScalar(s);
    o.position.set(x, 0.8 * s, z); o.updateMatrix(); trunks.setMatrixAt(i, o.matrix);
    o.position.y = 2.6 * s; o.updateMatrix(); crowns.setMatrixAt(i, o.matrix);
    crowns.setColorAt(i, new THREE.Color().setHSL(0.24 + 0.07 * some(i + 3), 0.27, 0.38 + 0.1 * some(i + 9)));
  });
  crowns.castShadow = trunks.castShadow = crowns.receiveShadow = true;
  scene.add(crowns, trunks);

  let homes = null, people = null;
  const shops = new Map(), bridges = new Map(), pins = new Map();
  const tint = {0: '#6d6a66', 1: '#e07a3f', 2: '#d9b23c', 3: '#3f6f9f'};
  const colors = Object.fromEntries(Object.entries(tint).map(([k, v]) => [k, new THREE.Color(v)]));

  function buildHomes(list) {
    homes = new THREE.Group(); scene.add(homes);
    const walls = new THREE.InstancedMesh(box(2.6, 2, 2.6), mat('#ffffff'), list.length);
    const roofs = new THREE.InstancedMesh(new THREE.ConeGeometry(2.25, 1.5, 4), mat('#ffffff', {flatShading: true}), list.length);
    list.forEach(([x, z], i) => {
      o.scale.setScalar(1); o.rotation.set(0, some(i) * 0.5, 0);
      o.position.set(x, 1, z); o.updateMatrix(); walls.setMatrixAt(i, o.matrix);
      walls.setColorAt(i, new THREE.Color().setHSL(0.09, 0.25, 0.8 + 0.12 * some(i + 5)));
      o.rotation.y += Math.PI / 4; o.position.y = 2.75; o.updateMatrix(); roofs.setMatrixAt(i, o.matrix);
      roofs.setColorAt(i, new THREE.Color().setHSL(0.03 + 0.03 * some(i + 8), 0.4, 0.4 + 0.1 * some(i + 2)));
    });
    walls.castShadow = walls.receiveShadow = roofs.castShadow = true;
    homes.add(walls, roofs);
    people = new THREE.InstancedMesh(new THREE.CapsuleGeometry(0.42, 0.8, 3, 8), mat('#ffffff'), list.length);
    people.castShadow = true; people.frustumCulled = false; scene.add(people);
  }

  function showShops(list) {
    for (const [id, s] of Object.entries(list)) {
      if (!shops.has(id)) {
        const g = new THREE.Group(); g.position.set(s.x, 0, s.z); scene.add(g);
        const w = 3.5 + s.size * 0.55;
        add(box(w + 3, 0.3, w + 3), mat('#d8d2c4'), [0, 0.15, 0], g);
        const body = add(box(w, 1, w), mat('#f1ede4'), [0, 0, 0], g);
        const top = add(box(w + 0.7, 0.6, w + 0.7), mat('#c2563a'), [0, 0, 0], g);
        const sign = label(s.name); g.add(sign);
        shops.set(id, {g, body, top, sign, h: 0.1});
      }
      shops.get(id).data = s;
    }
    for (const [id, s] of shops) if (!list[id]) { scene.remove(s.g); shops.delete(id); }
  }

  function showBridges(list) {
    for (const [id, b] of Object.entries(list)) {
      if (!bridges.has(id)) {
        const g = new THREE.Group(); g.position.set(0, 0, b.z); g.userData.bridge = id; scene.add(g);
        const deck = add(box(20, 0.6, 5), mat('#c9bda6'), [0, 0.1, 0], g);
        for (const z of [-2.4, 2.4]) add(box(20, 0.9, 0.25), mat('#8d8271'), [0, 0.8, z], g);
        for (const x of [-4, 4]) add(box(1.4, 3, 4.4), mat('#9a8f7c'), [x, -1.5, 0], g);
        const gates = new THREE.Group(); g.add(gates);
        for (const x of [-8.5, 8.5]) add(box(0.5, 1.6, 4.6), mat('#c93f33', {emissive: '#551008'}), [x, 1.4, 0], gates);
        const sign = label('Closed', {size: 2.4, back: '#c93f33f0', color: '#ffffff'}); sign.position.y = 6; gates.add(sign);
        bridges.set(id, {g, deck, gates});
      }
      bridges.get(id).gates.visible = !b.open;
    }
  }

  function showViewers(list) {
    const others = list.filter(v => v.id !== world.me.id && v.at);
    for (const v of others) {
      if (!pins.has(v.id)) {
        const g = new THREE.Group();
        const cone = add(new THREE.ConeGeometry(0.9, 2.6, 16), mat('#7a4fc0', {emissive: '#2a1050'}), [0, 1.3, 0], g);
        cone.rotation.x = Math.PI;
        const sign = label(v.name, {size: 2.2, back: '#7a4fc0f0', color: '#ffffff'}); sign.position.y = 5; g.add(sign);
        g.position.set(v.at[0], 0, v.at[1]); scene.add(g); pins.set(v.id, g);
      }
      pins.get(v.id).userData.to = v.at;
    }
    for (const [id, g] of pins) if (!others.some(v => v.id === id)) { scene.remove(g); pins.delete(id); }
  }

  world.onFrame(({state, viewers, branch}) => {
    if (!homes) buildHomes(state.homes);
    showShops(state.shops); showBridges(state.bridges); showViewers(viewers.filter(v => v.branch === branch));
  });

  const between = follow(world);
  each((dt, t) => {
    const f = between(); if (!f) return;
    const a = f.before.state.people, b = f.now.state.people;
    for (let i = 0; i < b.length; i++) {
      const [x, z, doing] = b[i], [px, pz] = a[i] || b[i];
      const inside = doing === 0 || doing === 2, walking = x !== px || z !== pz;
      o.rotation.set(0, 0, 0); o.scale.setScalar(inside ? 0.001 : 1);
      o.position.set(px + (x - px) * f.part, 0.95 + (walking ? 0.16 * Math.abs(Math.sin(t * 9 + i)) : 0) + (Math.abs(x) < 9 ? 0.4 : 0), pz + (z - pz) * f.part);
      o.updateMatrix(); people.setMatrixAt(i, o.matrix); people.setColorAt(i, colors[doing]);
    }
    people.instanceMatrix.needsUpdate = true; if (people.instanceColor) people.instanceColor.needsUpdate = true;
    const ease = 1 - Math.exp(-dt * 3);
    for (const it of shops.values()) {
      const {data, body, top, sign} = it;
      it.h += (1.6 + data.share * 24 - it.h) * ease;
      body.scale.y = it.h; body.position.y = it.h / 2 + 0.3; top.position.y = it.h + 0.6; sign.position.y = it.h + 4;
      sign.write(`${data.name}\n${Math.round(data.share * 100)} %`);
    }
    for (const g of pins.values()) { g.position.x += (g.userData.to[0] - g.position.x) * ease * 2; g.position.z += (g.userData.to[1] - g.position.z) * ease * 2; }
  });

  const bridgeOf = object => { while (object && !object.userData.bridge) object = object.parent; return object?.userData.bridge; };
  const targets = () => [...[...bridges.values()].map(b => b.g), ...banks];
  onClick(targets, hit => {
    const id = bridgeOf(hit.object);
    world.send(id ? {type: 'bridge', id} : {type: 'shop', x: Math.round(hit.point.x), z: Math.round(hit.point.z)});
  });
  let told = 0;
  onMove(targets, hit => {
    document.body.style.cursor = hit ? 'pointer' : '';
    if (hit && performance.now() - told > 80) { told = performance.now(); world.here([+hit.point.x.toFixed(1), +hit.point.z.toFixed(1)]); }
  });
}
