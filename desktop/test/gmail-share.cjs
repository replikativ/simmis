const assert = require('node:assert/strict');
const {chromium} = require('playwright-core');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
  const errors = [];
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(20000);
    page.on('pageerror', e => errors.push(e.message));
    const origin = 'http://127.0.0.1:' + Number(process.argv[2]);
    await page.route('**/*', route => {
      if (new URL(route.request().url()).origin === origin) return route.continue();
      errors.push('Unexpected external request');
      return route.abort();
    });
    await page.goto(origin);
    await page.locator('#login-email').fill('ada@example.invalid');
    await page.locator('#login-password').fill('correct horse');
    await page.locator('#login-password').press('Enter');
    await page.getByRole('link', {name:'personal@example.invalid · INBOX', exact:true}).click();
    await page.locator('.mail-row').filter({hasText:'Later'}).click();
    const message = page.locator('.mail-letter').filter({hasText:'Private agenda'});
    const button = name => message.getByRole('button', {name, exact:true});
    await button('Preview this message for a room').click();
    const panel = page.locator('.mail-review');
    const share = panel.getByRole('button', {name:'Review sharing with this room'});
    await panel.getByRole('button', {name:'Team', exact:true}).click();
    await share.waitFor();
    const follow = panel.getByLabel('Follow room membership');
    await follow.check();
    await share.waitFor({state:'hidden'});
    await follow.uncheck();
    await share.click();
    await panel.getByText(/Shared in Conversations/).waitFor();
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(error => { console.error(error); process.exitCode = 1; });
