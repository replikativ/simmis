const assert = require('node:assert/strict');
const {chromium} = require('playwright-core');

async function run() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
  const errors = [];
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(15000);
    page.on('pageerror', error => errors.push(error.message));
    await page.goto('http://127.0.0.1:' + Number(process.argv[2]));
    await page.locator('#login-email').fill('ada@example.invalid');
    await page.locator('#login-password').fill('correct horse');
    await page.locator('#login-password').press('Enter');
    await page.getByRole('link', {name:'Team', exact:true}).click();
    const input = page.getByRole('textbox', {name:'Team message'}), box = page.locator('simmis-message-box');
    const text = () => box.evaluate(n => n.value);
    const says = async expected => { await page.waitForFunction(t => document.querySelector('simmis-message-box').value === t, expected).catch(async () => assert.equal(await text(), expected)); };
    const paste = data => input.evaluate((n, data) => {
      const d = new DataTransfer(); for (const [k, v] of Object.entries(data)) d.setData(k, v);
      n.dispatchEvent(new ClipboardEvent('paste', {clipboardData:d, bubbles:true, cancelable:true}));
    }, data);
    const clear = async () => { await input.press('ControlOrMeta+a'); await input.press('Backspace'); await says(''); };

    // Bold looks bold, and the keys and buttons put the marks there and take them away.
    await input.click();
    await page.keyboard.type('A ');
    await input.press('ControlOrMeta+b');
    await page.keyboard.type('plan');
    await says('A **plan**');
    assert.equal(await box.locator('.md-strong').first().evaluate(n => getComputedStyle(n).fontWeight), '650');
    await input.press('ControlOrMeta+b');
    await clear();
    await page.keyboard.type('word');
    await input.press('ControlOrMeta+a');
    await page.getByRole('button', {name:'Italic (Ctrl+I)'}).click();
    await says('_word_');
    await page.getByRole('button', {name:'Italic (Ctrl+I)'}).click();
    await says('word');

    // A new line goes on with the list, and Enter sends.
    await clear();
    await page.getByRole('button', {name:'List', exact:true}).click();
    await page.keyboard.type('one');
    await input.press('Shift+Enter');
    await page.keyboard.type('two');
    await says('- one\n- two');
    await input.press('ControlOrMeta+z');
    await clear();

    // An address on a selected word makes a link. Formatted text keeps its form.
    await page.keyboard.type('here');
    await input.press('ControlOrMeta+a');
    await paste({'text/plain':'https://example.com/a'});
    await says('[here](https://example.com/a)');
    await clear();
    await paste({'text/plain':'Plan first second', 'text/html':'<b style="font-weight:normal"><h2>Plan</h2><p>See <a href="https://example.com/">this</a> <b>now</b></p><ul><li>first</li><li>second</li></ul></b>'});
    await says('**Plan**\n\nSee [this](https://example.com/) **now**\n\n- first\n- second');
    // Away from the cursor a link shows its words only.
    const line = box.locator('.cm-line').filter({hasText:'See'});
    assert.equal(await line.locator('.md-link').first().evaluate(n => getComputedStyle(n).color === getComputedStyle(n.closest('.cm-line')).color), false);
    assert.deepEqual(await line.locator('.md-marker').evaluateAll(ns => [...new Set(ns.map(n => getComputedStyle(n).fontSize))]), ['0px']);
    assert.ok((await line.locator('.md-marker').allTextContents()).join('').includes('https://example.com/'));
    if (process.env.SHOTS) await page.screenshot({path: process.env.SHOTS + '/message-box.png'});
    await clear();
    await paste({'text/plain':'x', 'text/html':'<p>Run</p><pre>a  \n\n\n\n  b</pre>'});
    await says('Run\n\n```\na  \n\n\n\n  b\n```');
    await clear();
    await paste({'text/plain':'a < b', 'text/html':'<span style="color:red">a &lt; b</span>'});
    await says('a < b');
    await clear();

    // Too much is said before it is sent.
    await paste({'text/plain':'x'.repeat(4001)});
    await page.getByText('Too long. A message has at most 4000 characters.').waitFor();
    assert.ok(await page.getByRole('button', {name:'Post message'}).isDisabled());
    await clear();

    // Mentions still complete, and the message arrives as it looked.
    await page.keyboard.type('@ad');
    await page.locator('.composer-menu').getByText('@ada').waitFor();
    await page.keyboard.down('Enter');
    await says('@ada ');
    // Holding the key down does not send it.
    await page.keyboard.down('Enter');
    await page.keyboard.up('Enter');
    await says('@ada ');
    await page.keyboard.type('**bold** news');
    await input.press('Enter');
    await page.locator('.message-body strong').getByText('bold').waitFor();
    await says('');
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
}

run().catch(error => { console.error(error.message); process.exitCode = 1; });
