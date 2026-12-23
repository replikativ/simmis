// Run only in the launcher's disposable profile. No live model or Git server.
const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const {install, scenarios} = require('../../runtime/examples/scenarios.cjs');
const mcp = require('../../runtime/examples/mcp.cjs');
const reviewer = (op,args) => {
  const [result] = mcp([[op,args]],true);
  assert.ok(!result.error, op + ': ' + result.error);
  return result;
};
const restore = process.argv.includes('--restore');
assert.equal(process.env.SIMMIS_SCENARIO_TEST, process.env.XDG_STATE_HOME);
assert.ok(process.env.SIMMIS_SCENARIO_TEST);
const rooms = () => reviewer('rooms', {});
const file = (ref,path) => reviewer('files',{...ref,path});
const wait = ms => new Promise(resolve => setTimeout(resolve,ms));

async function approveAfterDisconnect(ref,run,review) {
  const {chromium} = require('playwright-core');
  const initialHead = reviewer("files",ref).head;
  const {readFileSync} = require('node:fs');
  const account = readFileSync(process.env.XDG_STATE_HOME + '/simmis/team-desktop/account.edn','utf8');
  const browser = await chromium.launch({executablePath:process.env.CHROME_BIN});
  try {
    const page = await browser.newPage();
    const origin = 'http://127.0.0.1:' + process.env.SIMMIS_DESKTOP_PORT;
    await page.goto(origin);
    await page.locator('#login-email').fill(account.match(/:email "([^"]+)"/)[1]);
    await page.locator('#login-password').fill(account.match(/:password "([^"]+)"/)[1]);
    await page.getByRole('button',{name:'Sign in'}).click();
    await page.getByText('Online',{exact:true}).waitFor();
    await page.goto(origin + '/?workspace=room.' + ref.room + '!review:' + review);
    await page.route('**/command', async route => {
      assert.match(route.request().postData(), /:decide-workspace/);
      const committed = await route.fetch();
      assert.equal(committed.status(), 200);
      await route.abort();
    }, {times:1});
    await page.getByRole('button',{name:'Adopt changes'}).click();
    const retry = page.getByRole('button',{name:'Retry decide-workspace'});
    await retry.waitFor();
    const head = reviewer('files',ref).head;
    assert.notEqual(head,initialHead);
    const ack = reviewer('decide-workspace',{room:ref.room, run, review, command:review, decision:'approved'});
    assert.ok(ack.receipt);
    await retry.click();
    await retry.waitFor({state:'detached'});
    await page.getByText('Adopted',{exact:true}).first().waitFor();
    assert.equal(reviewer('files',ref).head,head);
  } finally {
    await browser.close();
  }
}

function exerciseSharing({memory,room},path) {
  const link = mode => reviewer('link-memory', {memory, destination:'team', mode,
    command:randomUUID(), basis:rooms().version});
  const membership = enabled => {
    const [{subject,basis}] = rooms().settings.memberships;
    reviewer('membership',{command:randomUUID(),subject,basis,relation:'direct',enabled});
  };
  link('attach');
  const [directory, source] = mcp([['rooms',{}],['workspace',{room}]]);
  assert.equal(source.error,'denied');
  const mount = directory.directory.find(r => r.id === 'team').memories.find(m => m.id === memory);
  assert.equal(mount.permission,'read');
  const read = () => mcp([['files',{memory,room:'team',generation:mount.generation,path}]])[0];
  assert.ok(read().document);
  membership(false);
  assert.equal(read().error,'denied');
  membership(true);
  assert.ok(read().document);
  link('detach');
  link('attach');
  assert.ok(['stale','denied'].includes(read().error));
  link('detach');
}

async function exercise(name) {
  const {run,title,...ref} = install(name,reviewer);
  const {room} = ref;
  const path = scenarios[name].files.at(-1);
  const page = file(ref,path);
  const {head} = page;
  assert.ok(page.backlinks.includes(scenarios[name].files[0]));
  assert.equal(page.backlinks.length, restore && name === "immigration" ? 2 : 1);
  if (name === 'juniper') {
    const {office} = file(ref,'Forecast.xlsx').document;
    assert.equal(office.format,'xlsx');
    assert.ok(office.rows.some(row => row.name === 'Stock!B8'),JSON.stringify(office.rows));
  }
  const reviews = rooms()['workspace-reviews'].filter(r => r.room === room);
  assert.equal(reviews.length, 1);
  const [{review,decision}] = reviews;
  assert.equal(reviews[0].run,run);
  const posts = () => reviewer('workspace',{room}).chat;
  const before = posts().length;
  assert.ok(before > 0);
  assert.equal(install(name,reviewer).room,room);
  assert.equal(posts().length, before);
  assert.equal(file(ref,path).head,head);
  const [hidden,denied,privateRoom] = mcp([['rooms',{}],['files',ref],['workspace',{room}]]);
  assert.ok(!hidden.rooms.includes(room));
  assert.equal(denied.error,'denied');
  assert.equal(privateRoom.error,'denied');

  if (!restore) {
    assert.equal(decision,null);
    if (name === 'juniper') exerciseSharing(ref,path);
    if (name !== 'immigration') {
      const command = randomUUID();
      reviewer('evaluate',{...ref,path,basis:head,unit:page.document.units[0].id,command});
      let execution;
      for (let i=0; i<100; i++) {
        execution = reviewer('execution',{room,command}).execution;
        if (execution?.status === 'complete') break;
        await wait(100);
      }
      assert.equal(execution.status,'complete');
      const table = execution.report.items[0];
      assert.deepEqual(name === 'juniper' ? table.rows[2] : table.rows[0],
                       name === 'juniper' ? [12,24,0,2,108] : ['Conservative',2,3]);
    }
    if (name === 'immigration') {
      assert.equal(reviewer('wiki',ref).rows.length,0);
      await approveAfterDisconnect(ref,run,review);
    }
    if (name === 'research') {
      const edit = {...ref,path,basis:head,text:'# Revised protocol\n\nSee [[Cases]].',command:randomUUID()};
      reviewer('save-file',edit);
      const [stale] = mcp([['save-file',{...edit,command:randomUUID(),text:'Older text'}]],true);
      assert.equal(stale.error,'stale');
    }
  }
  if (name === 'research') assert.match(file(ref,path).document.text,/Revised protocol/);
  if (name === 'immigration') {
    const record = reviewer('wiki',{...ref,path:reviews[0].paths[0]});
    assert.equal(record.values['party/name'],'Elena Example');
    if (restore) assert.equal(decision,'approved');
  }
  console.log(title,restore ? 'restored' : 'verified');
}
(async () => {
  for (const name of Object.keys(scenarios)) await exercise(name);
})().catch(e => {console.error(e);process.exitCode=1;});
