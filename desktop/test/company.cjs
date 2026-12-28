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

// Waits for the answer, unlike fetch, so that a test reads as a list of steps.
function post(path, data, token = '') {
  const out = execFileSync('curl', ['-s','-w','\n%{http_code}','-H','Origin: '+origin,'-H','Content-Type: application/json',
    '-H','Authorization: Bearer '+token,'--data-binary','@-',origin+path], {input:JSON.stringify(data), encoding:'utf8'});
  const end = out.lastIndexOf('\n');
  return {status:Number(out.slice(end+1)), body:out.slice(0,end)};
}

// Calls the desktop over MCP as the colleague, or as the admin. Each stays signed in until the desktop says otherwise.
const tokens = {};
function mcp(calls, admin = false) {
  const file = admin ? 'account.edn' : 'colleague.edn';
  const signIn = () => {
    const {status, body} = post('/login', account(file));
    if (status !== 200) throw Error('Could not sign in (' + status + ')');
    tokens[file] = JSON.parse(body).token;
    post('/mcp', {jsonrpc:'2.0', id:0, method:'initialize', params:{protocolVersion:'2025-11-25', capabilities:{},
      clientInfo:{name:'simmis-tests', version:'1'}}}, tokens[file]);
    post('/mcp', {jsonrpc:'2.0', method:'notifications/initialized'}, tokens[file]);
  };
  const call = message => post('/mcp', message, tokens[file]);
  if (!tokens[file]) signIn();
  return calls.map(([op, args], id) => {
    const message = {jsonrpc:'2.0', id, method:'tools/call', params:{name:'simmis_'+op, arguments:args}};
    let reply = call(message);
    if (reply.status === 401) {signIn(); reply = call(message);}
    if (reply.status !== 200) throw Error('Desktop refused ' + op + ' (' + reply.status + ')');
    const {result, error} = JSON.parse(reply.body);
    return result ? JSON.parse(result.content[0].text) : {error:error.message};
  });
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
