const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const http = require('node:http');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  try {
    const page = await browser.newPage({viewport:{width: 760,height: 800}});
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    page.setDefaultTimeout(15000);
    const button = name => page.getByRole('button', {name,exact:true});
    const port = Number(process.argv[2]);
    await page.goto('http://127.0.0.1:' + port);
    await page.locator('#login-email').fill('ada@example.invalid');
    await page.locator('#login-password').fill('correct horse');
    await page.locator('#login-password').press('Enter');
    await button('Settings').click();
    // Model the configured HTTPS proxy for the connection request only.
    // Inspect the real sign-in link without navigating to the provider.
    await page.route('**/connections', async route => {
      const request = route.request();
      const headers = {...request.headers(), host:'desk.invalid', origin:'https://desk.invalid'};
      const proxy = http.request({host:'127.0.0.1', port, path:'/connections', method:'POST', headers});
      proxy.end(request.postData());
      const [response] = await require('node:events').once(proxy, 'response');
      const chunks = [];
      for await (const chunk of response) chunks.push(chunk);
      await route.fulfill({status:response.statusCode, contentType:'application/edn', body:Buffer.concat(chunks)});
    });
    const confirm = async name => {
      const form = page.locator('form').filter({has:button(name)});
      const password = form.getByLabel('Confirm your Simmis password');
      if (['hosted','dropbox'].includes(process.argv[3])) await password.fill('correct horse');
      else assert.equal(await password.count(), 0);
      await button(name).click();
    };
    if (process.argv[3] === 'dropbox') {
      await button('Choose a drive or folder').click();
      await button('Dropbox').click();
      await button('Save private mirror').click();
      await confirm('Refresh private mirror');
      await button('Notes / plan.txt').click();
      await page.getByText('Propose a text change', {exact:true}).click();
      await page.getByLabel('Proposed text').fill('Team plan');
      await button('Review for sync').click();
      await page.getByText(/replace the file at dropbox for ada/).waitFor();
      await confirm('Merge and sync');
      await page.getByText(/Merged and synced/).waitFor();
      await button('Notes / plan.txt · Synced').click();
      await page.locator('pre').filter({hasText:/^Team plan$/}).waitFor();
      await page.getByText('Work in a Memory', {exact:true}).click();
      const memory = page.getByLabel('Private Memory', {exact:true});
      const choices = await memory.locator('option').allTextContents();
      assert.equal(new Set(choices.filter(label => label.startsWith('Private plans · '))).size, 2);
      await memory.selectOption({label:'Private plans · ' + process.argv[4]});
      await confirm('Copy to new draft');
      await button('Open file draft').waitFor();
      await confirm('Refresh private mirror');
      await button('Notes / plan.txt · Synced').click();
      await page.getByText('Replace with a file', {exact:true}).click();
      const buffer = Buffer.alloc(1048576, Buffer.from([0, 255, 1, 254]));
      await page.getByLabel('Replacement file').setInputFiles({name:'report.dat', mimeType:'application/octet-stream', buffer});
      await page.getByText(/Proposed · 1048576 bytes · SHA-256/).waitFor();
      await confirm('Merge and sync');
      await page.getByText(/Merged locally.*refused/).waitFor();
      await button('Archive / plan.txt · Conflict').click();
      const download = async side => {
        const saved = page.waitForEvent('download');
        await button('Download ' + side + ' version').click();
        return require('node:fs').readFileSync(await (await saved).path());
      };
      assert.deepEqual(await download('provider'), Buffer.from('two'));
      assert.deepEqual(await download('local'), buffer);
      await button('Review local version for sync').click();
      await page.getByText('Review replacement for Archive / plan.txt').waitFor();
      await page.getByText(/Current · 3 bytes · SHA-256/).waitFor();
      await confirm('Merge and sync');
      await button('Archive / plan.txt · Synced').click();
      assert.deepEqual(await download('provider'), buffer);
      assert.deepEqual(errors, []);
      return;
    }
    await page.getByLabel('Google account email').fill('more@example.invalid');
    await confirm('Add Google account');
    const link = page.getByRole('link', {name:'Continue to Google as more@example.invalid'});
    const url = new URL(await link.getAttribute('href'));
    assert.equal(url.origin, 'https://accounts.google.com');
    assert.equal(url.searchParams.get('redirect_uri'), 'https://desk.invalid/connections/callback/google');
    assert.match(url.searchParams.get('scope'), /drive\.readonly/);
    await button('Choose a drive or folder').click();
    await page.locator('.mirror-choices button').first().waitFor();
    await button('My Drive').click();
    await button('Plans').click();
    await page.getByText('My Drive / Plans', {exact:true}).waitFor();
    assert.equal(await page.getByText(/meeting.txt/).count(), 0);
    await button('Up one level').click();
    await button('Plans').click();
    await page.getByLabel('Mirror name').fill('Quarterly plans');
    assert.equal(await page.getByLabel('Mirror name').inputValue(), 'Quarterly plans');
    await button('Save private mirror').click();
    await page.getByText(/Quarterly plans · google/).waitFor();
    await confirm('Refresh private mirror');
    await button('Plans / meeting.txt').click();
    await page.locator('pre').filter({hasText:/^one\s*$/}).waitFor();
    if (process.argv[3] === 'hosted') {
      await page.getByText('Propose a text change', {exact:true}).click();
      const proposed = page.getByLabel('Proposed text');
      assert.equal(await proposed.inputValue(), 'one\n');
      await proposed.fill('Updated agenda\nTomorrow');
      await button('Review text change').click();
      await page.getByText('Updated agenda Tomorrow', {exact:true}).waitFor();
      await page.getByText(/File ID notes/).waitFor();
      await confirm('Approve for download');
      const download = page.getByRole('link', {name:'Download reviewed proposal'});
      const proposal = JSON.parse(decodeURIComponent((await download.getAttribute('href')).split(',')[1]));
      assert.equal(proposal.after, 'Updated agenda\r\nTomorrow');
      assert.deepEqual(proposal.path, ['Plans', 'meeting.txt']);
      assert.ok(proposal.version);
      assert.equal(proposal.before, undefined);
      await confirm('Refresh private mirror');
      await page.getByLabel('Room for this version').selectOption({label:'Operations'});
      await button('Review room access').click();
      await page.getByText(/Share “Quarterly plans” with Operations/).waitFor();
      await confirm('Share this version');
      await page.getByText(/Shared. Open the room/).waitFor();
      await page.setViewportSize({width:1280, height:900});
      await page.getByRole('link', {name:'Operations', exact:true}).click();
      await button('Room settings').first().click();
      await page.getByRole('button', {name:/^Open Quarterly plans · /}).click();
      await button('Plans / meeting.txt').click();
      await page.locator('pre').filter({hasText:/^one\s*$/}).waitFor();
      page.once('dialog', dialog => dialog.accept());
      await button('Withdraw access').click();
      await page.getByRole('button', {name:/^Open Quarterly plans · /}).waitFor({state:'detached'});
      await page.locator('button.shell-actor').click();
      await page.getByText('Schedule private refreshes', {exact:true}).click();
      await confirm('Start scheduled refresh');
      await page.getByText(/Next check due/).waitFor();
      await page.getByText(/Last refreshed/).waitFor({timeout:30000});
      await button('Stop scheduled refresh').click();
      await page.getByText('Schedule private refreshes', {exact:true}).waitFor();
      await page.setViewportSize({width:390, height:844});
      await confirm('Refresh private mirror');
      await button('Plans / meeting.txt').click();
      await page.getByText('Propose a text change', {exact:true}).click();
      await page.getByLabel('Proposed text').fill('Local agenda\nTomorrow');
      await button('Review for manual upload').click();
      await page.getByText(/You upload the file yourself/).waitFor();
      await confirm('Merge for manual upload');
      await button('Plans / meeting.txt · Awaiting upload').click();
      const preview = page.locator('.mirror-file');
      await preview.getByText('File ID notes · Current revision 1', {exact:true}).waitFor();
      await preview.getByText(/^Plans \/ meeting.txt · /).waitFor();
      assert.ok(await preview.evaluate(node => node.scrollWidth <= node.clientWidth &&
        node.getBoundingClientRect().right <= window.innerWidth));
      const pendingFile = page.waitForEvent('download');
      await button('Download local version').click();
      assert.equal(require('node:fs').readFileSync(await (await pendingFile).path(), 'utf8'), 'Local agenda\r\nTomorrow');
      page.once('dialog', dialog => dialog.accept());
      await button('Keep provider version').click();
      await page.getByText(/Provider version kept/).waitFor();
    }
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}
run().catch(error => {console.error(error); process.exitCode = 1;});
