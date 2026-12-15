// Use only with the fictional desktop profile. Never print account data.
const {chromium} = require('playwright-core');
const fs = require('node:fs');
const assert = require('node:assert/strict');
const origin = 'http://127.0.0.1:' + (process.env.SIMMIS_DESKTOP_PORT || '47295');
const home = process.env.XDG_STATE_HOME || process.env.HOME + '/.local/state';
const config = fs.readFileSync(home + '/simmis/resident-desktop/account.edn', 'utf8');

(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
  const context = await browser.newContext({viewport: {width: 1420, height: 980}});
  const errors = [];
  context.on('page', p => p.on('pageerror', e => errors.push(e.message)));
  context.setDefaultTimeout(20000);
  await context.route('**/*', r => r.request().url().startsWith(origin + '/') ? r.continue() : r.abort());
  const page = await context.newPage();
  const button = name => page.getByRole('button', {name, exact: true}).first();
  const status = name => page.locator('.intake-assessment').getByText(name, {exact: true}).waitFor();
  async function open(p) {
    await p.goto(origin + '/?workspace=intake');
    await p.locator('#login-email').fill('intake@example.invalid');
    await p.locator('#login-password').fill(config.match(/:password "([^"]+)"/)[1]);
    await p.getByText('Sign in', {exact: true}).click();
    await p.locator('.intake-editor').waitFor();
  }
  try {
    let disconnected = true;
    await page.route('**/observe', route => disconnected ? route.abort() : route.continue());
    const opening = open(page);
    await page.getByText('Offline', {exact: true}).waitFor();
    disconnected = false;
    await opening;
    await page.getByText('Online', {exact: true}).waitFor();
    console.log('Initial subscription recovered after a disconnect');
    if (!process.argv.includes('--restore')) {
      const peer = await context.newPage();
      await open(peer);
      const count = await peer.locator('.intake-row').count();
      await button('New enquiry').click();
      await page.getByLabel('Name', {exact: true}).fill('Morgan Example');
      await page.getByLabel('Reason for consultation').fill('Consultation about a Canadian work permit.');
      await button('Check enquiry').click();
      await status('Needs details');
      await peer.locator('.intake-row').nth(count).waitFor();
      console.log('Second signed-in desktop observed the submission without a refresh');
      await peer.locator('.intake-row').first().click();
      await peer.getByLabel('Name', {exact: true}).fill('Unsubmitted draft');
      await page.getByLabel('Email or phone').fill('morgan@example.invalid');
      await button('Check changes').click();
      await status('Ready for review');
      await peer.getByText('Use latest revision', {exact: true}).waitFor();
      assert.equal(await peer.getByLabel('Name', {exact: true}).inputValue(), 'Unsubmitted draft');
      await peer.close();
      console.log('A newer revision preserved the other editor’s draft');
      const commands = [];
      await page.route('**/command', async route => {
        commands.push(route.request().postData());
        if (commands.length > 1) return route.continue();
        const committed = await route.fetch();
        assert.equal(committed.status(), 200);
        await route.abort();
      });
      await button('Approve for follow-up').click();
      await button('Retry submission').waitFor();
      await page.reload();
      await button('Retry submission').click();
      await status('Approved for follow-up');
      assert.equal(commands.length, 2);
      assert.equal(commands[0] === commands[1], true, 'The retry changed command identity');
      console.log('An interrupted approval reused the original command after reload');
    }
    await status('Approved for follow-up');
    await page.locator('.intake-history summary').click();
    assert.equal(await page.locator('.intake-history li').count(), 5);
    if (!await button('Join columns').count()) await button('Split columns').click();
    const divider = page.getByRole('separator', {name:'Left column width'});
    await divider.press('ArrowRight');
    await page.locator('.shell-divider[aria-valuenow="55"]').waitFor();
    await page.locator('.shell-theme').click();
    await page.locator('html[data-theme="light"]').waitFor();
    if (await button('Pin History').count()) await button('Pin History').click();
    await page.reload();
    await button('Unpin History').waitFor();
    await page.locator('.shell-divider[aria-valuenow="55"]').waitFor();
    await page.locator('html[data-theme="light"]').waitFor();
    const widths = await page.locator('.room-desktop .column').evaluateAll(
      cols => cols.map(col => col.getBoundingClientRect().width));
    assert.ok(widths.length === 2 && widths[0] > widths[1] && widths[1] > 200, 'Split column sizes');

    await button('Join columns').click();
    await page.locator('a.nav-item').filter({hasText:'History'}).click();
    await page.getByRole('heading', {name:'Enquiry history'}).waitFor();
    await page.goBack();
    await status('Approved for follow-up');
    await button('Sign out').click();
    await page.locator('#login-email').waitFor();
    assert.equal(await page.locator('.intake-editor').count(), 0);
    assert.deepEqual(errors, []);
    console.log('History, layout restoration, back navigation and sign-out passed');
  } finally {
    await browser.close();
  }
})().catch(e => {console.error(e.message.slice(0, 650)); process.exitCode = 1;});
