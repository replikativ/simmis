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
    const local = page.getByLabel('Team message', {exact:true});
    const shot = async name => { if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS + '/' + name + '.png'}); };
    const settings = page.locator('.telegram-settings');
    const group = page.locator('.conversation-heading summary').filter({hasText:'Telegram · Founders group'});
    const token = '3377:fixture_only_123456';
    const steps = {
      async slack() {
        await button('Room settings').first().click();
        await button('Connect Slack').click();
        await button('Attach channel').click();
        await visible('Ready on Friday');
        await local.waitFor();
        assert.equal(await page.locator('.external-message .message-actions').count(), 0);
      },
      async connect() {
        await button('Room settings').first().click();
        await page.getByLabel('Telegram bot token').fill(token);
        await shot('telegram-settings');
        await button('Connect Telegram').click();
        await page.getByText('Connect this room with “Founders group”?').waitFor();
        await shot('telegram-connect');
        await button('Connect').click();
        await group.waitFor();
        await local.waitFor();
      },
      async me() {
        const mine = page.locator('.external-message').filter({hasText:'It is me'});
        await group.getByText('Which one are you?').waitFor();
        await shot('telegram-me');
        page.once('dialog', dialog => dialog.accept());
        await mine.getByRole('button', {name:'This is me', exact:true}).click();
        await button('This is me').first().waitFor({state:'detached'});
        assert.equal(await group.getByText('Which one are you?').count(), 0);
      },
      async allow() {
        const asked = page.locator('[data-message]').filter({hasText:'And me?'});
        await asked.getByText('Kim wanted to ask @var, but only you can.').waitFor();
        await asked.scrollIntoViewIfNeeded();
        await shot('telegram-allow');
        page.once('dialog', dialog => dialog.accept());
        await asked.getByRole('button', {name:'Allow everyone in the room', exact:true}).click();
        await button('Allow everyone in the room').waitFor({state:'detached'});
      },
      async mirror() {
        await visible('Hi from outside');
        assert.equal(await button('This is me').count(), 0);
        assert.equal(await page.locator('.external-message').filter({hasText:'Hi from outside'}).count(), 1);
        await page.locator('[data-message] .external-origin').first().waitFor();
        await page.locator('[data-message]').filter({hasText:'please book the room'}).locator('audio').first().waitFor();
        await page.locator('[data-message]').filter({hasText:'The red door'}).locator('img').waitFor();
        await page.locator('[data-message]').filter({hasText:'please book the room'}).first().scrollIntoViewIfNeeded();
        await shot('telegram-files');
        await local.fill('From the browser');
        await button('Post message').click();
        await page.getByRole('paragraph').filter({hasText:/^From the browser$/}).waitFor();
        await group.click();
        await page.getByText(/Your Telegram account is linked/).waitFor();
        await shot('telegram-mirror');
        await group.click();
      },
      async history() {
        const search = page.getByLabel('Search messages from Telegram');
        const kept = page.getByLabel('Messages from Telegram', {exact:true});
        await visible('Note 11-19');
        await group.click();
        await button('Older messages from Telegram').click();
        await kept.getByText('Plan A, revised', {exact:true}).waitFor();
        assert.equal(await local.count(), 0);
        await search.fill('plan a');
        await search.press('Enter');
        await page.getByText('1 found for “plan a”.').waitFor();
        await shot('telegram-history');
        await button('Show in conversation').click();
        await kept.getByText('Agreed, from Lee', {exact:true}).waitFor();
        await button('Back to the room').click();
        await local.waitFor();
        await button('Room settings').first().click();
        page.once('dialog', dialog => dialog.dismiss());
        await button('Disconnect and erase').click();
        page.once('dialog', dialog => dialog.accept());
        await button('Disconnect Telegram').click();
        await settings.getByText(/Enter its token/).waitFor();
        await shot('telegram-paused');
        await page.getByLabel('Telegram bot token').fill(token);
        await button('Reconnect').click();
        await group.waitFor();
        await button('Room settings').first().click();
        await settings.getByText(/Connected/).waitFor();
        // An open page says when the server has a newer program, and reloads only when asked
        const updated = page.getByText(/^Simmis was updated/);
        assert.equal(await updated.count(), 0);
        await page.route(url => url.pathname === '/', async route => {
          const reply = await route.fetch();
          await route.fulfill({response:reply, body:(await reply.text()).replace(/(simmis-build" content=")[^"]*/, '$1older')});
        }, {times:1});
        await page.reload();
        await updated.waitFor();
        await button('Reload').click();
        await settings.getByText(/Connected/).waitFor();
        assert.equal(await updated.count(), 0);
      }
    };
    await steps[process.argv[3]]();
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(error => {console.error(error); process.exitCode = 1;});
