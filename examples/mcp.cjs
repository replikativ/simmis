// Local stdio transport for the examples and browser rehearsals.
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const {join} = require('node:path');
const {createInterface} = require('node:readline');
const bridge = join(__dirname,'../scripts/desktop-mcp.py');
const args = account => account ? ['--account',account] : [];
const line = msg => JSON.stringify({jsonrpc:'2.0',...msg}) + '\n';
const init = line({id:1,method:'initialize',params:{protocolVersion:'2025-11-25',capabilities:{},
  clientInfo:{name:'simmis-examples',version:'1'}}}) + line({method:'notifications/initialized'});
const request = (id,name,params) => line({id,method:'tools/call',params:{name:'simmis_'+name,arguments:params}});
const decode = r => r.result ? JSON.parse(r.result.content[0].text) : {error:r.error.message};

exports.session = async (account,run) => {
  const child = spawn(bridge,args(account),{stdio:['pipe','pipe','inherit']});
  const closed = once(child,'close');
  const lines = createInterface({input:child.stdout})[Symbol.asyncIterator]();
  let id = 1;
  async function receive() {
    const {done,value} = await lines.next();
    if (done) throw Error('MCP bridge closed before replying');
    const reply = JSON.parse(value);
    if (reply.id !== id || reply.error) throw Error(reply.error?.message || 'Unexpected MCP reply');
    return reply;
  }
  try {
    child.stdin.write(init);
    await receive();
    return await run(async (op,p) => {
      child.stdin.write(request(++id,op,p));
      const result = decode(await receive());
      if (result.error) throw Error(op + ': ' + result.error);
      return result;
    });
  } finally {
    child.stdin.end();
    await closed;
  }
};
