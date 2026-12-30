// Read-only navigation in a populated studio. No messages or model calls.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const {company} = require('./company.cjs');
const origin = 'http://127.0.0.1:' + (process.env.SIMMIS_DESKTOP_PORT || '47295');
(async () => {
  const {STUDIO} = await company();
  const browser = await chromium.launch({executablePath:process.env.CHROME_BIN});
  try {
    const page = await browser.newPage({viewport:{width:1440, height:760}});
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    page.on('request', r => { if (r.url().endsWith('/command')) errors.push('Unexpected command'); });
    page.setDefaultTimeout(12000);
    await page.goto(origin + '/?workspace=room.'+STUDIO);
    const room = page.locator('section.column').first();
    const log = room.locator('.conversation-scroll');
    const input = room.getByLabel('Team message');
    await input.fill('Room draft');
    const link = log.locator('.thread-summary').first();
    await link.scrollIntoViewIfNeeded();
    await log.evaluate(box => {
      window.originalBox = box;
      const rect = box.getBoundingClientRect();
      const target = box.querySelector('.thread-summary').getBoundingClientRect();
      box.scrollTop += target.top - rect.top - rect.height/2;
    });
    const frame = () => page.evaluate(() => new Promise(done =>
      requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(() => done())))));
    await frame();
    const anchor = await log.evaluate(box => {
      const top = box.getBoundingClientRect().top;
      const row = [...box.querySelectorAll('.message-row')].find(r=>r.getBoundingClientRect().bottom>top);
      return {id:row.dataset.message, y:row.getBoundingClientRect().top-top, scroll:box.scrollTop};
    });
    await link.click();
    const side = page.locator('section.column').nth(1);
    await side.locator('.thread-root').waitFor();
    await side.getByLabel('Team message').fill('Thread draft');
    await frame();
    assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value), 'Room draft');
    assert.equal(await side.getByLabel('Team message').evaluate(n=>n.closest('simmis-message-box').value), 'Thread draft');
    const delta = await log.evaluate((box, {id,y}) => {
      if (box !== window.originalBox) throw new Error('Replaced room DOM');
      return box.querySelector('[data-message="'+id+'"]').getBoundingClientRect().top-box.getBoundingClientRect().top-y;
    }, anchor);
    console.log('Scroll position', anchor.scroll, 'anchor shift', delta);
    assert.ok(anchor.scroll < -12 && Math.abs(delta)<2);
    await link.click();
    assert.equal(await page.locator('section.column').count(),2);
    assert.equal(await side.getByLabel('Team message').evaluate(n=>n.closest('simmis-message-box').value), 'Thread draft');
    await side.getByRole('button',{name:/^Close Thread/}).click();
    await side.waitFor({state:'detached'});
    await frame();
    assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'Room draft');
    assert.deepEqual(errors, []);
    console.log('Side thread, independent drafts, stable transcript and close passed');
  } finally { await browser.close(); }
})().catch(e => {console.error(e);process.exitCode=1;});
