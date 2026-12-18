// Use only with the fictional desktop profile. Never print account data.
const {chromium} = require('playwright-core');
const fs = require('node:fs');
const assert = require('node:assert/strict');
const origin = 'http://127.0.0.1:' + (process.env.SIMMIS_DESKTOP_PORT || '47295');
const home = process.env.XDG_STATE_HOME || process.env.HOME + '/.local/state';
const config = fs.readFileSync(home + '/simmis/team-desktop/account.edn', 'utf8');

const {execFileSync} = require('node:child_process');
function mcp(calls, reviewer = false) {
  const messages = [
    {id:1, method:'initialize', params:{protocolVersion:'2025-11-25', capabilities:{}, clientInfo:{name:'desktop-test',version:'1'}}},
    {method:'notifications/initialized'},
    ...calls.map(([name, args], i) => ({id:i+2, method:'tools/call', params:{name:'simmis_' + name, arguments:args}}))
  ];
  const input = messages.map(m => JSON.stringify({jsonrpc:'2.0', ...m})).join('\n') + '\n';
  const output = execFileSync('./scripts/desktop-mcp.py', reviewer ? ['--reviewer'] : [], {input, encoding:'utf8'});
  const replies = output.trim().split('\n').map(line => JSON.parse(line));
  assert.equal(replies.length, calls.length + 1);
  return replies.slice(1).map(r => JSON.parse(r.result.content[0].text));
}

async function assignmentDraft(page) {
  const room='studio', ref={room,memory:'studio',generation:2};
  const name='Draft-'+require('node:crypto').randomUUID()+'.md';
  const call=(op,args)=>mcp([[op,{room,...args}]],true)[0];
  const agent=call('workspace',{}).agents.find(a=>a.handle==='@mira').id;
  const basis=call('files',ref).head;
  const created=call('save-file',{...ref,path:name,basis,text:'Before review',command:require('node:crypto').randomUUID()});
  assert.ok(created.receipt);
  await page.goto(origin+'/?workspace=memory.studio!!'+encodeURIComponent(name));
  await page.getByText('Before review',{exact:true}).first().waitFor();
  const context=page.getByRole('button',{name:'Document context'});
  if(await context.getAttribute('aria-expanded')!=='true') await context.click();
  await page.getByText('Personal REPL',{exact:true}).click();
  await page.getByLabel('Interpreter',{exact:true}).selectOption(agent);
  await page.getByLabel('Draft this note in a fork').check();
  const scratch=page.locator('.cm-content[aria-label="Scratch Clojure"]');
  await scratch.click();
  await page.keyboard.insertText('(simmis.memory/save! "After review")');
  await page.getByRole('button',{name:/Evaluate in fork/}).click();
  await page.locator('summary').filter({hasText:'simmis.memory/save!'}).first().click();
  const adopt=page.getByRole('button',{name:'Adopt note'});
  await adopt.waitFor();
  assert.equal(call('files',{...ref,path:name}).document.text,'Before review');
  const run=call('workspace',{}).executions.find(e=>e.input?.path===name);
  assert.equal(call('execution',{command:run.command}).execution.draft.text,'After review');
  await adopt.click();
  await page.getByText('Adopted',{exact:true}).waitFor();
  assert.equal(call('files',{...ref,path:name}).document.text,'After review');
  assert.equal(call('execution',{command:run.command}).execution.adopted,true);
  console.log('Mira note fork, explicit adoption and MCP receipt passed');
}

async function transcript(p) {
  const uuid=()=>require('node:crypto').randomUUID();
  const post=text=>['post',{room:'studio',command:uuid(),text}];
  const label='Transcript '+uuid().slice(0,6);
  const receipts=mcp(Array.from({length:54},(_,i)=>post(label+' **entry '+i+'**')),true);
  assert.ok(receipts.every(r=>r.receipt));
  await p.goto(origin+'/?workspace=room.studio');
  const box=p.locator('.conversation-scroll').first();
  const rows=box.locator('[data-message]');
  await box.getByText('entry 53',{exact:true}).last().waitFor();
  assert.equal(await rows.count(),50);
  await box.evaluate(b=>b.scrollTop=-b.scrollHeight);
  await box.locator('.jump-live').waitFor();
  const visible=()=>box.evaluate(b=>{
    const top=b.getBoundingClientRect().top;
    const row=[...b.querySelectorAll('[data-message]')].find(r=>r.getBoundingClientRect().bottom>top);
    return [row.dataset.message, Math.round(row.getBoundingClientRect().top-top)];
  });
  const [anchor,y]=await visible();
  const check=async()=>assert.equal(await box.locator('[data-message="'+anchor+'"]').evaluate(
    r=>Math.round(r.getBoundingClientRect().top-r.closest('.conversation-scroll').getBoundingClientRect().top)),y);
  await box.locator('.earlier').click();
  await box.getByText('entry 0',{exact:true}).last().waitFor();
  await check();
  assert.ok(mcp([post(label+' live')],true)[0].receipt);
  await box.getByRole('button',{name:'Newer messages'}).waitFor();
  await check();
  await box.locator('.jump-live').click();
  await box.getByText(label+' live',{exact:true}).waitFor();
  const composer=p.locator('.message-composer').first();
  await composer.getByRole('button',{name:'Cite file'}).click();
  const search=composer.getByLabel('Search files to cite');
  await search.fill('Calculation');await search.press('Enter');
  await composer.getByRole('button',{name:'Experiments/Calculation.md',exact:true}).click();
  assert.match(await composer.locator('textarea').inputValue(),/simmis:memory\/studio\/\d+\/[0-9a-f-]+\/Experiments%2FCalculation.md/);
  assert.equal(mcp([['workspace',{room:'studio'}]],true)[0].chat.at(-1).text,label+' live');
  console.log('Pinned history, arrival during reading, Markdown and draft-only citation passed');

  const [comparison]=mcp([['scorecard',{room:'studio'}]],true);
  const id=comparison.report.id;
  await p.goto(origin+'/?workspace=campaigns');
  await p.getByRole('button',{name:'Discuss in Research studio'}).click();
  const body=p.getByLabel('Team message').first();
  assert.ok((await body.inputValue()).includes('Scorecard '+id));
  await p.getByRole('button',{name:'Post message',exact:true}).first().click();
  await p.getByRole('button',{name:'Inspect comparison'}).click();
  await p.getByText('Scorecard '+id,{exact:true}).waitFor();
  assert.equal(await p.getByLabel('Retained comparison').inputValue(),id);
  assert.equal(mcp([['scorecard',{room:'studio'}]],true)[0].report.id,id);
  console.log('Chat opened the retained comparison without another run');
}

async function notebook(p,restored,open) {
  const path='Experiments/Calculation.md';
  const ref={room:'studio',memory:'studio',generation:2};
  const head=mcp([['files',ref]],true)[0].head;
  const text='# Test\n\nText **bold**\n\n```clojure\n(def x 40)\n(simmis.report/bars ["Status" "Count"] [["Ready" x] ["Review" 2]])\n(+ x 2)\n```';
  if (restored) {
    const [workspace]=mcp([['workspace',{room:'studio'}]],true);
    assert.deepEqual(workspace.executions.map(x=>x.value),['41','42','43','42']);
    assert.ok(workspace.executions[1].basis);
    assert.ok(workspace.executions.slice(2).every(run=>!run.basis && !run.unit));
    assert.deepEqual(workspace.executions[1].report,{kind:'bars',columns:['Status','Count'],rows:[['Ready',40],['Review',2]]});
    assert.equal(mcp([['files',{...ref,path}]],true)[0].document.text,text.replace('**bold**','**bold**\nMore text'));
    return;
  }
  const ack=mcp([['save-file',{...ref,basis:head,path,text:text.replace('def x 40','def x 39'),command:require('crypto').randomUUID()}]],true)[0];assert.ok(ack.receipt,JSON.stringify(ack));
  await p.goto(origin+'/?workspace=memory.studio!!'+encodeURIComponent(path));
  await p.locator('.editable-prose strong').filter({hasText:'bold'}).first().click();
  const src=p.locator('.source-editor[data-language="inline"] .cm-content');
  await src.waitFor();
  await p.keyboard.insertText('★');
  const edited=await src.locator('.cm-line').filter({hasText:'★'}).innerText();
  assert.match(edited,/\*\*b\w*★\w*d\*\*/);
  await src.press('Control+z');
  await src.press('Control+End');await src.press('Enter');
  await src.press('Tab');
  assert.ok(await src.evaluate(el=>el===document.activeElement));
  assert.equal((await src.locator('.cm-line').last().textContent()),'  ');
  await src.press('Shift+Tab');
  assert.ok(await src.evaluate(el=>el===document.activeElement));
  await p.keyboard.insertText('More text');
  await p.getByRole('checkbox',{name:'Autosave'}).check();
  await p.getByRole('button',{name:'Saved',exact:true}).waitFor();
  await p.getByRole('button',{name:'Done',exact:true}).click();
  assert.equal(await p.getByRole('button',{name:'Edit cell',exact:true}).count(),0);
  await p.locator('.saved-cell .cm-content').click();
  const code=p.locator('.cm-content[aria-label="Edit Clojure cell"]');
  await code.press('Control+Home');await code.press('End');await code.press('ArrowLeft');
  await code.press('Backspace');await code.press('Backspace');await p.keyboard.insertText('40');
  const draftRun=p.getByRole('button',{name:/Run cell · private draft/});
  await code.evaluate(el=>window.originalCode=el);
  await code.press('Control+Enter');
  await p.locator('.saved-cell').getByText('⇒ 42',{exact:true}).waitFor();
  assert.ok(await code.evaluate(el=>el===window.originalCode && el===document.activeElement));
  await code.press('Control+End'); await code.press('Enter'); await p.keyboard.insertText('(+ x 3)');
  await p.getByText(/Previous result/).first().waitFor();
  await draftRun.click();
  await p.locator('.saved-cell').getByText('⇒ 43',{exact:true}).waitFor();
  await p.locator('.cell-receipt summary').click();
  assert.match(await p.locator('.cell-receipt pre').innerText(),/\(\+ x 3\)/);
  assert.ok(mcp([['files',{...ref,path}]],true)[0].document.text.includes('def x 39'));
  await code.press('Control+End'); await code.press('Shift+Home'); await code.press('Backspace'); await code.press('Backspace');
  await p.getByRole('button',{name:'Save file',exact:true}).click();
  await p.getByRole('button',{name:'Saved',exact:true}).waitFor();
  const [result,graph,stale]=mcp([['files',{...ref,path}],['knowledge',{...ref,path}],['knowledge',{...ref,path,generation:ref.generation+1}]],true);
  assert.equal(result.document.text,text.replace('**bold**','**bold**\nMore text'));
  assert.equal(graph.revision,result.head);
  assert.ok(graph.outline.some(n=>n.kind==='FencedCodeBlock'));
  assert.equal(stale.error,'stale');
  assert.equal(mcp([['knowledge',{...ref,path}]])[0].error,'denied');
  await p.getByRole('button',{name:'Done',exact:true}).click();
  const context=p.getByRole("button",{name:"Document context"}); if(await context.getAttribute("aria-expanded")!=="true") await context.click();
  await p.getByText('Personal REPL',{exact:true}).click();
  await p.evaluate(()=>{
    const selectors=['.document-title h1','.notebook-page','.saved-cell','.saved-cell .cm-content','.notebook details','.notebook .cm-content'];
    const refs=selectors.map(k=>document.querySelector(k));
    if(refs.some(n=>!n)) throw Error('Missing notebook surface');
    window.removed=[];
    window.watchPage=new MutationObserver(ms=>{
      for(const m of ms) for(const n of m.removedNodes) refs.forEach((r,i)=>{if(n.contains(r)) removed.push(selectors[i]);});
    });
    watchPage.observe(document.body,{subtree:true,childList:true});
  });
  // Six idle HTTP/1.1 long polls used to starve the command until a 20s timeout.
  const peers=await Promise.all(Array.from({length:5},()=>p.context().newPage()));
  try {
    await Promise.all(peers.map(open));
    await p.bringToFront();
    await p.getByRole('button',{name:/Run cell/}).click();
    await p.getByText('⇒ 42',{exact:true}).first().waitFor({timeout:10000});
    console.log('Six tabs can observe without blocking cell execution');
  } finally {
    await Promise.all(peers.map(peer=>peer.close()));
  }
  const chart = p.locator('.notebook-page .notebook-report');
  assert.equal(await chart.getByRole('cell',{name:'Ready'}).innerText(),'Ready');
  assert.equal(await chart.locator('.report-track div').last().evaluate(el=>el.style.width),'5%');
  const scratch=p.locator('.cm-content[aria-label="Scratch Clojure"]');await scratch.click();await p.keyboard.insertText('(inc x)');await scratch.press('Control+Enter');
  await p.locator('summary').filter({hasText:'(inc x)'}).first().click();
  await p.getByText('⇒ 41',{exact:true}).first().waitFor();
  assert.deepEqual(await p.evaluate(()=>{watchPage.disconnect();return removed}),[]);
  assert.ok(await p.locator('.notebook details').first().evaluate(el=>el.open));
  console.log("Inline editing, autosave, stable cell and REPL DOM passed");

  const listPath='Experiments/Outline.md';
  const outline='# Outline\n\n- First\n- Next\n  - Child';
  const [save]=mcp([['save-file',{...ref,basis:result.head,path:listPath,text:outline,command:require('crypto').randomUUID()}]],true);
  assert.ok(save.receipt,JSON.stringify(save));
  await p.goto(origin+'/?workspace=memory.studio!!'+encodeURIComponent(listPath));
  await p.getByText('Next',{exact:true}).click();
  const list=p.locator('.source-editor[data-language="inline"] .cm-content');
  await list.press('Control+Home');await list.press('ArrowDown');await list.press('End');
  const lines=()=>list.locator('.cm-line').allTextContents();
  await list.press('Tab');
  assert.deepEqual(await lines(),['- First','  - Next','    - Child']);
  await list.press('Shift+Tab');
  assert.deepEqual(await lines(),['- First','- Next','  - Child']);
  await list.press('Control+End');await list.press('Enter');await p.keyboard.insertText('Another');
  assert.equal((await lines()).at(-1),'  - Another');
  await p.getByRole('button',{name:'Save file',exact:true}).click();
  await p.getByRole('button',{name:'Saved',exact:true}).waitFor();
  assert.equal(mcp([['files',{...ref,path:listPath}]],true)[0].document.text,outline+'\n  - Another');
  console.log('Outline subtree indent, outdent, continuation and source preservation passed');
  // Keep one draft while crossing a cell in both directions and following a link.
  const multi='Experiments/Sections.md';
  const original='# Sections\n\nSee [[Experiments/Calculation|calculation]] and `[[literal]]`.\n\n```clj\n(+ 1 2)\n```\n\nAfter the cell.\n';
  const [created]=mcp([['save-file',{...ref,path:multi,text:original,basis:mcp([['files',ref]],true)[0].head,
    command:require('crypto').randomUUID()}]],true);
  assert.ok(created.receipt);
  await p.goto(origin+'/?workspace=memory.studio!!'+encodeURIComponent(multi));
  const preview=p.locator('.saved-cell .cm-content');
  await preview.click();await code.press('Control+End');await p.keyboard.insertText(' ;; draft');
  await p.getByText('After the cell.',{exact:true}).click();
  await src.press('Control+End');await p.keyboard.insertText(' More.');
  await preview.click();
  assert.match(await code.innerText(),/;; draft/);
  await p.locator('.editable-prose').filter({hasText:'calculation'}).locator('p').click({position:{x:4,y:8}});
  await src.press('Control+Home');await p.keyboard.insertText('Before. ');
  const link=src.locator('.md-wiki');
  assert.equal(await link.count(),1);
  await link.click({modifiers:['Alt']});
  await src.waitFor();
  await link.click();
  await p.locator('.document-title h1').filter({hasText:'Test'}).waitFor();
  await p.goBack();
  await src.waitFor();
  await p.getByRole('button',{name:'Save file',exact:true}).click();
  await p.getByRole('button',{name:'Saved',exact:true}).waitFor();
  const expected=original.replace('See ','Before. See ').replace('(+ 1 2)','(+ 1 2) ;; draft').replace('After the cell.','After the cell. More.');
  assert.equal(mcp([['files',{...ref,path:multi}]],true)[0].document.text,expected);
  console.log('Direct code and prose editing, wiki navigation and draft restoration passed');

}

async function backToNote(p,ref) {
  const path='Experiments/Return.md';
  const call=(op,args)=>mcp([[op,{...ref,...args}]],true)[0];
  const text='# Return\n\n<!-- simmis:block '+require('crypto').randomUUID()+' -->\n\nVisible.\n\n<!-- /simmis:block -->\n';
  assert.ok(call('save-file',{basis:call('files',{}).head,command:require('crypto').randomUUID(),path,text}).receipt);
  await p.goto(origin+'/?workspace=memory.studio!!'+encodeURIComponent(path));
  const hit=name=>p.getByRole('button',{name,exact:true}).first().click();
  const menu=()=>p.locator('summary[aria-label="Document actions"]').first().click();
  const note=p.locator('.notebook-page');
  await menu();await hit('View source');
  await hit('Back to note'); await note.waitFor();
  await menu();await hit('View source');await menu();await hit('Edit file');await hit('Done');await note.waitFor();
  await note.locator('p').click();await hit('Markdown');await hit('Back to note');await note.waitFor();
  await menu();await hit('Edit file');
  const source=p.locator('.cm-content[aria-label="Markdown source"]');
  await source.press('Control+End');await source.press('Enter');await p.keyboard.insertText('New **thought**.');
  await hit('Back to note');
  await note.locator('strong').filter({hasText:'thought'}).waitFor();
  assert.doesNotMatch(await note.innerText(),/simmis:block/);
  await note.locator('p').first().click();
  await source.press('Control+End');await p.keyboard.insertText(' Edited.');
  await hit('Markdown');
  const raw=await p.locator('.source-editor[data-language=markdown]').getAttribute('data-source');
  assert.equal(raw,text.replace('Visible.','Visible. Edited.')+'\nNew **thought**.');
  assert.equal(call('files',{path}).document.text,text);
  await hit('Back to note'); await note.waitFor();await hit('Discard draft');
  await p.getByText('Visible.',{exact:true}).waitFor();
  console.log('Source preview, Done and unsaved Markdown round trips passed');
}

async function blocks(p,ref) {
  const call=(op,args)=>mcp([[op,{...ref,...args}]],true)[0];
  const read=path=>call('files',{path});
  const write=(op,args)=>{
    const result=call(op,{basis:call('files',{}).head, command:require('crypto').randomUUID(),...args});
    assert.ok(result.receipt,JSON.stringify(result));
  };
  const path='Blocks/Method.md', dest='Blocks/Results.md';
  const prefix='---\ntag: example # preserved\n---\n# Method\n\n';
  const text=prefix+'Measure carefully.\n\nOther text.';
  write('save-file',{path,text});
  write('save-file',{path:dest,text:'# Results\n\nTarget.'});
  if (!call('files',{}).files.some(f=>f.path==='Schema/managed.edn'))
    write('install-crm',{path:'Schema/managed.edn'});
  const go=file=>p.goto(origin+'/?workspace=memory.studio!!'+encodeURIComponent(file));
  await go(path);
  const button=name=>p.getByRole('button',{name,exact:true}).first();
  const hit=name=>button(name).click();
  const note=p.locator('.notebook-page');
  await p.getByRole('heading',{name:'Method',exact:true}).waitFor();
  assert.doesNotMatch(await note.innerText(),/tag: example/);
  await hit('Block actions');await hit('Make block');
  await button('Block details').waitFor();
  const id=read(path).document.sections.flatMap(s=>s.groups)[0];assert.ok(id);
  assert.equal(call('edit-block',{path,kind:'promote',position:0,basis:'empty',command:require('crypto').randomUUID()}).error,'stale');
  assert.doesNotMatch(await note.innerText(),/simmis:block/);
  await p.getByText('Measure carefully.',{exact:true}).click();
  const inline=note.locator('.cm-content');
  await inline.press('Control+End');await p.keyboard.insertText(' Yes.');
  assert.doesNotMatch(await inline.innerText(),/simmis:|Other text/);
  await hit('Save file');await hit('Done');
  const source=read(path).document.text;
  assert.ok(source.startsWith(prefix));assert.ok(source.includes(id));assert.ok(source.includes('carefully. Yes.'));
  await hit('Block details');
  await p.context().grantPermissions(['clipboard-read','clipboard-write'],{origin});
  await hit('Copy block reference');
  await p.waitForFunction(async id=>(await navigator.clipboard.readText())==='[[Blocks/Method.md#^'+id+'|block]]',id);
  await hit('Add block properties');
  await hit('Customer');
  await p.getByLabel('Party · Name',{exact:false}).fill('Demo customer');
  await hit('Save properties');
  await p.locator('.block-panel').waitFor({state:'hidden'});
  await hit('Block details');
  await button('Edit block properties').waitFor();
  const prior=call('knowledge',{identity:id});
  assert.equal(prior.root.file,path);
  await p.locator('.block-panel').getByText('Move block',{exact:true}).click();
  await p.getByLabel('Destination file').fill(dest);await hit('Move here');
  await p.locator('.block-panel').waitFor({state:'hidden'});
  assert.ok(read(dest).document.text.includes(id));assert.ok(!read(path).document.text.includes(id));
  assert.equal(call('files',{locate:id,'as-of':prior['published-at']}).document.path,path);
  assert.equal(call('files',{locate:id}).document.path,dest);
  await p.goto(origin+'/?workspace='+encodeURIComponent('memory.studio!'+prior.revision+'^'+id+'!'+dest));
  await p.getByText('Historical revision',{exact:true}).first().waitFor();
  await p.locator('.note-section[data-jump]').filter({hasText:'Measure carefully.'}).waitFor();
  await p.reload();
  await p.locator('.note-section[data-jump]').filter({hasText:'Measure carefully.'}).waitFor();
  await hit('Return to latest');
  await p.locator('.document-title').getByText('Results',{exact:true}).waitFor();
  const studio=mcp([['workspace',{room:'studio'}]],true)[0];
  const msg=studio.chat.at(-1).id;
  const execution=studio.executions[0].command;
  write('save-file',{path:'Blocks/Link.md',text:'Read [[Blocks/Results.md#^'+id+'|the method]].\n\n[See conversation](simmis:message/studio/'+msg+') [See receipt](simmis:execution/studio/'+execution+')'});
  await go('Blocks/Link.md');await hit('See conversation');
  await p.locator('[data-message="'+msg+'"].anchored').waitFor();
  await go('Blocks/Link.md');await hit('See receipt');
  await p.locator('.conversation > .room-source pre').first().waitFor();
  await go('Blocks/Link.md');await hit('the method');
  await p.locator('.note-section[data-jump]').filter({hasText:'Measure carefully.'}).waitFor();
  await hit('Block details');await hit('Edit block properties');
  assert.equal(await p.getByLabel('Party · Name',{exact:false}).inputValue(),'Demo customer');
  console.log('Source-preserving block editing, inherited properties, atomic move and reference navigation passed');
}

async function collaboration(page, restored) {
  const uuid = require('node:crypto').randomUUID;
  const call = (name,args={}) => mcp([[name,args]],true)[0];
  const click = name => page.getByRole('button',{name,exact:true}).first().click();
  const link = name => page.getByRole('link',{name,exact:true});
  const ready = name => page.getByRole('button',{name,exact:true}).first().waitFor();
  const title = 'Practice files';
  if (!restored) {
    await page.getByText('+ Add memory',{exact:true}).click();
    await page.getByLabel('Memory name').fill(title);
    await page.getByLabel('Parent Memory').selectOption('studio');
    await click('Create Memory');
  }
  await link(title).click();
  const {id, generation, parent} = call('rooms').owned.find(m => m.title === title);
  const ref = {memory:id,generation};
  assert.equal(parent,'studio');
  assert.equal(mcp([['files',ref]])[0].error,'denied');
  if (restored) {
    const {files} = call('files',ref);
    const record = files.find(f => f.path.startsWith('Records/'));
    assert.equal(call('files',{...ref,path:record.path}).document.form.values.client,'Priya Example');
    assert.equal(call('files',{...ref,path:'Types/project.md'}).document.table.rows[0].values.name[0],'Initial contact');
    assert.equal(call('files',{...ref,path:'Collections/Active clients.edn'}).document.domain.table.rows[0].title,'Elena Example');
    await page.locator('.file-tree').getByRole('button',{name:'Welcome.md'}).click();
    await page.locator('.reading-view .wiki-link').filter({hasText:'Team notes'}).waitFor();
    assert.equal(call('workspace',{room:'studio'}).chat.filter(m=>m.text.includes('Research plan')).length,1);
    console.log('Recovered standalone files, typed record and Guide turn');
    return;
  }
  const first = {command:uuid(),basis:'empty',path:'Notes.md',text:'Call back tomorrow.',...ref};
  const put = call('save-file',first);
  assert.ok(put.receipt, JSON.stringify(put));
  assert.deepEqual(put,call('save-file',first));
  assert.deepEqual(call('files',{...ref,'if-head':put.receipt.revision}),{'unchanged?':true});
  await ready('Notes.md');
  await click('New file');
  await page.getByLabel('File path').fill('Procedures/Welcome.md');
  await page.locator('.cm-content[aria-label="Markdown source"]').fill('Review [[Notes|Team notes]] and `[[Notes]]`');
  await click('Save file');
  await page.locator('.reading-view .wiki-link').filter({hasText:'Team notes'}).waitFor();
  await click('Browse '+title);
  const explorer = page.locator('.memory-explorer');
  const search = page.getByLabel('Find files in '+title);
  await search.fill('welcome');
  await search.press('Enter');
  await explorer.getByRole('button',{name:'Procedures/Welcome.md'}).click();
  await click('Clear file search');
  await click('Focus Procedures');
  await explorer.getByRole('button',{name:'Welcome.md'}).waitFor();
  await click('Browse '+title);
  assert.equal(await page.locator('.reading-view .wiki-link').count(),1);
  await click('Team notes');
  await page.getByText('Call back tomorrow.',{exact:true}).waitFor();
  await click('Document context');
  await page.locator('.context-body').getByRole('button',{name:'Procedures/Welcome.md'}).waitFor();
  await click('Document context');
  await page.getByText('Revision history',{exact:true}).click();
  await page.getByRole('button',{name:new RegExp(put.receipt.revision.slice(0,7))}).click();
  await page.getByText('Historical revision',{exact:true}).waitFor();
  await page.getByText('Call back tomorrow.',{exact:true}).waitFor();
  assert.equal(await page.getByRole('button',{name:'Edit file'}).count(),0);
  await click('Return to latest');
  await click('All files');
  await page.locator('.file-browser summary').filter({hasText:/^Schemas$/}).click();
  await click('New form template');
  await click('Save file');
  await page.getByLabel('Client').fill('Priya Example');
  await page.getByLabel('Stage').selectOption('In review');
  await click('Create record');
  await ready('Save record');
  assert.equal(await page.getByLabel('Client').inputValue(),'Priya Example');
  await click('All files');
  await page.locator('.file-browser summary').filter({hasText:/^Schemas$/}).click();
  await page.getByText('New type',{exact:true}).click();
  await page.getByLabel('Type name').fill('Project');
  await page.getByLabel('Type key').fill('project');
  await click('Create type');
  await page.getByText('+ Add property',{exact:true}).click();
  await page.getByLabel('Property label').fill('Related note');
  await page.getByLabel('Property key').fill('related');
  await page.getByLabel('Property kind').selectOption('ref');
  await click('Add property');
  await page.getByLabel('Related note',{exact:true}).waitFor();
  await click('All files');
  await page.locator('.file-tree').getByRole('button',{name:'Notes.md',exact:true}).click();
  await page.getByText('Assign properties',{exact:true}).click();
  await page.getByLabel('Page type').selectOption('Types/project.md');
  await page.getByLabel('Name',{exact:true}).fill('Initial contact');
  await page.getByLabel('Related note',{exact:true}).fill('Procedures/Welcome.md');
  await click('Apply properties');
  await ready('Save properties');
  await page.getByText('Call back tomorrow.',{exact:true}).waitFor();
  const query = {...ref,path:'Types/project.md',property:'related',equals:'Procedures/Welcome.md'};
  assert.equal(call('files',query).document.table.rows[0].path,'Notes.md');
  await click('All files');
  await page.locator('.file-tree').getByRole('button',{name:'project.md',exact:true}).click();
  await page.locator('.property-table').getByRole('button',{name:'Notes.md'}).waitFor();
  console.log('Created a type, extended its schema, typed a Markdown page and queried its relation through MCP');
  await click('All files');
  await page.locator('.file-browser summary').filter({hasText:/^Schemas$/}).click();
  await click('Set up CRM');
  await page.getByText('Customize Person',{exact:true}).click();
  await page.getByLabel('Property or role key').fill('preferred-language');
  await click('Add to schema');
  await page.getByLabel('Collection property').locator('option').filter({hasText:'Preferred language'}).waitFor({state:'attached'});
  await click('Customer');
  await click('New record');
  await click('Partner');
  await page.getByLabel('Party · Name').fill('Elena Example');
  await page.getByLabel('Person · Email').fill('elena@example.test');
  await page.getByLabel('Customer · Status').fill('Active');
  await page.getByLabel('Partner · Status').fill('Trial');
  await page.getByLabel('Record notes').fill('See [[Notes]]');
  await click('Save record');
  await page.getByRole('heading',{name:'Elena Example'}).waitFor();
  await page.locator('.collection-card .wiki-link').filter({hasText:'Notes'}).waitFor();
  await click('Contacts & matters');
  await click('Customer');
  await page.getByLabel('Collection property').selectOption({label:'Customer · Status'});
  await page.getByLabel('Match value').fill('Active');
  await click('Filter');
  await ready('Reset');
  await page.getByLabel('View name').fill('Active clients');
  await click('Save view');
  await page.waitForURL(/Collections/);
  await click('Elena Example');
  await page.getByText('elena@example.test',{exact:true}).waitFor();
  await click('Contacts & matters');
  await click('Matter');
  await click('New record');
  await page.getByLabel('Matter · Title').fill('Initial assessment');
  await page.getByLabel('Search references').fill('Elena');
  await click('Search references');
  await page.getByLabel('Matter · Client').selectOption({index:1});
  await click('Save record');
  await page.getByRole('heading',{name:'Initial assessment'}).waitFor();
  await click('Elena Example');
  await page.getByRole('heading',{name:'Elena Example'}).waitFor();
  await page.locator('.collection-card .wiki-link').filter({hasText:'Notes'}).waitFor();
  const managed = call('files',{...ref,path:'Collections/Active clients.edn'}).document.domain;
  assert.equal(managed.table.rows[0].title,'Elena Example');
  const person = 'Entities/'+managed.table.rows[0].id+'.md';
  assert.equal(call('files',{...ref,path:person}).document.incoming[0].field,'Client');
  assert.equal(mcp([['files',{...ref,path:person}]])[0].error,'denied');
  console.log('Managed CRM record, saved customer table, linked matter and MCP evidence passed');
  const attach = mode => call('link-memory',{command:uuid(),memory:id,destination:'studio',
      mode,basis:call('rooms').version});
  assert.ok(attach('attach').receipt);
  const path = call('rooms').directory.find(r=>r.id==='studio').memories.find(m=>m.id===id);
  const via = {room:'studio', memory:id, generation:path.generation};
  assert.equal(call('save-file',{...first,...via,command:uuid()}).error,'denied');
  await link(title+' · Research studio').click();
  await ready('Notes.md');
  assert.equal(await page.getByRole('button',{name:'New file',exact:true}).count(),0);
  await page.locator('.file-tree').getByRole('button',{name:'Notes.md',exact:true}).click();
  await page.getByText('Call back tomorrow.',{exact:true}).waitFor();
  assert.equal(await page.getByRole('button',{name:'Edit file'}).count(),0);
  await page.getByLabel('Document actions').click();
  await click('Discuss revision');
  assert.match(await page.getByLabel('Team message').inputValue(),/^simmis:memory\//);
  await click('Post message');
  await click('Open revision · Notes.md');
  await page.getByText('Historical revision',{exact:true}).waitFor();
  assert.ok(attach('detach').receipt);
  await link(title+' · Research studio').waitFor({state:'detached'});
  assert.equal(call('files',{...via,'if-head':put.receipt.revision}).error,'denied');
  assert.equal(call('files',ref).files.length,9);
  console.log('Standalone ownership, typed forms, Markdown history, wiki and read-only mounts passed');
  await link('Research studio').click();
  const context = page.getByRole('button',{name:'Room context',exact:true}).first();
  if ((await context.getAttribute('aria-expanded')) !== 'true') await context.click();
  await click('Inspect Guide');
  await page.locator('.room-source pre').filter({hasText:'room/commit'}).waitFor();
  const source = call('source',{room:'studio'});
  assert.ok(source.files.includes('user.clj'));
  await page.getByText(/Room source ·/).click();
  await click('user.clj');
  await page.locator('.room-source pre').filter({hasText:call('source',{room:'studio',path:'user.clj',revision:source.revision}).text.slice(0,20)}).waitFor();
  await page.getByText('Guide checklist',{exact:true}).first().click();
  await page.getByLabel('Required checklist keys').first().fill('contact summary');
  page.once('dialog', dialog=>dialog.accept());
  await click('Review checklist');
  await page.getByText('Try @guide check contact summary',{exact:true}).first().waitFor();
  await click('Pause Guide');
  await ready('Enable Guide');
  assert.equal(call('post',{room:'studio',command:uuid(),text:'@guide help'}).error,'paused');
  await click('Enable Guide');
  await ready('Pause Guide');
  await context.click();
  await page.getByLabel('Team message').fill('@gu');
  await page.getByLabel('Team message').press('Enter');
  assert.equal(await page.getByLabel('Team message').inputValue(),'@guide ');
  await page.getByLabel('Team message').fill('/res');
  await page.getByLabel('Team message').press('Enter');
  assert.equal(await page.getByLabel('Team message').inputValue(),'@guide research ');
  await page.getByLabel('Team message').fill('@guide research callback delays');
  await click('Post message');
  await page.getByText(/Research plan — callback delays/).first().waitFor();
  await page.getByText('Guide activity',{exact:true}).first().click();
  await page.getByText(/0 model calls/).first().waitFor();
  await ready('Inspect program');
  await click('Duplicate Research studio');
  const threadAction = page.getByRole('button',{name:'View thread'}).first();
  const actions = threadAction.locator('..');
  assert.equal(await page.locator('.conversation-scroll').getByText(/no model cost/).count(),0);
  await threadAction.focus();
  assert.equal(await actions.evaluate(el=>getComputedStyle(el).opacity),'1');
  await threadAction.evaluate(el=>el.blur());
  await page.mouse.move(0,0);
  assert.equal(await actions.evaluate(el=>getComputedStyle(el).opacity),'0');
  await actions.locator('..').hover();
  await threadAction.click();
  await ready('Latest in room');
  assert.equal(await page.getByRole('button',{name:'Latest in room'}).count(),1);
  const threadPane = page.locator('section.column').filter({has:page.locator('.thread-root')});
  const rootText = await threadPane.locator('.thread-root p').innerText();
  await threadPane.getByLabel('Team message').fill('Implicit thread reply');
  await threadPane.getByRole('button',{name:'Post message'}).click();
  await threadPane.getByText('Implicit thread reply',{exact:true}).waitFor();
  const messages = call('workspace',{room:'studio'}).chat;
  assert.equal(messages.find(m=>m.text==='Implicit thread reply').reply, messages.find(m=>m.text===rootText).id);
  await click('Latest in room');
  await click('Join columns');
  console.log('Room source, inspected SCI Guide, pause, research and independent thread panes passed');
}

async function sharedMemory(page, restored) {
  const link = name => page.getByRole('link', {name,exact:true});
  const click = name => page.getByRole('button', {name,exact:true}).first().click();
  const [before] = mcp([['rooms',{}]],true);
  if (!restored) {
    await page.getByText('+ Add team',{exact:true}).click();
    assert.equal(await page.getByLabel('Parent room').inputValue(),'');
    await click('Add child under Team room');
    await page.getByLabel('Parent room').locator('option[value=team]:checked').waitFor({state:'attached'});
    assert.equal(await page.getByLabel('Parent room').inputValue(),'team');
    await page.getByLabel('Room name').fill('Case review');
    await click('Create room');
  }
  await link('Case review').waitFor();
  const [roster] = mcp([['rooms',{}]],true);
  const room = roster.directory.find(r => r.title === 'Case review').id;
  const child = roster.directory.find(r=>r.id===room);
  assert.equal(child.parent,'team');
  assert.notEqual(child.native,room);
  assert.equal(child.memories.find(m=>m['native?']).id,child.native);
  await page.locator('.room-children').getByRole('link',{name:'Case review',exact:true}).waitFor();
  assert.equal(roster.rooms.length,4);
  const [visible, forbidden] = mcp([['rooms',{}],['workspace',{room}]]);
  assert.deepEqual(visible.rooms,['team',visible.directory.find(r=>r['personal?']).id]);
  assert.equal(forbidden.error,'denied');
  if (restored) {
    assert.equal(child.memories.length,2);
    const shared = roster.directory.find(r=>r.id==='studio').memories.find(m=>m.id===child.native);
    assert.equal(shared['read-only?'],true);
    const [document] = mcp([['document',{room:'studio',memory:shared.id,generation:shared.generation}]],true);
    assert.match(document.page,/working notes/);
    await link('Memory · Case review').click();
    await page.getByText('Read only · shared from another room').waitFor();
    return;
  }
  const [again,receipt] = mcp([['create-room',{command:room,title:'Case review',parent:'team',basis:before.version}],
                               ['receipt',{command:room,room:'studio'}]],true);
  assert.equal(again.receipt.command,room);
  assert.equal(receipt.recorded,true);
  assert.equal(again.receipt.native,child.native);
  const [wrong, missing, own] = mcp([
    ['create-room',{command:room,title:'Case review',parent:'studio',basis:before.version}],
    ['create-room',{command:require('node:crypto').randomUUID(),title:'Orphan',parent:'missing',basis:roster.version}],
    ['document',{room,memory:child.native,generation:child.memories[0].generation}]],true);
  assert.equal(wrong.error,'conflict');
  assert.equal(missing.error,'denied');
  assert.match(own.page,/working notes/);
  await link('Case review notes').click();
  await click('Document context');
  await page.locator('.context-body').getByRole('button',{name:'Case review',exact:true}).waitFor();
  await click('Document context');
  await link('Case review').click();
  await click('Room context');
  await click('Dock below');
  await page.getByRole('separator',{name:'Context height'}).waitFor();
  await click('Dock at right');
  await page.getByRole('separator',{name:'Context height'}).waitFor({state:'hidden'});
  await click('Attach from Team room · read only');
  await click('Use Memory by default');
  await page.locator('.path-row').filter({hasText:'Memory'}).getByText('Default',{exact:true}).waitFor();
  await click('Open checklist');
  await page.getByText('Read only · shared from another room').waitFor();
  assert.equal(await page.getByLabel('Checklist revision').count(),0);
  const [current] = mcp([['rooms',{}]],true);
  const path = current.directory.find(r=>r.id===room).memories.find(m=>m.id==='team');
  const args = {room,memory:'team',generation:path.generation};
  const [read] = mcp([['document',args]],true);
  assert.equal(read.page,'Confirm the callback time before assessment.');
  assert.equal(mcp([['document',args]])[0].error,'denied');
  await click('Pin Memory · Case review');
  await link('Case review').click();
  await click('Detach Memory');
  await link('Memory · Case review').waitFor({state:'detached'});
  await page.getByRole('button',{name:'Unpin Memory · Case review'}).waitFor({state:'detached'});
  await click('Attach from Team room · read only');
  await link('Memory · Case review').waitFor();
  assert.equal(mcp([['document',args]],true)[0].error,'stale');
  await link('Memory').click();
  await page.getByLabel('Checklist revision').waitFor();
  await click('Duplicate Memory');
  await click('Duplicate Memory · 2');
  assert.equal(await page.locator('section.column').count(),3);
  const toggles = page.getByRole('button',{name:'Document context',exact:true});
  await toggles.first().click();
  await toggles.last().click();
  assert.equal(await page.locator('.context-body').count(),2);
  await page.reload();
  await page.locator('.context-body').nth(1).waitFor();
  assert.equal(await page.locator('section.column').count(),3);
  await click('Join columns');
  const [latest] = mcp([['rooms',{}]],true);
  const [attached] = mcp([['link-memory',{command:require('node:crypto').randomUUID(),
    destination:'studio',memory:child.native,mode:'attach',basis:latest.version}]],true);
  assert.equal(attached.receipt.memory,child.native);
  console.log('Private creation, MCP replay, explicit sharing, grant changes and three columns passed');
}

async function checkAssignmentPanel(page) {
  const settings = page.locator('.assignment').filter({hasText: '@mira'}).first();
  const sizes = await settings.evaluate(el => {
    const dock = el.closest('.context-body');
    return {overflow: dock.scrollWidth - dock.clientWidth,
            controls: Array.from(el.querySelectorAll('select'), s => s.offsetHeight)};
  });
  assert.ok(sizes.overflow <= 1, 'Room controls fit the context dock');
  assert.equal(sizes.controls.length, 2);
  assert.ok(sizes.controls.every(h => h > 0 && h <= 44), 'Selectors stay on one line');
}

async function studioRun(page, restored) {
  const room = 'studio';
  const call = (name,args) => mcp([[name,{room,...args}]],true)[0];
  if (!restored) {
    const view = call('workspace',{});
    const agent = view.agents.find(a=>a.handle==='@mira').id;
    assert.equal(view.models.microdollars,10000000);
    assert.deepEqual(view.models.routes,['rehearsal']);
    assert.equal(view.agents.find(a=>a.id===agent).policy,'contextual');
    await page.getByRole('link',{name:'Research studio',exact:true}).click();
    assert.equal(await page.getByLabel('Send as',{exact:true}).count(),0);
    await page.getByRole('button',{name:'Mira',exact:true}).click();
    assert.equal(await page.getByText('Room message',{exact:true}).count(),0);
    await page.getByText('Instructions',{exact:true}).click();
    await checkAssignmentPanel(page);
    await page.getByLabel('Room instructions for @mira').fill('Always include units.');
    await page.getByLabel('Allow SCI proposals for review').check();
    await page.getByRole('button',{name:'Save and start fresh'}).click();
    await page.getByLabel('Room instructions for @mira').waitFor({state:'hidden'});
    const changed=call('workspace',{}).agents.find(a=>a.id===agent);
    assert.equal(changed.instructions,'Always include units.');
    assert.equal(changed.proposals,true);
    await page.getByText('Personal REPL',{exact:true}).click();
    await page.getByLabel('Interpreter',{exact:true}).selectOption(agent);
    await page.getByText(/Changes @mira/).waitFor();
    await page.getByText('One-off request',{exact:true}).click();
    await page.getByRole('button',{name:'@mira · Local rehearsal',exact:true}).click();
    const detached = view.chat.find(x=>x.text.startsWith('simmis:memory/')).text.trim();
    assert.equal(call('ask-model',{agent,route:'rehearsal',text:'Check',citation:detached,
      command:require('node:crypto').randomUUID()}).error,'denied');
    const {generation}=mcp([['rooms',{}]],true)[0].directory.find(r=>r.id==='studio').memories.find(m=>m.id==='studio');
    const {head}=call('files',{memory:'studio',generation});
    const citation='simmis:memory/studio/'+generation+'/'+head+'/Experiments%2FCalculation.md';
    await page.getByLabel('Team message').fill('Compare these fictional hypotheses '+citation);
    await page.getByLabel('File access',{exact:true}).selectOption(citation);
    await page.getByRole('button',{name:'Run model',exact:true}).click();
    await page.getByText(/Local rehearsal. Nothing was charged. No prompt left/).first().waitFor();
    await page.getByText(/completed.*wallet closed/).first().waitFor();
  }
  const {models} = call('workspace',{});
  assert.equal(models.microdollars,10000000);
  assert.equal(models.runs.length,1);
  const receipt=call('model-run',{run:models.runs[0].run}).run;
  assert.ok(receipt.source.path);
  assert.equal(receipt.status,'completed');
  assert.equal(receipt['settled?'],true);
  assert.equal(receipt.charged,0);
  assert.equal(receipt['published?'],true);
  console.log('Studio Run, settled wallet and MCP history passed');
}

async function assistants(page, restored) {
  const personal = reviewer => mcp([['rooms',{}]],reviewer)[0].directory.find(r=>r['personal?']);
  const mine = personal(true), peer = personal(false);
  assert.notEqual(mine.id,peer.id);
  assert.notEqual(mine.native,peer.native);
  for (const [reviewer,other] of [[true,peer],[false,mine]]) {
    const [forbidden, notes] = mcp([['workspace',{room:other.id}],
      ['files',{room:other.id,memory:other.native,generation:other.memories[0].generation}]],reviewer);
    assert.equal(forbidden.error,'denied');
    assert.equal(notes.error,'denied');
  }
  await page.getByRole('link',{name:'My assistants',exact:true}).click();
  if (!restored) {
    await page.getByRole('button',{name:'Room context',exact:true}).click();
    await page.getByText('Add an agent',{exact:true}).click();
    await page.getByLabel('Agent name').fill('Ada');
    await page.getByLabel('Agent handle').fill('ada');
    await page.getByLabel('Agent persona').selectOption('reviewer');
    await page.getByRole('button',{name:'Add agent',exact:true}).click();
    await page.getByLabel('Response policy for @ada').waitFor();
    await page.getByRole('button',{name:'Room context',exact:true}).click();
    const input=page.getByLabel('Team message');
    await input.fill('Can you summarize the meeting?');
    await input.press('Enter');
    await page.getByRole('button',{name:'Rehearse with @var'}).click();
    await page.getByText(/completed.*wallet closed/).first().waitFor();
    await page.getByRole('button',{name:'Vár',exact:true}).click();
    await page.getByLabel('Direct reply model for @var').selectOption('rehearsal');
    await page.waitForFunction(()=>document.querySelector('[aria-label="Direct reply model for @var"]')?.value==='rehearsal');
    await page.getByRole('button',{name:'Room context',exact:true}).click();
    await input.fill('@var review my meeting notes');
    await page.getByRole('button',{name:'Send to Vár'}).waitFor();
    await input.press('Enter');
    await page.locator('.conversation-scroll').getByText(/Local rehearsal. Nothing was charged/).nth(1).waitFor();
    await page.getByText(/completed.*wallet closed/).first().waitFor();
    await input.fill('Please @typo check');
    await input.press('Enter');
    await page.getByText(/Action refused · unknown-mention/).first().waitFor();
    await input.fill('Please @ad');
    await input.press('Enter');
    assert.equal(await input.inputValue(),'Please @ada ');
    await input.fill('Please @ada review the draft');
    await input.press('Enter');
  }
  await page.locator('.conversation-scroll').getByText('Ada',{exact:true}).waitFor();
  await page.getByRole('button',{name:'Vár',exact:true}).waitFor();
  const workspace = (r,admin) => mcp([['workspace',{room:r.id}]],admin)[0];
  assert.equal(workspace(mine,true).chat.length,6);
  assert.equal(workspace(mine,true).agents.find(a=>a.handle==='@var').route,'rehearsal');
  assert.equal(workspace(mine,true).models.microdollars,10000000);
  const theirs = workspace(peer,false);
  assert.equal(theirs.chat.length,0);
  assert.equal(theirs.agents.filter(a=>a.handle==='@var').length,1);
  assert.equal(theirs.agents.some(a=>a.handle==='@ada'),false);
  if (!restored) {
    const command = () => require('node:crypto').randomUUID();
    const change = {agent:theirs.agents.find(a=>a.handle==='@var').id,basis:theirs['agent-version'],policy:'manual'};
    const [denied,changed] = mcp([['set-agent',{...change,room:'team',command:command()}],
                                 ['set-agent',{...change,room:peer.id,command:command()}]]);
    assert.equal(denied.error,'denied');
    assert.ok(changed.receipt);
  }
  assert.equal(workspace(peer,false).agents.find(a=>a.handle==='@var').policy,'manual');
  assert.equal(workspace(mine,true).agents.find(a=>a.handle==='@var').policy,'contextual');
  console.log('Per-user assistants, mention completion and selective local reply passed');
}

async function team(context, page, button, restored) {
  const nav = (p, name) => p.getByRole('link',{name,exact:true}).click();
  const checklist = 'Confirm the callback time before assessment.';
  const privateNote = 'Private hypothesis 17';
  await nav(page, 'Research studio');
  if (!restored) {
    await page.getByLabel('Team message').fill(privateNote);
    await button('Post message').click();
    await page.getByText(privateNote,{exact:true}).waitFor();
    await button('Open checklist').click();
    await button('Duplicate Studio notes').click();
    const drafts = page.getByLabel('Checklist revision');
    await page.locator('section.column[aria-label="Studio notes · 2"]').waitFor();
    await drafts.nth(1).waitFor();
    await drafts.first().fill('First draft');
    await drafts.last().fill('Second draft');
    assert.deepEqual(await drafts.evaluateAll(fields => fields.map(f => f.value)), ['First draft', 'Second draft']);
    await drafts.first().evaluate(f => {f.setSelectionRange(1, 4); window.movingEditor = f;});
    await button('Swap columns').click();
    await page.locator('section.column:first-child[aria-label="Studio notes · 2"]').waitFor();
    assert.equal(await drafts.first().inputValue(),'Second draft');
    assert.equal(await drafts.last().inputValue(),'First draft');
    assert.deepEqual(await drafts.last().evaluate(f => [f === window.movingEditor, f.selectionStart, f.selectionEnd]),
                     [true, 1, 4]);
    const tabs = page.locator('.tab-bar .tab.active');
    await tabs.first().dragTo(tabs.last());
    await page.locator('section.column:first-child[aria-label="Studio notes"]').waitFor();
    assert.equal(await drafts.first().inputValue(),'First draft');
    await page.getByText('Document context', {exact:true}).first().click();
    await button('Open conversation').waitFor();
    await page.getByRole('button',{name:'Document context',exact:true}).last().click();
    assert.equal(await page.locator('.context-body').count(),2);
    const heights = page.getByRole('separator',{name:'Context height'});
    await heights.first().press('ArrowUp');
    await page.locator('.context-divider[aria-valuenow="41"]').waitFor();
    assert.equal(await heights.last().getAttribute('aria-valuenow'),'36');
    await page.setViewportSize({width:390,height:800});
    await button('Menu').click();
    await page.getByRole('link',{name:'Intake',exact:true}).waitFor();
    await button('Close menu').press('Escape');
    await button('Menu').waitFor();
    assert.ok(await page.locator('.column .team-view').evaluateAll(nodes =>
      nodes.length===2 && nodes.every(n=>n.clientHeight>220)));
    await page.getByRole('button',{name:'Document context',exact:true}).first().press('Escape');
    await page.locator('.context-body').nth(1).waitFor({state:'detached'});
    await page.setViewportSize({width:1420,height:980});
    await button('Join columns').click();
  } else {
    await page.getByText(privateNote,{exact:true}).waitFor();
  }
  const [studio] = mcp([['workspace',{room:'studio'}]],true);
  assert.equal(studio.chat.length,restored ? 7 : 1);
  if (restored) {
    const [,citation,question,answer,reply] = studio.chat;
    assert.equal(reply.text,'Implicit thread reply');
    assert.equal(reply.reply,question.id);
    assert.equal(reply.thread,question.id);
    assert.match(citation.text,/^simmis:memory\//);
    assert.equal(question.text,'@guide research callback delays');
    assert.equal(answer.reply,question.id);
    assert.equal(answer.author,'Guide · local');
  }
  assert.equal(studio.chat[0].text,privateNote);
  const [roster, refused, teamView] = mcp([['rooms',{}],['workspace',{room:'studio'}],['workspace',{}]]);
  assert.deepEqual(roster.rooms,['team',roster.directory.find(r=>r['personal?']).id]);
  assert.equal(refused.error,'denied');
  assert.ok(!JSON.stringify(teamView).includes(privateNote));
  console.log('Private studio, independent drafts and scoped MCP access passed');
  await nav(page, 'Team room');
  if (!restored) {
    const colleague = fs.readFileSync(home + '/simmis/team-desktop/colleague.edn', 'utf8');
    const peer = await context.newPage();
    await peer.goto(origin + '/?workspace=room');
    await peer.locator('#login-email').fill('colleague@example.invalid');
    await peer.locator('#login-password').fill(colleague.match(/:password "([^"]+)"/)[1]);
    await peer.getByText('Sign in', {exact:true}).click();
    await peer.getByLabel('Team message').waitFor();
    assert.equal(await peer.getByRole('link',{name:'Research studio'}).count(), 0);
    await peer.getByRole("button",{name:"Close Intake",exact:true}).click();
    await peer.getByRole("button",{name:"Close Intake",exact:true}).waitFor({state:"detached"});
    // Restore an unauthorized deep link over a saved team tab. Reconciliation
    // must retire the old subscription and resume the surviving room.
    await peer.goto(origin + '/?workspace=room.studio');
    await peer.reload();
    await peer.getByLabel('Team message').waitFor();
    assert.equal(await peer.getByText(privateNote,{exact:true}).count(), 0);
    await peer.route('**/command', async route => {
      const response = await route.fetch();
      assert.equal(response.status(), 200);
      await route.abort();
    }, {times:1});
    await peer.getByLabel('Team message').fill('Can we confirm callback times?');
    await peer.getByText('Post message', {exact:true}).click();
    await page.getByText('Can we confirm callback times?', {exact:true}).waitFor();
    await peer.getByText('Retry post', {exact:true}).waitFor();
    await peer.getByRole('button', {name:'Sign out',exact:true}).click();
    await peer.locator('#login-email').fill('colleague@example.invalid');
    await peer.locator('#login-password').fill(colleague.match(/:password "([^"]+)"/)[1]);
    await peer.getByText('Sign in', {exact:true}).click();
    await peer.getByText('Check interrupted command', {exact:true}).click();
    await peer.getByText('The interrupted command was recorded.').waitFor();
    await nav(peer, 'Memory');
    await peer.getByLabel('Checklist revision').fill(checklist);
    await peer.getByText('Propose revision', {exact:true}).click();
    await nav(page, 'Memory');
    await button('Approve proposal').click();
    await peer.locator('.team-note').filter({hasText:checklist}).first().waitFor();
    assert.equal(await peer.getByText('Approve proposal', {exact:true}).count(), 0);
    await peer.getByRole('button',{name:'Pin Memory',exact:true}).click();
    await nav(page, 'Team room');
    await button('Withdraw colleague access').click();
    await peer.locator('#login-email').waitFor();
    await button('Restore colleague access').click();
    await button('Withdraw colleague access').waitFor();
    await peer.close();
    console.log('Colleague chat, Memory proposal, approval and pinned withdrawal passed');
    await nav(page, 'Campaigns');
    assert.equal(mcp([['scorecard',{room:'studio'}]],true)[0].report,null);
    await button('Run comparison').click();
    await page.getByText(/^Scorecard /).waitFor({timeout:60000});
    await page.locator('summary').filter({hasText:'screened /'}).first().click();
    await page.getByText(/^Child Run /).first().waitFor();
    await button('Save €2,500').click();
    await nav(page, 'Research');
    await button('Reject proposal').click();
    await page.getByText('rejected by Intake reviewer').waitFor();
    await button('Branch comparison').click();
    await button('Save €3,750').click();
    await nav(page, 'Research');
  } else {
    await page.getByText('Can we confirm callback times?', {exact:true}).waitFor();
    await nav(page, 'Memory');
    await page.getByText(checklist, {exact:true}).first().waitFor();
    await nav(page, 'Research');
  }
  const [{report}] = mcp([['scorecard',{room:'studio'}]],true);
  assert.equal(report.attempts.length,6);
  assert.ok(report.attempts.some(a=>!a.passed));
  assert.equal(report.attempts.flatMap(a=>a.steps).filter(s=>s.id).length,3);
  await page.getByText('Branched from', {exact:false}).waitFor();
  const [snapshot] = mcp([['workspace', {}]]);
  assert.equal(snapshot.page, checklist);
  assert.equal(snapshot.experiments.length, 2);
  assert.equal(snapshot.experiments[0].parent, snapshot.experiments[1].command);
  assert.equal(snapshot.experiments[1].review.decision, 'rejected');
  if (restored) {
    await nav(page, 'Inbox');
    await button('Assess email').click();
    await button('Open enquiry').waitFor();
    const [duplicate, after] = mcp([['import', {}], ['workspace', {}]], true);
    assert.equal(duplicate.cases.filter(c => c.case === after.mail.case).length, 1);
    assert.equal(Number(after.units), Number(snapshot.units) - 1);
    await button('Open enquiry').click();
    await page.getByRole('button', {name:'Approve for follow-up',exact:true}).waitFor();
  }
  console.log('Campaign evidence, branching and MCP state agree');
}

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
  let disconnected = true;
  async function open(p) {
    await p.goto(origin + '/?workspace=intake');
    assert.equal(await p.locator('meta[name=dev-reviewer]').count(),0);
    const actor = config.match(/:actor "([^"]+)"/)[1];
    const status = await p.evaluate(async id => (await fetch('/login', {
      method:'POST', headers:{'Content-Type':'application/json'},
      body:JSON.stringify({'dev-reviewer':id})
    })).status,actor);
    assert.equal(status,401);
    await p.locator('#login-email').fill('intake@example.invalid');
    await p.locator('#login-password').fill(config.match(/:password "([^"]+)"/)[1]);
    await p.locator('#login-password').press('Enter');
    if (disconnected) {
      await p.getByText('Offline', {exact: true}).waitFor();
      disconnected = false;
    }
    await p.locator('.intake-editor').waitFor();
  }
  try {
    await page.route('**/observe', route => disconnected ? route.abort() : route.continue());
    await open(page);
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
      const args = Object.fromEntries([...commands[0].matchAll(/:(case|revision|command) "([^"]+)"/g)].map(m => [m[1], m[2]]));
      const [retry, conflict] = mcp([['decide', {...args, decision:'approved'}],
                                     ['decide', {...args, decision:'rejected'}]], true);
      assert.equal(retry.receipt.command, args.command);
      assert.equal(retry.receipt.decision, 'approved');
      assert.ok(['invalid', 'conflict'].includes(conflict.error));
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
    if (!await button('Join columns').count()) {
      await page.getByRole('link',{name:'History',exact:true}).click();
      await page.getByRole('link',{name:'Intake',exact:true}).click();
      await button('Split columns').click();
    }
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
    await team(context, page, button, process.argv.includes('--restore'));
    await sharedMemory(page, process.argv.includes('--restore'));
    await collaboration(page, process.argv.includes('--restore'));
    await notebook(page, process.argv.includes('--restore'), open);
    if (process.argv.includes('--restore')) await transcript(page);
    else {
      const studio={room:'studio',memory:'studio',generation:2};
      await blocks(page,studio);
      await backToNote(page,studio);
    }
    await studioRun(page,process.argv.includes('--restore'));
    await assistants(page,process.argv.includes('--restore'));
    if (process.argv.includes('--restore')) await assignmentDraft(page);
    await button('Sign out').click();
    await page.locator('#login-email').waitFor();
    assert.equal(await page.locator('.intake-editor').count(), 0);
    assert.deepEqual(errors, []);
    console.log('History, layout restoration, back navigation and sign-out passed');
  } finally {
    await browser.close();
  }
})().catch(e => {console.error(e.message.slice(0, 650)); process.exitCode = 1;});
