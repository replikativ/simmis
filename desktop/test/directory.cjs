// Dedicated read-only, fictional profile with automatic reviewer login.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  try {
    const page = await browser.newPage();
    const reads = [];
    page.on('pageerror', e => console.error(e.message));
    page.on('console', m => { if(m.type()==='error') console.error(m.text().slice(0,140)); });
    page.on('request', req => {
      if(req.url().endsWith('/directory')) reads.push(req.postData().match(/:kind (:\w+)/)?.[1]);
    });
    await page.goto('http://127.0.0.1:'+process.env.SIMMIS_DESKTOP_PORT);
    const toggle = page.getByRole('button',{name:'Browse Team room',exact:true});
    await toggle.click();
    const readme = page.locator('.file-tree').getByText('README.md',{exact:true}).first();
    await readme.waitFor({timeout:20000});
    console.log('Cold',reads);
    assert.ok(reads.includes(':edn') && reads.includes(':verify'));
    reads.length=0;
    await toggle.click();
    await readme.waitFor({state:'detached'});
    await toggle.click();
    await readme.waitFor();
    console.log('Warm',reads);
    assert.deepEqual(reads,[':verify']);
  } finally {
    await browser.close();
  }
})().catch(e => {console.error(e); process.exitCode=1;});
