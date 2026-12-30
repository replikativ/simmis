const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  try {
    const page = await browser.newPage();
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    page.setDefaultTimeout(15000);
    const button = name => page.getByRole('button', {name, exact:true});
    await page.goto('http://127.0.0.1:' + Number(process.argv[2]));
    await page.locator('#login-email').fill('ada@example.invalid');
    await page.locator('#login-password').fill('correct horse');
    await page.locator('#login-password').press('Enter');
    await button('Settings').click();
    await button('Refresh private mirror').click();
    await button('Operations / Plans / meeting.txt').click();
    await page.locator('pre').filter({hasText:/^two$/}).waitFor();
    await button('Preview import').click();
    await page.getByText(/1 skipped/).waitFor();
    await button('Review and copy to draft').click();
    await button('Open import draft').click();
    await button('Propose').waitFor();
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(error => { console.error(error); process.exitCode = 1; });
