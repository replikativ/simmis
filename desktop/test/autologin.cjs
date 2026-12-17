// Only run via test-resident-desktop.sh with an isolated fictional profile.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const origin = 'http://127.0.0.1:' + process.env.SIMMIS_DESKTOP_PORT;
const colleague = fs.readFileSync(process.env.XDG_STATE_HOME + '/simmis/team-desktop/colleague.edn','utf8');

(async () => {
  const browser = await chromium.launch({executablePath:process.env.CHROME_BIN});
  try {
    const page = await browser.newPage();
    const login = page.locator('#login-email');
    const online = page.getByText('Online',{exact:true});
    let attempts = 0;
    page.on('request', r => { if (r.url() === origin+'/login') attempts++; });
    async function expire() {
      // The server also responds 401 to an obsolete session after a restart.
      // Retire the current observer first. Its next long poll could otherwise
      // consume the one-shot response before the new page starts.
      await page.goto('about:blank');
      await page.route('**/observe', r => r.fulfill({status:401}), {times:1});
      await page.goto(origin);
    }
    await page.goto(origin);
    await online.waitFor();
    await page.getByText('Intake reviewer',{exact:true}).first().waitFor();
    assert.equal(attempts,1);
    await Promise.all([page.waitForRequest(r => r.url() === origin+'/login'),expire()]);
    await online.waitFor();
    assert.equal(attempts,2);
    console.log('Signing out reviewer');
    await page.getByRole('button',{name:'Sign out'}).click();
    await login.waitFor();
    console.log('Checking signed-out reload');
    await page.reload();
    await login.waitFor();
    assert.equal(attempts,2);
    await login.fill('colleague@example.invalid');
    await page.locator('#login-password').fill(colleague.match(/:password "([^"]+)"/)[1]);
    await page.getByRole('button',{name:'Sign in'}).click();
    await online.waitFor();
    await page.locator('.shell-actor').filter({hasText:'Team colleague'}).waitFor();
    console.log("Expiring colleague");
    await expire();
    await login.waitFor();
    console.log('Checking signed-out reload');
    await page.reload();
    await login.waitFor();
    assert.equal(attempts,3);
    console.log('Reviewer auto-login, expiry, sign-out and colleague isolation passed');
  } finally {
    await browser.close();
  }
})().catch(e => {console.error(e.message.slice(0,500));process.exitCode=1;});
