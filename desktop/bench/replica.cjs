// Chromium needs a loopback page origin for the loopback WebSocket.
const {chromium} = require('playwright-core');
const path = require('node:path');
(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless:true});
  let loopback, link;
  try {
    const page = await browser.newPage();
    const remote = process.argv[3] === 'remote';
    if (remote) page.on('console', msg => { if (/^(bulk|idle)/.test(msg.text()) || process.env.VERBOSE) console.log(msg.text().slice(0,300)); });
    const [port, ...fixture] = remote ? require('node:fs').readFileSync(path.join(process.argv[2], 'ready'), 'utf8').split(' ') : [];
    let origin = 'https://replica.invalid';
    if (remote) {
      loopback = require('node:http').createServer((req,res) => {
        res.writeHead(200, {'Content-Type':'text/html'});
        res.end('<script src="/out/test.js"></script>');
      });
      await new Promise(resolve => loopback.listen(0,'127.0.0.1', resolve));
      origin = `http://127.0.0.1:${loopback.address().port}`;
      if (process.env.SLOW_LINK) link = await require('./link.cjs')(Number(port), 20, 20);
      fixture.push(link ? String(link.address().port) : port, Boolean(process.env.CONCURRENT));
    }
    await page.addInitScript(data => { window.fixture = data; }, fixture);
    page.on('pageerror', err => console.error(err.message));
    await page.route('**/*', r => {
      const url = new URL(r.request().url());
      if (url.origin !== origin) return r.abort();
      if (remote && url.pathname === '/') return r.continue();
      if (url.pathname === '/') return r.fulfill({contentType:'text/html',body:'<script src="/out/test.js"></script>'});
      if (!url.pathname.startsWith('/out/')) return r.abort();
      return r.fulfill({path:path.join(process.argv[2],url.pathname)});
    });
    await page.addInitScript(() => {
      const results = [];
      let sample, start, row, payloads;
      window.trackPayloads = keys => { payloads = keys; };
      const open = name => new Promise((resolve,reject) => {
        const req = indexedDB.open(name);
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => reject(req.error);
      });
      window.failure = error => { window.report = {error:String(error)}; };
      window.finish = () => { window.report = {results}; };
      window.startCase = (n, projection) => {
        sample = {n, projectedJSONBytes:new TextEncoder().encode(JSON.stringify(projection)).length};
        results.push(sample);
      };
      window.startRead = mode => {
        row = sample[mode] = {originGets:0, originBytes:0, cacheGets:0};
        if (payloads) row.payloads = [];
        start = performance.now();
      };
      window.endRead = () => { row.ms = +(performance.now()-start).toFixed(2); row = null; };
      const socket = window.WebSocket;
      window.WebSocket = class extends socket {
        constructor(...args) {
          super(...args);
          this.addEventListener('message', ({data}) => {
            if (row) {
              row.originGets++;
              row.originBytes += data.size ?? data.byteLength;
            }
          });
        }
      };
      const get = IDBObjectStore.prototype.get;
      IDBObjectStore.prototype.get = function(...args) {
        const req = get.apply(this,args);
        if (row && this.transaction.db.name.startsWith('origin-')) {
          const target = row;
          target.originGets++;
          const index = payloads?.indexOf(args[0]);
          if (index >= 0 && !target.payloads.includes(index)) target.payloads.push(index);
          req.addEventListener('success', () => {target.originBytes += req.result?.size || 0;});
        } else if (row) row.cacheGets++;
        return req;
      };
      window.preload = async (origin, cache, done) => {
        try {
          const src = await open(origin), dst = await open(cache);
          const then = performance.now();
          const store = src.transaction('').objectStore('');
          const keys = store.getAllKeys(), values = store.getAll();
          values.onsuccess = () => {
            const tx = dst.transaction('', 'readwrite');
            const target = tx.objectStore('');
            values.result.forEach((blob,i) => target.put(blob,keys.result[i]));
            tx.oncomplete = () => {
              sample.preload = {nodes:keys.result.length, bytes:values.result.reduce((b,v)=> b+v.size,0),
                                ms:+(performance.now()-then).toFixed(2)};
              src.close(); dst.close(); done();
            };
            tx.onabort = () => window.failure(tx.error);
          };
        } catch(e) { window.failure(e); }
      };
    });
    await page.goto(origin);
    await page.waitForFunction(() => window.report, null, {timeout:120000});
    const report = await page.evaluate(() => window.report);
    console.log(JSON.stringify(report));
    if (report.error) throw new Error(report.error);
    if (remote) {
      const assert = require('node:assert/strict');
      const [sample] = report.results;
      assert.ok(sample.cold.originGets > 0 && sample.coldContent.originGets > 0);
      assert.ok(sample.warm.cacheGets > 0);
      assert.equal(sample.warm.originGets, 0);
      assert.equal(sample.warmContent.originGets, 0);
    } else if (process.argv[3] === 'memory') {
      const assert = require('node:assert/strict');
      const [sample] = report.results;
      assert.ok(sample.cold.originGets > 0 && sample.warm.cacheGets > 0);
      assert.equal(sample.warm.originGets, 0);
      for (const mode of ['cold','warm']) {
        for (const [key, ids] of Object.entries({'':[], Single:[1], Range:[0,1], History:[3], Full:[0,1,2]})) {
          const reads = sample[mode+key].payloads;
          // Allow future binary read-through caching on repeat visits.
          assert.ok(reads.every(i => ids.includes(i)));
          if (mode === 'cold' && key === 'Single') assert.deepEqual(reads, ids);
        }
      }
    } else if (report.results.length !== 2 ||
        report.results.some(r => !r.cold.originBytes || !r.warm.cacheGets || r.warm.originGets || r.eager.originGets))
      throw new Error('Replica assertions failed');
  } finally { link?.close(); loopback?.close(); await browser.close(); }
})().catch(e => {console.error(e); process.exitCode = 1;});
