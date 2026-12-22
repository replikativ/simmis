// Loopback only. Pace each direction of one TCP connection, including the
// WebSocket handshake. Time spent behind earlier bytes counts toward latency.
const net = require('node:net');
module.exports = async function link(port, delayMs, mbps) {
  function pipe(source, target) {
    let available = 0;
    const queue = [];
    let timer;
    function flush() {
      timer = null;
      while (queue.length && !target.destroyed) {
        const wait = queue[0].at - performance.now();
        if (wait > 0) {
          timer = setTimeout(flush, Math.ceil(wait));
          return;
        }
        if (!target.write(queue.shift().bytes)) return;
      }
      source.resume();
    }
    source.on('data', bytes => {
      const now = performance.now();
      available = Math.max(now, available) + 8 * bytes.length / (1000 * mbps);
      queue.push({bytes, at: available + delayMs});
      if (available - now > 200) source.pause();
      if (!timer && !target.writableNeedDrain) flush();
    });
    target.on('drain', flush);
    source.on('error', () => source.destroy());
    source.on('close', () => {
      clearTimeout(timer);
      target.destroy();
    });
  }
  const server = net.createServer(client => {
    const upstream = net.connect(port, '127.0.0.1');
    pipe(client,upstream);
    pipe(upstream,client);
  });
  await new Promise(resolve => server.listen(0,'127.0.0.1',resolve));
  return server;
};
