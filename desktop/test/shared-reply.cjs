const assert = require('node:assert/strict');
const {chromium} = require('playwright-core');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
  const errors = [];
  try {
    async function open(email, password) {
      const page = await browser.newPage();
      page.setDefaultTimeout(15000);
      page.on('pageerror', error => errors.push(error.message));
      await page.goto('http://127.0.0.1:' + Number(process.argv[2]));
      await page.locator('#login-email').fill(email);
      await page.locator('#login-password').fill(password);
      await page.locator('#login-password').press('Enter');
      await page.getByRole('link', {name:'Team', exact:true}).click();
      await page.getByRole('button', {name:'Conversations', exact:true}).click();
      await page.locator('.shared-mail .conversation-item').click();
      await page.getByText("Let's meet", {exact:true}).waitFor();
      return page;
    }
    const member = await open('kim@example.invalid', 'second member');
    const owner = await open('ada@example.invalid', 'correct horse');
    const button = (page, name) => page.getByRole('button', {name, exact:true});
    assert.equal(await button(member, 'Review privately').count(), 0);
    await button(owner, 'Review privately').click();
    await owner.getByRole('dialog').getByText("Let's meet", {exact:true}).waitFor();
    await button(member, 'Edit suggestion').click();
    const draft = member.getByRole('dialog').getByRole('textbox');
    assert.equal(await draft.inputValue(), "Let's meet");
    await draft.fill('Thursday works');
    await button(member, 'Save suggestion').click();
    await owner.getByRole('dialog').getByText(/Someone changed the suggestion/).waitFor();
    assert.equal(await owner.getByRole('dialog').getByText('Thursday works').count(), 0);
    assert.ok(await button(owner, 'Confirm send in terminal').isDisabled());
    owner.once('dialog', dialog => dialog.accept());
    await button(owner, 'Cancel').click();
    await owner.getByText('Thursday works', {exact:true}).waitFor();
    await button(owner, 'Review privately').click();
    const to = owner.getByRole('dialog').getByLabel('To', {exact:true});
    assert.equal(await to.inputValue(), '');
    await to.fill('sam@example.invalid');
    await button(owner, 'Confirm send in terminal').click();
    await owner.getByText(/accepted your previous submission/).waitFor();
    await button(member, 'Suggest a reply').waitFor();
    assert.equal(await member.getByText(/sam@example.invalid/).count(), 0);
    await button(member, 'Suggest a reply').click();
    await member.getByRole('dialog').getByRole('textbox').fill('Uncertain submission');
    await button(member, 'Save suggestion').click();
    await owner.getByText('Uncertain submission', {exact:true}).waitFor();
    await button(owner, 'Review privately').click();
    await to.fill('sam@example.invalid');
    await button(owner, 'Confirm send in terminal').click();
    await button(member, 'Suggest a reply').waitFor();
    await owner.getByRole('dialog').getByText(/may have been sent/).waitFor();
    owner.once('dialog', dialog => dialog.accept());
    await button(owner, 'Cancel').click();
    await owner.getByText(/Sending paused/).waitFor();
    assert.equal(await member.getByText(/Sending paused/).count(), 0);
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(e => { console.error(e); process.exitCode = 1; });
