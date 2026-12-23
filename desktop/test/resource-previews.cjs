// Read-only rehearsal against the fictional Research studio and CRM fixture.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const {company} = require('./company.cjs');
const url = 'http://127.0.0.1:' + (process.env.SIMMIS_DESKTOP_PORT || '47295') + '/?workspace=';
(async () => {
  const {STUDIO} = await company();
  const browser = await chromium.launch({executablePath:process.env.CHROME_BIN});
  try {
    const p = await browser.newPage({viewport:{width:1180,height:780}});
    p.setDefaultTimeout(8000);
    const errors = [], reads = [];
    p.on('pageerror', e => errors.push(e.message));
    p.on('request', r => {
      if (r.url().endsWith('/command')) errors.push('Unexpected command');
      if (r.url().endsWith('/preview')) reads.push(r.postData());
    });
    const tip = p.locator('#resource-preview');
    const hide = async () => {
      await p.keyboard.press('Escape');
      await tip.waitFor({state:'hidden'});
    };
    const peek = async (el, pattern) => {
      await el.scrollIntoViewIfNeeded();
      await p.waitForTimeout(250);
      await p.mouse.move(1,1);
      await el.hover();
      await tip.filter({hasText:pattern}).waitFor();
      const column = await el.evaluate(n=>n.closest('[data-preview-rail]')?.getBoundingClientRect().right);
      if (column) {
        const box = await tip.boundingBox();
        assert.ok(box.x >= column && box.x+box.width <= 1180 && box.y+box.height <= 780);
      }
      await hide();
    };
    await p.goto(url+'room.'+STUDIO);
    await p.locator('.message-avatar').first().waitFor();
    await peek(p.locator('.nav-status'),/127\.0\.0\.1.*Last sync/s);
    await peek(p.locator('.nav-item[href="?workspace=room.'+STUDIO+'"]'),/Default/);
    await peek(p.locator('.nav-item[href="?workspace=memory.'+STUDIO+'"]'),/Memory in/);
    await peek(p.locator('.message-avatar[data-peek*="@mira"]').last(),/researcher/);
    assert.equal(reads.length,0);
    await peek(p.locator('.thread-summary').last(),/weather/i);
    assert.equal(reads.length,1);
    await p.goto(url+'memory.'+STUDIO);
    await peek(p.locator('.file-browser [data-file^="Entities/"]').first(),/Elena Example.*Status/s);
    await peek(p.locator('.file-browser [data-file="Research/Next-test.md"]'),/Outreach pilot/);
    // Moving within a wide file row should not trigger a read. Once the
    // pointer settles, the next row must remain directly clickable.
    const first = p.locator('.file-browser [data-file="Research/Next-test.md"]');
    const next = p.locator('.file-browser [data-file="Research/Outreach.md"]');
    await p.mouse.move(1,1);
    const start = await first.boundingBox();
    const n = reads.length;
    for (let i=1; i<=5; i++) {
      await p.mouse.move(start.x+i*start.width/6, start.y+start.height/2);
      await p.waitForTimeout(120);
    }
    assert.equal(reads.length,n);
    await tip.filter({hasText:/Next test/}).waitFor();
    await tip.hover();
    await p.waitForTimeout(220);
    assert.ok(await tip.isVisible());
    await next.hover();
    assert.ok(await tip.isHidden());
    await next.click();
    await p.locator('.document-title').filter({hasText:'Outreach pilot'}).waitFor();
    await p.goto(url+'memory.'+STUDIO+'!!Research%2FNext-test.md');
    const link = p.locator('.wiki-link').first();
    await link.waitFor();
    const before = reads.length;
    await link.hover();
    await p.mouse.move(1,1);
    await p.waitForTimeout(450);
    assert.equal(reads.length,before);
    // Simulate an obsolete attachment generation without touching room state.
    await p.route('**/preview', route => route.continue({
      postData:route.request().postData().replace(/:generation \d+/, ':generation 999999')
    }), {times:1});
    await peek(link,/Preview unavailable/);
    // The first read is held until the next target has its own visible hint.
    let release;
    const held = new Promise(resolve=>{ release=resolve; });
    await p.route('**/preview', async route=>{
      await held;
      await route.fulfill({contentType:'application/edn', body:'{:title "Late response"}'});
    }, {times:1});
    const pending = p.waitForRequest('**/preview');
    await p.mouse.move(1,1);
    await link.hover();
    await pending;
    await p.locator('.nav-status').hover();
    await tip.filter({hasText:/Desktop server/}).waitFor();
    release();
    await p.waitForTimeout(180);
    assert.match(await tip.innerText(),/Desktop server/);
    await hide();
    await p.keyboard.press('Tab');
    await link.focus();
    await tip.filter({hasText:/Outreach pilot.*Referral/s}).waitFor();
    assert.equal(await tip.locator('button,a').count(),0);
    await hide();
    assert.ok(await link.evaluate(n=>n===document.activeElement));
    assert.ok(p.url().includes('Next-test.md'));
    await link.click();
    await p.locator('.document-title').filter({hasText:'Outreach pilot'}).waitFor();
    assert.deepEqual(errors,[]);
    console.log('Passed navigation, server, avatar, thread, entity, file, wiki, dwell, keyboard and click');
  } finally { await browser.close(); }
})().catch(e=>{console.error(e); process.exitCode=1;});
