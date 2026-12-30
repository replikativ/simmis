// Read-only navigation against the automatically signed-in admin.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const {company} = require('./company.cjs');
const origin = 'http://127.0.0.1:' + (process.env.SIMMIS_DESKTOP_PORT || '47295');
(async () => {
  const {STUDIO} = await company();
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  try {
    const page = await browser.newPage({viewport: {width: 1400, height: 900}});
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    page.setDefaultTimeout(12000);
    const open = async workspace => {
      await page.goto(origin + '/?workspace=' + workspace);
      await page.getByText('Online', {exact:true}).waitFor();
    };
    const button = name => page.getByRole('button', {name, exact:true});
    await open('inbox');
    await page.getByText('Review proposals', {exact:true}).first().waitFor();
    for (const id of ['research', 'campaigns', 'intake', 'simulations'])
      assert.equal(await page.locator('a[href*="workspace=' + id + '"]').count(), 0);
    await open('feed');
    await page.getByText('Across rooms', {exact:true}).waitFor();
    await page.locator('.activity-view .briefing-row').first().or(page.getByText('No recent posts.')).waitFor();
    await open('room.'+STUDIO);
    await button('Open room calendar').click();
    await page.getByText('Recorded messages', {exact:true}).waitFor();
    const day = page.getByLabel('Calendar date (UTC)', {exact:true});
    const today = await day.inputValue();
    await button('Choose Calendar date (UTC)').click();
    await button('Previous month').click();
    await page.locator('.date-days button').first().click();
    await page.waitForFunction(d => document.querySelector('input[type=date]')?.value < d, today);
    await button('Today').click();
    await page.waitForFunction(d => document.querySelector('input[type=date]')?.value === d, today);
    await button('Previous period').click();
    await page.waitForFunction(d => document.querySelector('input[type=date]')?.value < d, today);
    await button('Today').click();
    await page.waitForFunction(d => document.querySelector('input[type=date]')?.value === d, today);
    for (const level of ['month','year','day']) {
      await page.getByLabel('Period', {exact:true}).selectOption(level);
      await page.waitForFunction(l => document.querySelector('select[aria-label=Period]')?.value === l, level);
    }
    await page.getByLabel('Timeline source').selectOption('runs');
    await button('Wiki batches').click();
    await button('All runs').waitFor();
    await button('Graph').click();
    await page.locator('.ancestry').waitFor();
    await button('Timeline').click();
    await page.getByText('Recorded messages', {exact:true}).waitFor();
    assert.deepEqual(errors, []);
    console.log('Inbox, Feed, Calendar, Graph, and wiki batches passed');
  } finally { await browser.close(); }
})();
