// Read-only navigation against the auto-login reviewer demo.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const origin = 'http://127.0.0.1:' + (process.env.SIMMIS_DESKTOP_PORT || '47295');
(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  try {
    const page = await browser.newPage({viewport: {width: 1400, height: 900}});
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    page.setDefaultTimeout(15000);
    await page.goto(origin + '/?workspace=accounting');
    const book = page.locator('.accounting-view');
    const button = name => book.getByRole('button', {name, exact:true}).first();
    const shown = text => book.getByText(text, {exact:true}).first().waitFor();
    const entries = count => page.waitForFunction(
      n => document.querySelectorAll('.accounting-view section').length === n, count);
    await shown('Income statement · CAD');
    await shown('1160.50');
    await shown('430.00');
    await button('Trial balance').click();
    await shown('6160.50');
    assert.equal(await book.getByText('6250.00', {exact:true}).count(), 2);
    await button('Journal').click();
    await entries(5);
    await book.getByLabel('From', {exact:true}).fill('2026-12-07');
    await entries(3);
    await button('Choose From').click();
    await button('Previous month').click();
    await shown('November 2026');
    await button('Next month').click();
    await button('2026-12-09').click();
    await entries(2);
    await button('Choose From').click();
    await button('2026-12-07').click();
    await entries(3);
    await book.getByLabel('Through', {exact:true}).fill('2026-12-07');
    await entries(1);
    await shown('2026-12-07 · Software subscription');
    assert.ok(!(await book.innerText()).includes(':tag '));
    await button('Assets:Bank').click();
    await shown('4910.50');
    await button('Journal').click();
    await entries(1);
    await book.getByLabel('Recorded by', {exact:true}).fill('2025-01-01');
    await shown('No entries in this period.');
    await button('Choose Recorded by').click();
    await button('Clear').click();
    await entries(1);
    await button('Choose Through').click();
    await button('2026-12-06').click();
    await shown('From must be on or before Through.');
    await button('Reset dates').click();
    await entries(5);
    await button('Accounts').click();
    await entries(0);
    await book.getByRole('button', {name:'Assets:Bank', exact:true}).waitFor();
    await button('Assets:Bank').click();
    await shown('6160.50');
    await shown('430.00');
    assert.deepEqual(errors, []);
    console.log('Room accounting navigation passed');
  } finally {
    await browser.close();
  }
})().catch(error => {console.error(error); process.exitCode = 1;});
