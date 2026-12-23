import {setHarfBuzzWasmUrl} from '@docx-editor.dev/core/layout';
import wasm from '@docx-editor.dev/core/harfbuzz.wasm';
import {createDocxEditor} from '@docx-editor.dev/core';
setHarfBuzzWasmUrl(wasm);

// One private channel for one revision. Only the host can request bytes.
// No Memory identifiers, URLs, desktop session or publication authority here.
addEventListener('message', event => {
  if (event.source !== parent || event.origin !== new URL(location.href).origin ||
      !event.ports[0] || !(event.data instanceof ArrayBuffer)) return;
  const port = event.ports[0];
  const status = type => port.postMessage(type);
  const tools = document.getElementById('tools');
  try {
    const editor = createDocxEditor({
      container: document.getElementById('editor'), fonts: []
    });
    editor.on('error', () => status('error'));
    editor.load(new Uint8Array(event.data));
    const buttons = [];
    for (const action of ['undo', 'redo', 'bold', 'italic', 'underline']) {
      const mark = action !== 'undo' && action !== 'redo';
      const command = mark ? {type:'toggleMark', mark:action} : {type:action};
      const b = document.createElement('button');
      b.title = action[0].toUpperCase() + action.slice(1);
      b.setAttribute('aria-label', b.title);
      b.textContent = {undo:'↶',redo:'↷',bold:'B',italic:'I',underline:'U'}[action];
      if (action === 'bold') b.style.fontWeight = 'bold';
      if (action === 'italic') b.style.fontStyle = 'italic';
      if (action === 'underline') b.style.textDecoration = 'underline';
      b.onmousedown = e => e.preventDefault();
      b.onclick = () => editor.exec(command);
      tools.append(b);
      buttons.push(() => {
        b.disabled = !editor.can(command).ok;
        if (mark) b.setAttribute('aria-pressed', String(editor.isActive(command)));
      });
    }
    const refresh = () => buttons.forEach(update => update());
    editor.on('selectionChange', refresh);
    editor.on('change', () => { status('dirty'); refresh(); });
    refresh();
    document.addEventListener('click', e => {
      if (e.target.closest('a')) e.preventDefault();
    }, true);
    port.onmessage = async e => {
      if (e.data !== 'serialize') return;
      try {
        const bytes = await editor.save();
        port.postMessage(bytes, [bytes]);
      } catch { status('failed'); }
    };
    addEventListener('pagehide', () => editor.destroy(), {once:true});
    status('ready');
  } catch { status('error'); }
}, {once:true});
parent.postMessage('simmis:word-ready', new URL(location.href).origin);
