// An isolated host supplies synthetic channel updates and an approved attachment.
const assert = require('node:assert/strict');
const {chromium} = require('playwright-core');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
  const errors = [];
  try {
    const page = await browser.newPage();
    const origin = 'http://127.0.0.1:' + Number(process.argv[2]);
    page.setDefaultTimeout(20000);
    page.on('pageerror', e => errors.push(e.message));
    await page.route('**/*', route => {
      if (new URL(route.request().url()).origin === origin) return route.continue();
      errors.push('Unexpected external request');
      return route.abort();
    });
    await page.goto(origin);
    await page.locator('#login-email').fill('ada@example.invalid');
    await page.locator('#login-password').fill('correct horse');
    await page.locator('#login-password').press('Enter');
    await page.getByRole('link', {name:'Founders', exact:true}).click();
    const button = name => page.getByRole('button', {name, exact:true});
    const visible = text => page.getByText(text, {exact:true}).waitFor();
    const modes = page.getByLabel('Display in this room');
    const field = page.getByLabel('Telegram message', {exact:true});
    const local = page.getByLabel('Team message', {exact:true});
    if (process.argv[3] === 'slack') {
      await button('Room settings').first().click();
      await button('Connect Slack').click();
      await button('Attach channel').waitFor();
      assert.equal(await modes.inputValue(), 'separate');
      await modes.selectOption('mirror');
      await button('Attach channel').click();
      await visible('Ready on Friday');
      assert.equal(await button('Reply in Slack').count(), 0);
      assert.equal(await local.count(), 0);
      await button('Internal chat').click();
      await local.waitFor();
      assert.equal(await page.locator('.external-message').count(), 0);
      assert.deepEqual(errors, []);
      return;
    }
    if (process.argv[3] === 'history') {
      const kept = page.getByLabel('Kept messages', {exact:true});
      await visible('Note 11-19');
      await button('Earlier messages').click();
      await kept.getByText('Plan A, revised', {exact:true}).waitFor();
      assert.equal(await field.count(), 0);
      assert.equal(await page.getByLabel('Group messages', {exact:true}).isVisible(), false);
      assert.equal(await button('Earlier messages').count(), 0);
      await button('Later messages').click();
      await field.waitFor();
      await page.getByLabel('Search this group').fill('plan a');
      await page.getByLabel('Search this group').press('Enter');
      await page.getByText('1 found for “plan a”.').waitFor();
      if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/history.png'});
      await button('Show in conversation').click();
      await kept.getByText('Agreed, from Lee', {exact:true}).waitFor();
      await button('Latest messages').click();
      await field.waitFor();
      assert.equal(await kept.count(), 0);
      await button('Internal chat').click();
      await button('Room settings').first().click();
      const settings = page.locator('.telegram-settings');
      await settings.getByText(/The history is kept/).waitFor();
      page.once('dialog', dialog => dialog.dismiss());
      await button('Erase history').click();
      if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/history-settings.png'});
      page.once('dialog', dialog => dialog.accept());
      await button('Disconnect Telegram').click();
      await settings.getByText(/Enter its token/).waitFor();
      await page.getByLabel('Telegram bot token').fill('3377:fixture_only_123456');
      await button('Reconnect').click();
      await field.waitFor();
      if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/history-live.png'});
      assert.deepEqual(errors, []);
      return;
    }
    if (process.argv[3] === 'ask') {
      const ask = page.locator('.telegram-ask');
      await ask.locator('summary').click();
      await ask.getByText('Your Telegram account is linked.').waitFor();
      await ask.getByText(/uncertain whether the answers/).waitFor();
      if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/ask.png'});
      await button('I checked Telegram').click();
      await ask.getByText(/uncertain whether the answers/).waitFor({state:'detached'});
      await button('Unlink').click();
      await button('Link my Telegram account').click();
      await ask.getByText(/^\/link@FoundersBot [a-z0-9]{10}$/).waitFor();
      const agent = page.getByLabel('Agent that answers in Telegram');
      const chosen = await agent.inputValue();
      await agent.selectOption('');
      await button('Link my Telegram account').waitFor({state:'detached'});
      page.once('dialog', dialog => dialog.accept());
      await agent.selectOption(chosen);
      await button('Link my Telegram account').waitFor();
      assert.deepEqual(errors, []);
      return;
    }
    if (process.argv[3] === 'mirror') {
      await button('Room settings').first().click();
      await page.getByLabel('Telegram retention').selectOption('1');
      await page.getByLabel('Allow local voice transcription').check();
      await page.getByLabel('Allow the local reply agent').check();
      await page.getByLabel('Telegram bot token').fill('3377:fixture_only_123456');
      page.once('dialog', dialog => dialog.accept());
      await button('Connect Telegram').click();
      await button('Attach group').waitFor();
      assert.equal(await modes.inputValue(), 'mirror');
      await button('Attach group').click();
      await visible('Coffee tomorrow?');
      await page.getByText(/Invite participants/).click();
      assert.match(await page.locator('code.telegram-command').innerText(), /^\/join@FoundersBot /);
      await page.getByText(/Invite participants/).click();
      await button('Reply in Telegram').click();
      await field.fill('Maybe');
      await button('Review Telegram message').click();
      await visible('Maybe');
      await button('Edit draft').click();
      await field.fill('Sure');
      await button('Review Telegram message').click();
      await visible('Sure');
      await button('Send to Telegram').click();
      await page.getByText(/Sent from Simmis/).waitFor();
      await button('Internal chat').click();
      await local.waitFor();
      assert.equal(await field.count(), 0);
      assert.equal(await page.locator('.external-message').count(), 0);
      await button('Room settings').first().click();
      await page.locator('.telegram-settings').getByText(/Connected by Ada/).waitFor();
      // An open page says when the server has a newer program, and reloads only when asked
      const updated = page.getByText(/^Simmis was updated/);
      assert.equal(await updated.count(), 0);
      await page.route(url => url.pathname === '/', async route => {
        const reply = await route.fetch();
        await route.fulfill({response:reply, body:(await reply.text()).replace(/(simmis-build" content=")[^"]*/, '$1older')});
      }, {times:1});
      await page.reload();
      await updated.waitFor();
      if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/telegram.png'});
      await button('Reload').click();
      await page.locator('.telegram-settings').getByText(/Connected by Ada/).waitFor();
      assert.equal(await updated.count(), 0);
      assert.deepEqual(errors, []);
      return;
    }
    if (process.argv[3] === 'pair') {
      page.once('dialog', dialog => dialog.accept());
      await button('Pair Telegram').click();
      assert.match(await page.locator('.telegram-command').innerText(), /^\/pair@FoundersBot /);
      await button('Cancel pairing').click();
      await button('Pair Telegram').waitFor();
      assert.deepEqual(errors, []);
      return;
    }
    if (process.argv[3] === 'live') {
      await visible('Wednesday');
      assert.equal(await field.count(), 0);
      assert.equal(await button('Reply in Telegram').count(), 0);
      await page.getByText('How to share', {exact:true}).click();
      await page.getByText(/Readers until .*Ada, Kim/).waitFor();
      assert.match(await page.locator('.telegram-command').innerText(), /^\/share@FoundersBot /);
      await button('Internal chat').click();
      await local.waitFor();
      assert.equal(await page.locator('.external-message').count(), 0);
      assert.deepEqual(errors, []);
      return;
    }
    if (process.argv[3] === 'attach') {
      assert.equal(await modes.inputValue(), 'separate');
      await modes.selectOption('interleaved');
      await button('Attach group').click();
      await visible('Meet on Tuesday?');
      await local.waitFor();
      assert.equal(await modes.inputValue(), 'interleaved');
      page.once('dialog', dialog => dialog.accept());
      await button('Detach').click();
      await modes.waitFor({state:'detached'});
      assert.equal(await page.locator('.external-message').count(), 0);
      assert.deepEqual(errors, []);
      return;
    }
    await field.waitFor();
    await visible('Meet on Wednesday?');
    assert.equal(await page.locator('.external-message a').count(), 0);
    assert.equal(await page.getByText('Internal only').count(), 0);
    await page.locator('.external-message').filter({hasText:'Meet on Wednesday?'}).first()
      .getByRole('button', {name:'Reply in Telegram'}).click();
    await field.fill('See you there');
    await button('Simulate send to Founders group').click();
    await visible('See you there');
    await button('Cancel reply').waitFor({state:'detached'});
    await button('Internal chat').click();
    await visible('Internal only');
    await local.fill('Keep this draft here');
    await button('Telegram · Founders group').click();
    await field.waitFor();
    assert.equal(await field.inputValue(), '');
    await modes.selectOption('separate');
    await local.waitFor();
    assert.equal(await local.inputValue(), 'Keep this draft here');
    assert.equal(await page.locator('.external-message').count(), 0);
    await button('Telegram · Founders group').click();
    await visible('See you there');
    assert.equal(await field.count(), 0);
    await modes.selectOption('interleaved');
    await local.waitFor();
    await visible('Meet on Wednesday?');
    await visible('Internal only');
    assert.equal(await field.count(), 0);
    await button('Post message').click();
    await visible('Keep this draft here');
    await modes.selectOption('mirror');
    await field.waitFor();
    assert.equal(await page.getByText('Keep this draft here').count(), 0);
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(error => {console.error(error); process.exitCode = 1;});
