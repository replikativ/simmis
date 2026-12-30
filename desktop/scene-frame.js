// Runs the scene of a Memory in a frame without an origin. It gets the code and
// one port, never an address, token or handle of the desktop.
(() => {
  'use strict';
  // The policy of the page covers every other way out, but not WebRTC.
  for (const name of Object.getOwnPropertyNames(window)) if (/^(webkit)?RTC/.test(name)) delete window[name];
  if (parent === window) return;
  addEventListener('message', async event => {
    if (event.source !== parent || event.data?.type !== 'simmis:scene' || !event.ports[0]) return;
    const port = event.ports[0], listeners = new Set();
    let last = null, failed = false, sent = 0;
    // Keep the most recent lines in this frame. The desktop asks for them
    // only while the local inspector is open. Never publish them to the room.
    const lines = [];
    for (const level of ['debug', 'log', 'info', 'warn', 'error']) {
      const original = console[level].bind(console);
      console[level] = (...args) => {
        original(...args);
        const text = args.slice(0, 8).map(x => {
          if (typeof x === 'function') return '[function]';
          if (x === null || typeof x !== 'object') return String(x).slice(0, 240);
          try { if (x instanceof Error) return String(x.message).slice(0, 240); } catch {}
          return '[object]';
        }).join(' ');
        lines.push((level + ' · ' + text).slice(0, 256));
        if (lines.length > 16) lines.shift();
      };
    }
    const fail = (error, line) => {
      if (failed) return;
      failed = true;
      // Where in the scene, which runs from a blob.
      line = line || String(error?.stack || '').match(/blob:[^\s)]+?:(\d+):\d+/)?.[1];
      port.postMessage({type: 'failed', message: String(error?.message || error).slice(0, 500) + (line ? ` (line ${line})` : '')});
    };
    // An import does not say where the syntax is wrong, a script does.
    const misspelled = url => new Promise(resolve => {
      const script = document.createElement('script');
      addEventListener('error', e => { e.stopImmediatePropagation(); resolve(e.lineno); }, {capture: true, once: true});
      setTimeout(resolve, 500);
      script.type = 'module'; script.src = url; document.head.append(script);
    });
    addEventListener('error', e => fail(e.error || e.message, e.lineno));
    addEventListener('unhandledrejection', e => fail(e.reason));
    // Synthetic actions target this scene's own DOM, after the camera has
    // supplied its frames. No evaluator or access to the desktop document.
    function act(action) {
      if (action.press) {
        const target = document.activeElement || document.body;
        for (const type of ['keydown', 'keyup']) {
          target.dispatchEvent(new KeyboardEvent(type, {key: action.press, bubbles: true, cancelable: true}));
        }
        return;
      }
      const nodes = document.querySelectorAll(action.click || action.fill);
      if (nodes.length !== 1) throw Error('Expected one control, found ' + nodes.length);
      const el = nodes[0];
      if (el.matches(':disabled')) throw Error('Control is disabled');
      el.focus();
      if (action.click) el.click();
      else {
        if (!el.matches('input:not([type=file]), textarea, select')) throw Error('Expected a field');
        el.value = action.value;
        for (const type of ['input', 'change']) el.dispatchEvent(new Event(type, {bubbles: true}));
      }
    }
    port.onmessage = ({data}) => {
      // One sequence for this viewer, including edits from the desktop.
      // The value and the connection stay with the desktop.
      if (data.type === 'number') port.postMessage({type: 'number', request: data.request, n: ++sent});
      if (data.type === 'ping') {
        // Only the camera asks for a sample, once the last frame has settled.
        const pong = {type: 'pong'};
        if (data.readText) pong.text = (document.body?.innerText || '').slice(0, 1025);
        if (data.diagnostics) pong.lines = lines;
        port.postMessage(pong);
      }
      if (data.type === 'act' && event.data.camera) {
        try { act(data.action); }
        catch (error) { fail('Action ' + data.index + ' · ' + error.message); }
      }
      if (data.type === 'frame') { last = data.frame; listeners.forEach(f => f(last)); }
      if (data.type === 'look') dispatchEvent(new CustomEvent('simmis:look', {detail: data}));
    };
    // Only the files declared for this instance cross the frame boundary.
    const assets = new Map((event.data.assets || []).map(([name, type, data]) => [name, {type, data}]));
    const world = {
      async file(name) {
        const entry = assets.get(name);
        if (!entry) throw Error('Undeclared scene asset: ' + name);
        if (!entry.blob) {
          const binary = atob(entry.data), bytes = new Uint8Array(binary.length);
          for (let i = 0; i < bytes.length; i++) bytes[i] = binary.charCodeAt(i);
          entry.blob = new Blob([bytes], {type: entry.type});
          delete entry.data;
        }
        return entry.blob;
      },
      me: event.data.me,
      get frame() { return last; },
      onFrame(f) { listeners.add(f); if (last) f(last); return () => listeners.delete(f); },
      // Live frames report the latest saved input in seen[me.id] and the latest discarded one in ignored[me.id].
      send(input) {
        if (last?.live === false) {
          console.warn('Viewing history. Return to Live or make a copy before sending input.');
          return;
        }
        port.postMessage({type: 'input', value: input, n: ++sent});
        return sent;
      },
      here(at) { port.postMessage({type: 'presence', value: at}); }
    };
    const url = URL.createObjectURL(new Blob([event.data.code], {type: 'text/javascript'}));
    try {
      const scene = await import(url);
      if (typeof scene.default !== 'function') throw Error('The scene has no default function');
      await scene.default(world);
      port.postMessage({type: 'started'});
    } catch (error) { fail(error, error instanceof SyntaxError && await misspelled(url)); }
  }, {once: true});
  addEventListener('DOMContentLoaded', () => parent.postMessage('simmis:scene-ready', '*'));
})();
