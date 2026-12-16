// No server. Route a synthetic origin locally for browser IndexedDB.
const {chromium} = require('playwright-core');
const path = require('node:path');
(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless:true});
  try {
    const page = await browser.newPage();
    page.on('pageerror', err => console.error(err.message));
    await page.route('**/*', r => {
      const url = new URL(r.request().url());
      if (url.origin !== 'https://replica.invalid') return r.abort();
      if (url.pathname === '/') return r.fulfill({contentType:'text/html',body:'<script src="/out/test.js"></script>'});
      if (!url.pathname.startsWith('/out/')) return r.abort();
      return r.fulfill({path:path.join(process.argv[2],url.pathname)});
    });
    await page.addInitScript(() => {
      const results = [];
      let sample, start, row;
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
        start = performance.now();
      };
      window.endRead = () => { row.ms = +(performance.now()-start).toFixed(2); row = null; };
      const get = IDBObjectStore.prototype.get;
      IDBObjectStore.prototype.get = function(...args) {
        const req = get.apply(this,args);
        if (row && this.transaction.db.name.startsWith('origin-')) {
          const target = row;
          target.originGets++;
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
    await page.goto('https://replica.invalid');
    await page.waitForFunction(() => window.report, null, {timeout:120000});
    const report = await page.evaluate(() => window.report);
    console.log(JSON.stringify(report));
    if (report.error || report.results.length !== 2 ||
        report.results.some(r => !r.cold.originBytes || !r.warm.cacheGets || r.warm.originGets || r.eager.originGets))
      throw new Error('Replica assertions failed');
  } finally { await browser.close(); }
})().catch(e => {console.error(e); process.exitCode = 1;});
