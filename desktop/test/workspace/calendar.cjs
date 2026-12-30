const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  try {
    const page = await browser.newPage();
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    page.setDefaultTimeout(15000);
    const [port, day, room, mode] = process.argv.slice(2);
    await page.goto('http://127.0.0.1:' + Number(port));
    await page.locator('#login-email').fill('ada@example.invalid');
    await page.locator('#login-password').fill('correct horse');
    await page.locator('#login-password').press('Enter');
    const button = name => page.getByRole('button', {name, exact:true});
    const settings = async () => {
      await page.getByRole('link', {name:'Operations', exact:true}).click();
      await button('Room settings').first().click();
    };
    if (mode === 'review') {
      await settings();
      await button('Share calendar in Timelines').click();
      await button('Stop sharing calendar').waitFor();
    }
    await page.getByRole('link', {name:'Timelines', exact:true}).click();
    await page.getByLabel('History room', {exact:true}).selectOption(room);
    await page.getByLabel('Calendar date (UTC)', {exact:true}).fill(day);
    const calendar = page.locator('.room-calendar');
    if (mode === 'review') {
      await calendar.getByText('Design', {exact:true}).waitFor();
      await settings();
      await button('Stop sharing calendar').click();
      await button('Share calendar in Timelines').waitFor();
      assert.deepEqual(errors, []);
      return;
    }
    await calendar.getByText('Planning', {exact:true}).waitFor();
    await calendar.getByText('Busy', {exact:true}).waitFor();
    assert.equal(await page.getByText('Private appointment').count(), 0);
    await page.getByLabel('Period', {exact:true}).selectOption('month');
    await calendar.getByRole('button', {name:day + ', 2 listed events', exact:true}).click();
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(error => { console.error(error); process.exitCode = 1; });
