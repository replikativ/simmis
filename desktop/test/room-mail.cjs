// Only the controlled-mail-through-one-room fixture can install this source.
const assert = require('node:assert/strict');
const {chromium} = require('playwright-core');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
  const errors = [];
  try {
    async function read(email, password) {
      const page = await browser.newPage();
      page.setDefaultTimeout(30000);
      page.on('pageerror', e => errors.push(e.message));
      await page.goto(`http://127.0.0.1:${Number(process.argv[2])}/`);
      await page.locator('#login-email').fill(email);
      await page.locator('#login-password').fill(password);
      await page.locator('#login-password').press('Enter');
      await page.getByRole('link', {name:'Sales', exact:true}).click();
      await page.getByRole('button', {name:'Conversations', exact:true}).click();
      const row = page.locator('.shared-mail .conversation-item');
      await row.filter({hasText:'Review'}).waitFor();
      assert.equal(await row.count(), 1);
      assert.equal(await page.getByText('Private agenda').count(), 0);
      await page.getByLabel('Team message', {exact:true}).fill('Unsent room note');
      await row.click();
      await page.getByText('Private agenda', {exact:true}).waitFor();
      assert.equal(await page.getByLabel('Team message').count(), 0);
      assert.equal(await page.getByText('Unrelated', {exact:true}).count(), 0);
      assert.equal(await page.locator('.mail-letter a').count(), 0);
      return page;
    }

    const member = await read('kim@example.invalid', 'second member');
    const owner = await read('ada@example.invalid', 'correct horse');
    async function discuss(page) {
      await page.getByRole('button', {name:'Discuss in Sales'}).click();
      const thread = page.locator('section.column').filter({has:page.locator('.thread-root')});
      await thread.getByText('Discussion of shared mail', {exact:true}).waitFor();
      await thread.getByRole('button', {name:'View shared mail'}).waitFor();
      assert.equal(await thread.getByText('Private agenda').count(), 0);
      return thread;
    }
    const replies = await discuss(member);
    await replies.getByLabel('Team message', {exact:true}).fill('Check with Finance');
    await replies.getByRole('button', {name:'Post in Sales'}).click();
    await replies.getByText('Check with Finance', {exact:true}).waitFor();
    const second = await discuss(owner);
    await second.getByText('Check with Finance', {exact:true}).waitFor();
    const remove = {name:'Remove from room', exact:true};
    assert.equal(await member.getByRole('button', remove).count(), 0);
    owner.once('dialog', dialog => dialog.accept());
    await owner.getByRole('button', remove).click();
    await member.getByText('This selection is unavailable.').waitFor();
    assert.equal(await member.getByText('Private agenda').count(), 0);
    await replies.getByText('Source unavailable').waitFor();
    assert.equal(await replies.getByRole('button', {name:'View shared mail'}).count(), 0);
    await replies.getByText('Check with Finance', {exact:true}).waitFor();
    await member.getByText('← All conversations').click();
    const room = member.locator('section.column').filter({has:member.locator('.conversation-list')});
    const draft = room.getByLabel('Team message', {exact:true});
    await draft.waitFor();
    assert.equal(await draft.evaluate(n=>n.closest('simmis-message-box').value), 'Unsent room note');
    await room.getByText('Discussion of shared mail', {exact:true}).waitFor();
    assert.equal(await room.locator('.conversation-item').count(), 1);
    assert.equal(await member.locator('.shared-mail').count(), 0);
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}

run().catch(e => { console.error(e); process.exitCode = 1; });
