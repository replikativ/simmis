const assert = require('node:assert/strict');
const {chromium} = require('playwright-core');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
  const errors = [], asked = [];
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(15000);
    page.on('pageerror', error => errors.push(error.message));
    await page.route(url => url.hostname !== '127.0.0.1', async route => {
      asked.push(route.request().url());
      await route.fulfill({contentType:'text/html', body:'<p>Player</p>'});
    });
    await page.goto('http://127.0.0.1:' + Number(process.argv[2]));
    await page.locator('#login-email').fill('ada@example.invalid');
    await page.locator('#login-password').fill('correct horse');
    await page.locator('#login-password').press('Enter');
    await page.getByRole('link', {name:'Team', exact:true}).click();
    const card = page.locator('.link-card').filter({hasText:'A page about screws'});
    await card.locator('.link-picture').waitFor();
    assert.equal(await card.locator('.link-site').textContent(), 'Example');
    assert.equal(await card.getByRole('link').getAttribute('href'), 'https://example.com/screws_(metal)');
    const video = page.locator('.link-card.with-video');
    await video.getByRole('button', {name:'Play A film'}).waitFor();
    if (process.env.SHOTS) await page.screenshot({path: process.env.SHOTS + '/link-cards.png'});
    assert.equal(await page.locator('.link-card').count(), 2);
    assert.deepEqual(asked, []);
    await video.getByRole('button', {name:'Play A film'}).click();
    await video.frameLocator('iframe').getByText('Player').waitFor();
    assert.deepEqual(asked, ['https://www.youtube-nocookie.com/embed/jNQXAC9IVRw?autoplay=1']);
    // Coming back does not play it again.
    await page.getByRole('link', {name:'Feed', exact:true}).click();
    await page.getByRole('link', {name:'Team', exact:true}).click();
    await video.getByRole('button', {name:'Play A film'}).waitFor();
    assert.equal(asked.length, 1);
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}

run().catch(error => { console.error(error.message); process.exitCode = 1; });
