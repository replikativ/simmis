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
    const button = name => page.getByRole('button', {name, exact:true});
    await button('Settings').click();
    await page.getByText(/up to 120 messages.*mailbox history/).waitFor();
    await button('Refresh from Gmail').click();
    await page.getByText('Messages copied: 0', {exact:true}).waitFor();
    await button('End Google access in Simmis').waitFor();
    assert.equal(await page.getByText(/private plaintext file/).count(), 1);
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(error => { console.error(error); process.exitCode = 1; });
