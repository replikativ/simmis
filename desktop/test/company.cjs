// The fictional company every browser test uses: an admin, a colleague who
// joined by invitation, a room they share and a room only the admin can open.
// It creates whatever is missing, so a restarted instance keeps its data.
const fs = require('node:fs');
const {execFileSync} = require('node:child_process');
const {randomUUID, randomBytes} = require('node:crypto');
const origin = 'http://127.0.0.1:' + (process.env.SIMMIS_DESKTOP_PORT || '47295');
const profile = (process.env.XDG_STATE_HOME || process.env.HOME + '/.local/state') + '/simmis/desktop/';
const account = file => {
  const text = fs.readFileSync(profile + file, 'utf8');
  return Object.fromEntries(['email','password'].map(k => [k, text.match(new RegExp(':' + k + ' "([^"]+)"'))[1]]));
};
const TEAM = '7ea00000-0000-4000-8000-000000000001', STUDIO = '57d10000-0000-4000-8000-000000000002';
const colleague = '0c011ea6-0000-4000-8000-000000000003';

// Calls the desktop over MCP as the colleague, or as the admin.
function mcp(calls, admin = false) {
  const messages = [
    {id:1, method:'initialize', params:{protocolVersion:'2025-11-25', capabilities:{}, clientInfo:{name:'desktop-test',version:'1'}}},
    {method:'notifications/initialized'},
    ...calls.map(([name, args], i) => ({id:i+2, method:'tools/call', params:{name:'simmis_' + name, arguments:args}}))
  ];
  const input = messages.map(m => JSON.stringify({jsonrpc:'2.0', ...m})).join('\n') + '\n';
  const output = execFileSync('./scripts/desktop-mcp.py', ['--account', profile + (admin ? 'account.edn' : 'colleague.edn')],
                              {input, encoding:'utf8'});
  const replies = output.trim().split('\n').map(line => JSON.parse(line));
  if (replies.length !== calls.length + 1) throw Error('Missing MCP replies');
  return replies.slice(1).map(r => r.result ? JSON.parse(r.result.content[0].text) : {error:r.error.message});
}

async function join(invitation, password) {
  const reply = await fetch(origin + '/join', {method:'POST', headers:{Origin:origin, 'Content-Type':'application/edn'},
    body:`{:invitation "${invitation}" :password "${password}"}`});
  if (reply.status !== 200) throw Error('Could not join (' + reply.status + ')');
}

async function company() {
  const must = replies => replies.forEach(r => {if (!r.receipt) throw Error('Setup refused: ' + r.error);});
  if (!fs.existsSync(profile + 'colleague.edn')) {
    const email = 'colleague@example.invalid', password = randomBytes(16).toString('hex');
    const [person] = mcp([['add-person',{command:colleague, name:'Team colleague', email}]], true);
    must([person]);
    await join(person.invitation, password);
    fs.writeFileSync(profile + 'colleague.edn', `{:email "${email}" :password "${password}"}\n`, {mode:0o600});
    must(mcp([['create-room',{command:TEAM, title:'Team room'}],
              ['create-room',{command:STUDIO, title:'Research studio'}],
              ['add-member',{command:randomUUID(), room:TEAM, person:colleague}],
              ['add-agent',{command:randomUUID(), room:STUDIO, basis:0, name:'Mira', handle:'mira',
                            persona:'researcher', policy:'contextual'}]], true));
  }
  const {directory} = mcp([['rooms',{}]], true)[0];
  const own = id => directory.find(r => r.id === id).memories.find(m => m['native?']);
  return {TEAM, STUDIO, TEAM_FILES:own(TEAM).id, STUDIO_FILES:own(STUDIO).id,
          GENERATION:own(STUDIO).generation, colleague};
}

module.exports = {origin, profile, account, mcp, company};
if (require.main === module) company().then(c => console.log(JSON.stringify(c)));
