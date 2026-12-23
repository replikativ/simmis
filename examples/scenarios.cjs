// Fictional examples installed only on explicit request through the desktop MCP bridge.
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {createHash} = require('node:crypto');
const {session} = require('./mcp.cjs');

const scenarios = {
  juniper: {
    title: 'Juniper House', attachments: ['Forecast.xlsx'], files: ['Supplier.md', 'Stock.md'],
    message: 'The weekend order closes on Thursday. Run the table in Stock.md and review the proposed order. No order has been placed.',
    addition: '## Proposed order\n\nTwo trays cost $108 and bring stock to 24. At demand of 26 we would miss two sales. A third tray exceeds the $120 budget.'
  },
  immigration: {
    title: 'Maple Law · Intake', files: ['Questions.md', 'Intake.md'],
    message: 'Fictional consultation request. Review the proposed contact, then open Intake.md. Please keep unconfirmed details out of the case record.',
    contact: {roles: ['customer'], set: {'party/name': 'Elena Example', 'person/email': 'elena@example.invalid',
      'customer/status': 'Inquiry'}, card: ['customer/status'], body: 'Prefers calls after 4 pm Vancouver time. See [[Intake]].'}
  },
  research: {
    title: 'Research · Wiki evaluation', files: ['Cases.md', 'Protocol.md'],
    message: 'Both editors scored two out of three. Run Protocol.md, compare their mistakes with Cases.md and review the proposed scoring change.',
    addition: '## Proposed scoring change\n\nReport unnecessary edits and incomplete corrections separately. An editor that invents a change on case 2 should be distinguishable from one that misses the dependent total in case 3.'
  }
};

// Name-based UUIDs make a retry after a lost reply refer to the same operation.
function id(key) {
  const bytes = createHash('sha1').update(Buffer.from('6ba7b8119dad11d180b400c04fd430c8','hex'))
    .update('https://simm.is/examples/v1/' + key).digest().subarray(0, 16);
  bytes[6] = (bytes[6] & 15) | 80;
  bytes[8] = (bytes[8] & 63) | 128;
  return bytes.toString('hex').replace(/^(.{8})(.{4})(.{4})(.{4})(.*)$/, '$1-$2-$3-$4-$5');
}

async function install(name, invoke) {
  const example = scenarios[name];
  const roster = await invoke('rooms', {});
  const actor = roster.settings.personal.id;
  if (!actor) throw new Error('Missing account identity');
  const command = step => id(actor + '/' + name + '/' + step);
  const room = command('room');
  const recorded = async (room, command) => (await invoke('receipt', {room, command})).recorded;
  if (!await recorded(undefined, room)) {
    await invoke('create-room', {title: example.title, command: room});
  } else if (!roster.directory.some(r => r.id === room)) {
    await invoke('recover', {command: room});
  }
  const entry = (await invoke('rooms', {})).directory.find(r => r.id === room);
  const native = entry?.memories.find(m => m.id === entry.native && m['native?']);
  if (!native || native.permission !== 'write') throw new Error('Missing writable project Memory');
  const ref = {room, memory: native.id, generation: native.generation};
  const head = async () => (await invoke('files', ref)).head;
  const save = async (op, path, extra) => {
    const args = {...ref, command: command(path)};
    if (!(await invoke('file-receipt', args)).recorded) await invoke(op, {...args, path, basis: await head(), ...extra});
  };
  if (example.contact) await save('install-crm', 'Schema/managed.edn');
  const read = file => readFileSync(join(__dirname, 'scenarios', name, file));
  for (const path of [...example.files, ...(example.attachments || [])]) {
    await save('save-file', path, {base64: read(path).toString('base64'), 'create-only': true});
  }

  const run = command('proposal');
  if (!await recorded(room, run)) {
    const basis = await head();
    const path = example.files.at(-1);
    if (!example.contact && (await invoke('files', {...ref, path, revision:basis, compact:true})).document.text !== read(path).toString('utf8'))
      throw new Error('Example changed before proposal. Leaving it untouched.');
    const proposal = example.contact
      ? {kind:'create', path:'Entities/' + command('contact') + '.md', text: JSON.stringify(example.contact)}
      : {path, text: read(path).toString('utf8') + '\n' + example.addition + '\n'};
    await invoke('propose-file', {...ref, command:run, basis, ...proposal});
  }
  if (!await recorded(room, command('message')))
    await invoke('post', {room, command:command('message'), text:example.message});
  return {...ref, run, title:entry.title};
}

if (require.main === module) {
  const [name, ...rest] = process.argv.slice(2);
  if (rest.length || !(name === 'all' || Object.hasOwn(scenarios,name))) {
    console.error('Usage: node examples/scenarios.cjs juniper|immigration|research|all');
    process.exit(2);
  }
  session(process.env.SIMMIS_EXAMPLE_ACCOUNT, async invoke => {
    for (const key of name === 'all' ? Object.keys(scenarios) : [name]) {
      const result = await install(key,invoke);
      console.log(result.title + ' · ' + result.room);
    }
  }).catch(e => {console.error(e.message);process.exitCode=1;});
}
module.exports = {scenarios, install};
