const assert = require('node:assert/strict');

// The caller has joined a copy. A layout change must preserve its sandbox and connection.
module.exports = async function fullscreen(page) {
  const bar = page.locator('.scene-bar');
  const button = name => bar.getByRole('button', {name, exact:true});
  const frame = await page.locator('iframe.scene-frame').elementHandle();
  const copy = bar.getByLabel('Copy', {exact:true});
  const id = await copy.inputValue();
  assert.notEqual(id, '0');
  const size = await frame.boundingBox();
  let tickets = 0;
  function count(request) {
    if (new URL(request.url()).pathname === '/world') tickets++;
  }
  page.on('request', count);
  try {
    await button('Full screen').click();
    await button('Exit full screen').waitFor();
    assert.ok(await frame.evaluate(el => document.fullscreenElement === el.parentElement &&
      document.activeElement === el));
    const large = await frame.boundingBox();
    assert.ok(large.height > size.height && large.width >= size.width);
    assert.ok(!await button('Try something from here').isVisible());
    await button('Controls').click();
    await button('Try something from here').waitFor();
    assert.equal(await copy.inputValue(), id);
    await button('Hide controls').click();
    await button('Exit full screen').click();
    await button('Full screen').waitFor();
    assert.equal(await copy.inputValue(), id);
    // The browser can also exit independently of our button.
    await button('Full screen').click();
    await button('Exit full screen').waitFor();
    const viewport = page.viewportSize();
    await page.setViewportSize({width:390, height:844});
    try {
      const tools = await bar.boundingBox();
      const scene = await frame.boundingBox();
      assert.ok(tools.y + tools.height <= scene.y, 'controls must leave the scene readable on a phone');
    } finally {
      await page.setViewportSize(viewport);
    }
    await page.evaluate(() => document.exitFullscreen());
    await button('Full screen').waitFor();
    assert.ok(await frame.evaluate(el => el.isConnected));
    assert.equal(await copy.inputValue(), id);
    assert.equal(tickets, 0);
  } finally {
    page.off('request', count);
  }
};
