// Runs the code of a view in a worker without an origin, session, page or
// network. The page gives the interpreter and the code, and gets descriptions
// of what to show. Code that does not come to an end is stopped here.
(() => {
  'use strict';
  if (parent === window) return;
  addEventListener('message', ({source, data, ports: [port]}) => {
    if (source !== parent || data?.type !== 'simmis:view' || !port) return;
    const worker = new Worker(URL.createObjectURL(new Blob([data.program], {type: 'text/javascript'})));
    let busy = false, latest = null, queue = [], timer;
    const stop = message => { clearTimeout(timer); worker.terminate(); port.postMessage({type: 'failed', message, stopped: true}); port.onmessage = null; };
    const next = () => {
      // Events come first and in order. Of what there is to show only the newest matters.
      const message = queue.shift() || latest;
      if (!message) return;
      if (message === latest) latest = null;
      busy = true;
      timer = setTimeout(stop, message.type === 'load' ? 15000 : 2000, 'The view took too long and was stopped.');
      worker.postMessage(message);
    };
    worker.onmessage = ({data}) => {
      if (data.type === 'done') { clearTimeout(timer); busy = false; next(); } else port.postMessage(data);
    };
    worker.onerror = e => { e.preventDefault(); stop('The view stopped: ' + e.message); };
    port.onmessage = ({data}) => { if (data.type === 'show') latest = data; else queue.push(data); if (!busy) next(); };
    queue.push({type: 'load', code: data.code, me: data.me}); next();
  }, {once: true});
  addEventListener('DOMContentLoaded', () => parent.postMessage('simmis:view-ready', '*'));
})();
