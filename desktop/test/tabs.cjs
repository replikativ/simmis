// Isolated browser profile against the running fictional desktop. No writes.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const {company} = require('./company.cjs');
const origin = 'http://127.0.0.1:' + (process.env.SIMMIS_DESKTOP_PORT || '47295');
(async () => {
  const {STUDIO} = await company();
  const browser = await chromium.launch({executablePath:process.env.CHROME_BIN});
  try {
    const p = await browser.newPage({viewport:{width:1500,height:780}, permissions:['clipboard-read','clipboard-write']});
    p.setDefaultTimeout(8000);
    const errors = [];
    p.on('pageerror', e=>{errors.push(e.message); console.log(e.message)});
    p.on('request', r=>{if(r.url().endsWith('/command')) errors.push('Unexpected command')});
    const tab = route=>p.locator('[data-tab-route="'+route+'"]');
    const button = name=>p.getByRole('button',{name,exact:true});
    const pane = i=>p.locator('section.column').nth(i);
    const frame = ()=>p.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(()=>r()))));
    const order = async expected=>{
      await frame();
      assert.deepEqual(await p.locator('section.column').evaluateAll(cols=>cols.map(c=>
        [...c.querySelectorAll('[data-tab-route]')].map(t=>t.dataset.tabRoute))),expected);
    };
    const room = 'room.'+STUDIO;
    await p.goto(origin+'/?workspace='+room);
    const draft = p.getByLabel('Team message',{exact:true});
    await draft.fill('Keep this draft');
    await draft.evaluate(el=>{el.setSelectionRange(2,6); window.original=el});
    await p.locator('.conversation-scroll').evaluate(el=>{window.log=el;el.scrollTop=-400});
    await p.waitForTimeout(150);
    const check = async()=>{
      assert.deepEqual(await draft.evaluate(el=>[el===window.original,el.value,el.selectionStart,el.selectionEnd]),
        [true,'Keep this draft',2,6]);
      assert.ok(await p.locator('.conversation-scroll').evaluate(el=>el===window.log && el.scrollTop < -12));
    };
    await order([['inbox',room]]);
    // While dragging only the marker changes. Escape must leave the original layout intact.
    const marker = p.locator('.tab-drop-marker');
    const start = await tab(room).locator('.tab-title').boundingBox();
    const dest = await tab('inbox').boundingBox();
    await p.mouse.move(start.x+12,start.y+8);
    await p.mouse.down();
    await p.mouse.move(dest.x+12,dest.y+10,{steps:6});
    await p.mouse.move(dest.x+6,dest.y+10);
    await marker.waitFor();
    assert.equal((await marker.boundingBox()).width,3);
    await order([['inbox',room]]);
    await p.keyboard.press('Escape');
    await p.mouse.up();
    await marker.waitFor({state:'hidden'});
    await order([['inbox',room]]);
    await tab(room).locator('.tab-title').dragTo(tab('inbox'),{targetPosition:{x:6,y:12}});
    await order([[room,'inbox']]);
    await check();
    await button('Pin Research studio').click();
    await button('Unpin Research studio').waitFor();
    assert.equal(await button('Close Research studio').count(),0);
    await button('Copy link to Research studio').click();
    assert.equal(await p.evaluate(()=>navigator.clipboard.readText()),origin+'/?workspace=room.'+STUDIO);
    const area = p.locator('.columns-container');
    const b = await area.boundingBox();
    await tab(room).locator('.tab-title').dragTo(area,{targetPosition:{x:b.width-10,y:145}});
    await order([['inbox'],[room]]);
    await check();
    await tab(room).locator('.tab-title').click({button:'right'});
    await button('Duplicate').click();
    await order([['inbox'],[room],[room+'~1']]);
    await pane(2).getByLabel('Team message').fill('Other draft');
    await tab(room+'~1').locator('.shell-link').click();
    assert.equal(await p.evaluate(()=>navigator.clipboard.readText()),origin+'/?workspace=room.'+STUDIO);
    await tab(room).locator('.tab-title').press('Shift+F10');
    await button('Move to pane 1').click();
    await order([['inbox',room],[room+'~1']]);
    assert.equal(await pane(0).getByLabel('Team message').evaluate(n=>n.closest('simmis-message-box').value),'Keep this draft');
    assert.equal(await pane(1).getByLabel('Team message').evaluate(n=>n.closest('simmis-message-box').value),'Other draft');
    await tab(room+'~1').locator('.tab-title').dragTo(pane(0).locator('.column-content'));
    await order([['inbox',room,room+'~1']]);
    assert.equal(await draft.evaluate(n=>n.closest('simmis-message-box').value),'Other draft');
    await tab(room).locator('.tab-title').click();
    assert.equal(await draft.evaluate(n=>n.closest('simmis-message-box').value),'Keep this draft');
    await button('Unpin Research studio').click();
    await button('Close Research studio').waitFor();
    await p.locator('.tab-drop-marker').waitFor({state:'hidden'});
    assert.deepEqual(errors,[]);
    console.log('Tab insertion, pin, link, edge split, menu, move, merge, editor identity, selection, scroll and drafts passed');
  } finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1});
