// Exercise the compiled desktop with a synthetic pending review. All writes
// are intercepted locally. The runtime tests exercise the actual journal.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const {company} = require('./company.cjs');
(async () => {
  const {STUDIO} = await company();
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(12000);
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    const id = '00000000-0000-4000-8000-000000000001';
    const suggestion = `{:run "${id}" :available? true :handle "@mira" :title "Vancouver weather" :label "Hourly · 6 checks" :provider "Open-Meteo" :url "https://api.open-meteo.com/"}`;
    const activation = '00000000-0000-4000-8000-000000000002';
    const result = '00000000-0000-4000-8000-000000000003';
    const writes = [];
    await page.route('**/command', async route => {
      writes.push(route.request().postData());
      await route.fulfill({contentType:'application/edn', body:'{:error :stale}'});
    });
    await page.route('**/observe', async route => {
      try {
        const response = await route.fetch();
        // Inject an offer at the message boundary, outside the recent Run list.
        const row = `{:id "${id}" :author "Mira" :text "Proposed" :schedule-ref {:run "${id}"}}`;
        const body = (await response.text()).replaceAll(':suggestions []', ':suggestions [' + suggestion + ']')
          .replaceAll(':state :enabled', ':state :stopped')
          .replaceAll(':activities [', `:activities [{:plan {:kind :wiki :id "${activation}" :state :enabled :follow {:agent "test"}} :progress :review} `)
          .replaceAll(':chat [', `:chat [${row} {:id "${result}" :author "Mira" :text "Wiki ready" :schedule-ref {:run "${result}" :activation "${activation}"}} `);
        await route.fulfill({response, body});
      } catch { await route.abort().catch(()=>{}); }
    });
    await page.goto('http://127.0.0.1:' + process.env.SIMMIS_DESKTOP_PORT);
    const button = name => page.getByRole('button',{name,exact:true});
    await page.getByRole('link',{name:'Research studio',exact:true}).first().click();
    const card = page.locator('.conversation-log .schedule').filter({hasText:'Hourly · 6 checks total'});
    await card.waitFor();
    assert.equal(await button('Review automation').count(),0);
    assert.deepEqual(writes,[]);
    await page.getByText('Source URL',{exact:true}).click();
    await page.getByText('https://api.open-meteo.com/',{exact:true}).waitFor();
    await Promise.all([
      page.waitForResponse(r => r.url().endsWith('/command')),
      button('Approve and start').click()
    ]);
    assert.equal(writes.length,1);
    assert.match(writes[0],/:op :set-monitor/);
    assert.match(writes[0],/:action "approve"/);
    assert.ok(writes[0].includes(':room "'+STUDIO+'"'));
    assert.ok(writes[0].includes(id));
    const wiki = page.locator('.conversation-log .schedule').filter({hasText:'Wiki ready'});
    await wiki.getByText('Awaiting review').waitFor();
    await Promise.all([
      page.waitForResponse(r => r.url().endsWith('/command')),
      wiki.getByRole('button',{name:'Pause'}).click()
    ]);
    assert.equal(writes.length,2);
    assert.match(writes[1],/:action "pause"/);
    assert.ok(writes[1].includes(activation));
    assert.deepEqual(errors,[]);
    console.log('Inline schedule, source review and decision payload passed');
  } finally { await browser.close(); }
})().catch(e=>{ console.error(e); process.exitCode=1; });
