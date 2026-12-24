// Only the disposable desktop rehearsal creates and approves example records.
const assert = require('node:assert/strict');
const {install,scenarios} = require('../scenarios.cjs');
const {company,mcp,profile} = require('../../desktop/test/company.cjs');
const {randomUUID} = require('node:crypto');
const {join} = require('node:path');
const restoring = process.argv.includes('--restore');
assert.ok(process.env.XDG_STATE_HOME);
assert.equal(process.env.SIMMIS_SCENARIO_TEST,process.env.XDG_STATE_HOME);
const {session} = require('../mcp.cjs');

async function exercise(name,call) {
  const {title,run,...ref} = await install(name,call);
  const {room} = ref;
  const path = scenarios[name].files.at(-1);
  const page = await call('files',{...ref,path});
  assert.ok(page.backlinks.includes(scenarios[name].files[0]));
  const [other] = mcp([['workspace',{room}]],true);
  assert.equal(other.error,'denied','instance administrator has no room membership');
  const proposals = (await call('rooms',{})).proposals.filter(p => p.room === room);
  assert.equal(proposals.length,1);
  assert.equal(proposals[0].id,run);
  const chat = async () => (await call('workspace',{room})).chat.length;
  const posts = await chat();
  assert.ok(posts > 0);
  assert.equal((await install(name,call)).room,room);
  assert.equal(await chat(),posts);
  assert.equal((await call('files',ref)).head,page.head);
  if (name === 'juniper') {
    const {office} = (await call('files',{...ref,path:'Forecast.xlsx'})).document;
    assert.ok(office.rows.some(row => row.name === 'Stock!B8'));
  }
  if (name === 'immigration') {
    const [{id,memory,tip,status,paths}] = proposals;
    if (!restoring) {
      assert.equal(status,'open');
      assert.equal((await call('wiki',ref)).rows.length,0);
      await call('decide-proposal',{memory,proposal:id,tip,decision:'accepted',command:randomUUID()});
    } else assert.equal(status,'accepted');
    assert.equal((await call('wiki',{...ref,path:paths[0]})).values['party/name'],'Elena Example');
  } else if (!restoring) {
    const command = randomUUID();
    await call('evaluate',{...ref,path,basis:page.head,unit:page.document.units[0].id,command});
    let result;
    for (let i=0; i<100; i++) {
      result = (await call('execution',{room,command})).execution;
      if (result?.status === 'complete') break;
      await new Promise(resolve => setTimeout(resolve,100));
    }
    assert.equal(result.status,'complete');
    const {rows} = result.report.items[0];
    if (name === 'juniper') assert.deepEqual(rows[2],[12,24,0,2,108]);
    else {
      assert.deepEqual(rows[0],['Conservative',2,3]);
      const edit = {...ref,path,basis:page.head,text:'# Revised protocol\n\nSee [[Cases]].',command:randomUUID()};
      await call('save-file',edit);
      const [stale] = mcp([['save-file',{...edit,command:randomUUID(),text:'Older text'}]]);
      assert.equal(stale.error,'stale');
    }
  } else if (name === 'research') assert.match(page.document.text,/Revised protocol/);
  console.log(title,restoring ? 'restored' : 'verified');
}

(async () => {
  if (!restoring) await company();
  await session(join(profile,'colleague.edn'),async call => {
    for (const name of Object.keys(scenarios)) await exercise(name,call);
  });
})().catch(e => {console.error(e);process.exitCode=1;});
