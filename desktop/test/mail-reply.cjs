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
    const stale = process.argv[3] === 'stale';
    await page.locator('.mail-row').filter({hasText:stale ? 'Schedule' : 'Later'}).click();
    const message = page.locator('.mail-letter').filter({hasText:'Private agenda'});
    const button = name => message.getByRole('button', {name, exact:true});
    const uncertain = process.argv[3] === 'uncertain';
    const delivery = stale || uncertain || process.argv[3] === 'delivery';
    await button(delivery ? 'Draft a private reply' : 'Try a private reply').click();
    const to = message.getByLabel('To', {exact:true});
    const text = message.getByRole('textbox', {name:'Reply', exact:true});
    assert.equal(await to.inputValue(), '');
    await to.fill('bob@example.invalid');
    await text.fill('First version');
    await button('Review reply').click();
    await message.getByText('To bob@example.invalid', {exact:true}).waitFor();
    await button('Edit reply').click();
    await text.waitFor();
    assert.equal(await text.inputValue(), 'First version');
    await to.fill('sam@example.invalid');
    await text.fill(delivery ? 'Final text' : 'Only a simulation');
    await button('Review reply').click();
    await message.getByText('To sam@example.invalid', {exact:true}).waitFor();
    if (delivery) {
      await button('Confirm Gmail send in terminal').click();
      if (uncertain) {
        await button('Try a private reply').waitFor();
        await message.getByRole('alert').filter({hasText:'Send unconfirmed'}).waitFor();
        assert.equal(await message.getByText(/Nothing was sent/).count(), 0);
        assert.deepEqual(errors, []);
        return;
      }
      if (stale) {
        await message.getByRole('alert').filter({hasText:'Could not confirm this is the latest message'}).waitFor();
        await button('Edit reply').waitFor();
        assert.equal(await page.getByText('Thursday instead').count(), 0);
        assert.deepEqual(errors, []);
        return;
      }
      await message.getByText('Accepted by the mail provider. Delivery is unconfirmed.', {exact:true}).waitFor();
      await button('Draft a private reply').waitFor();
      assert.equal(await message.getByText('Final text').count(), 0);
      assert.deepEqual(errors, []);
      return;
    }
    await button('Simulate reply').click();
    await message.getByText('Simulated outbox · Nothing was sent', {exact:true}).waitFor();
    assert.equal(await button('Simulate reply').count(), 0);
    assert.equal(await page.evaluate(() => [localStorage, sessionStorage].some(
      storage => JSON.stringify(storage).includes('Only a simulation'))), false);
    await button('Clear simulation').click();
    await button('Try a private reply').waitFor();
    assert.equal(await page.getByText('Only a simulation').count(), 0);
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(error => { console.error(error); process.exitCode = 1; });
