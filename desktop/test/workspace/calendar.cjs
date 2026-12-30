const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  try {
    const page = await browser.newPage({timezoneId:'America/Vancouver', viewport:{width:1280, height:900}});
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    page.setDefaultTimeout(20000);
    const [port, day, room, target] = process.argv.slice(2);
    await page.goto('http://127.0.0.1:' + Number(port));
    await page.locator('#login-email').fill('ada@example.invalid');
    await page.locator('#login-password').fill('correct horse');
    await page.locator('#login-password').press('Enter');
    const button = name => page.getByRole('button', {name, exact:true});
    const download = async label => {
      const [file] = await Promise.all([page.waitForEvent('download'), button(label).click()]);
      assert.equal(file.suggestedFilename(), 'simmis.ics');
      const raw = await require('node:fs/promises').readFile(await file.path(), 'utf8');
      assert.ok(raw.startsWith('BEGIN:VCALENDAR\r\nVERSION:2.0\r\n'));
      assert.ok(raw.endsWith('END:VCALENDAR\r\n'));
      assert.ok(raw.split('\r\n').every(l => Buffer.byteLength(l) <= 75));
      assert.doesNotMatch(raw, /@|Private appointment|METHOD:|^ATTENDEE:|^ORGANIZER:|\uFFFD/m);
      return raw.replace(/\r\n /g, '');
    };
    if (target === 'private') {
      const settings = async () => {
        await page.getByRole('link', {name:'My assistants', exact:true}).click();
        await button('Room settings').first().click();
      };
      await settings();
      const card = page.locator('.memory-links').filter({hasText:'Personal calendar · ada@example.invalid'});
      await card.getByLabel('Confirm your Simmis password').fill('correct horse');
      await card.getByRole('button', {name:'Show my calendar'}).click();
      await button('Stop personal calendar').waitFor();
      await page.getByRole('link', {name:'Timelines', exact:true}).click();
      const agenda = page.locator('.calendar-agenda');
      await agenda.getByText('Personal appointment', {exact:true}).waitFor();
      await agenda.getByRole('heading', {name:'Calendar events'}).waitFor();
      assert.match(await download('Download events (.ics)'), /SUMMARY:Personal appointment/);
      await agenda.getByRole('button', {name:'My assistants', exact:true}).click();
      await page.getByLabel('Timeline source').waitFor();
      assert.equal(await page.getByLabel('History room').inputValue(), room);
      await agenda.getByText('Personal appointment', {exact:true}).waitFor();
      await settings();
      await button('Stop personal calendar').click();
      await button('Show my calendar').waitFor();
      assert.deepEqual(errors, []);
      return;
    }
    const design = page.locator('.memory-links').filter({has:page.getByRole('heading', {name:'Team calendar · Design team'})});
    const share = design.getByRole('button', {name:'Share calendar in Timelines'});
    const settings = async () => {
      await page.getByRole('link', {name:'Operations', exact:true}).click();
      await button('Room settings').first().click();
    };
    if (target === 'review') {
      await settings();
      await page.getByRole('heading', {name:'Team calendar · Support'}).waitFor();
      await share.click();
      await button('Stop sharing calendar').waitFor();
    }
    await page.getByRole('link', {name:'Timelines', exact:true}).click();
    const rooms = page.getByLabel('History room', {exact:true});
    const calendar = page.locator('.room-calendar');
    const date = page.getByLabel('Calendar date (UTC)', {exact:true});
    assert.equal(await rooms.inputValue(), 'all');
    let planningUID;
    if (target !== 'review') {
      await date.fill(day);
      const agenda = calendar.locator('.calendar-agenda');
      await agenda.getByText('Planning', {exact:true}).waitFor();
      const single = await download('Download Planning (.ics)');
      assert.equal(single.match(/BEGIN:VEVENT/g).length, 1);
      assert.match(single, /DTSTART:20260402T063000Z\r\nDTEND:20260402T073000Z\r\nSUMMARY:Planning/);
      planningUID = single.match(/UID:[a-f0-9-]{36}/)[0];
      await page.locator('.calendar-filter summary').click();
      const operations = page.getByRole('checkbox', {name:'Operations', exact:true});
      await agenda.locator('.calendar-sources').getByText('Operations · On call', {exact:true}).waitFor();
      await operations.uncheck();
      await agenda.waitFor({state:'detached'});
      await operations.check();
      await agenda.getByRole('button', {name:'Operations', exact:true}).first().click();
      await page.getByLabel('Timeline source').waitFor();
      assert.equal(await rooms.inputValue(), room);
      assert.equal(await date.inputValue(), day);
      await page.getByRole('link', {name:'Timelines', exact:true}).click();
      await page.locator('.calendar-filter').waitFor();
      assert.equal(await rooms.inputValue(), 'all');
    }
    const period = page.getByLabel('Period', {exact:true});
    assert.equal(await period.inputValue(), 'week');
    await rooms.selectOption(room);
    await page.getByLabel('Timeline source').waitFor();
    assert.equal(await period.inputValue(), 'week');
    await date.fill(day);
    if (target === 'review') {
      await calendar.getByText('Design', {exact:true}).waitFor();
      await calendar.locator('.calendar-sources').getByText('Design team', {exact:true}).waitFor();
      assert.equal(await calendar.locator('.calendar-sources').getByText('Support').count(), 0);
      await settings();
      await button('Stop sharing calendar').click();
      await share.waitFor();
      assert.deepEqual(errors, []);
      return;
    }
    await calendar.getByText('Planning', {exact:true}).waitFor();
    await calendar.getByText('Busy', {exact:true}).waitFor();
    assert.equal(await page.getByText('Private appointment').count(), 0);
    const grid = calendar.getByRole('group', {name:'Calendar in UTC'});
    const cell = date => grid.getByRole('button', {name:new RegExp('^' + date)});
    const agenda = calendar.locator('.calendar-agenda');
    await agenda.getByText('06:30 – 07:30 UTC', {exact:true}).waitFor();
    await agenda.getByText(/Your time .*1 Apr.*23:30.*2 Apr.*00:30/).waitFor();
    assert.equal(await agenda.locator('small').filter({hasText:'Your time'}).count(), 1);
    await period.selectOption('week');
    await cell('2026-03-30').waitFor();
    assert.equal(await grid.getByRole('button').count(), 7);
    assert.equal(await cell(day).getAttribute('aria-pressed'), 'true');
    assert.equal(await cell('2026-04-05').getAttribute('aria-pressed'), 'false');
    assert.equal(await cell(day).locator('.calendar-preview').innerText(), 'Planning');
    await agenda.getByText(/All day .*through Sat, 4 Apr 2026/).waitFor();
    assert.equal(await agenda.getByText('Team retreat').count(), 1);
    assert.match(await cell('2026-04-04').textContent(), /Team retreat/);
    assert.match(await cell('2026-04-05').getAttribute('aria-label'), /0 listed/);
    const week = await download('Download events (.ics)');
    assert.ok(week.includes(planningUID));
    assert.equal(week.match(/BEGIN:VEVENT/g).length, 4);
    assert.match(week, /DTSTART;VALUE=DATE:20260403\r\nDTEND;VALUE=DATE:20260405\r\nSUMMARY:Team retreat/);
    assert.ok(week.includes('SUMMARY:Busy\r\n'));
    assert.ok(week.includes('SUMMARY:Budget\\, costs\\; path\\\\review\\nATTENDEE:sample ' + '🇨🇦雪'.repeat(15)));
    await button('Next period').click();
    await cell('2026-04-06').waitFor();
    await agenda.getByText('No events in this period.').waitFor();
    await button('Previous period').click();
    await cell(day).waitFor();
    await period.selectOption('year');
    await agenda.getByRole('status').filter({hasText:'Only part'}).waitFor();
    const partial = await download('Download listed events (.ics)');
    const uids = text => new Set(text.match(/UID:[a-f0-9-]{36}/g));
    const milestone = await download('Download Milestone (.ics)');
    assert.match(milestone, /DTSTART:20260421T063000Z\r\nDTEND:20260421T063001Z/);
    assert.deepEqual(uids(partial), new Set([...uids(week), ...uids(milestone)]));
    assert.equal(uids(partial).size, await agenda.locator('.agenda-event').count());
    await period.selectOption('month');
    await cell('2026-03-31').waitFor();
    await button('Next period').click();
    await cell(day).click();
    await agenda.getByText('Planning', {exact:true}).waitFor();
    await period.selectOption('month');
    await cell('2026-04-30').waitFor();
    assert.equal(await grid.getByRole('button').count(), 30);
    await page.setViewportSize({width:390, height:844});
    assert.ok(await calendar.evaluate(el => el.scrollWidth <= el.clientWidth && el.getBoundingClientRect().right <= innerWidth));
    await cell(day).click();
    await grid.waitFor({state:'detached'});
    assert.equal(await period.inputValue(), 'day');
    await agenda.getByText('Busy', {exact:true}).waitFor();
    assert.equal(await calendar.getByText('Private appointment').count(), 0);
    await rooms.selectOption(target);
    await agenda.waitFor({state:'detached'});
    await period.selectOption('week');
    await grid.waitFor();
    assert.equal(await grid.getByRole('button').count(), 7);
    await button('Previous period').click();
    await grid.locator('[aria-current=date]').waitFor({state:'detached'});
    await button('Today').click();
    const today = grid.locator('[aria-current=date][aria-pressed=true]');
    await today.waitFor();
    assert.deepEqual(await today.locator('.calendar-activity span').evaluateAll(items => items.map(item => item.title)),
      ['Journal', 'Scheduled check', 'Messages on this page']);
    assert.ok(await today.evaluate(el => el.scrollWidth <= el.clientWidth));
    assert.equal(await period.inputValue(), 'week');
    assert.equal(await agenda.count(), 0);
    assert.equal(await calendar.getByText('Planning').count(), 0);
    await page.setViewportSize({width:1280, height:900});
    await page.getByRole('link', {name:'Operations', exact:true}).click();
    await button('Open room calendar').click();
    await calendar.getByText('Recorded messages', {exact:true}).waitFor();
    assert.equal(await rooms.inputValue(), room);
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(error => { console.error(error); process.exitCode = 1; });
