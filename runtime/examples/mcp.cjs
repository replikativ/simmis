// Invoke a batch as one authenticated desktop MCP session.
const {execFileSync} = require('node:child_process');
const {resolve} = require('node:path');
const assert = require('node:assert/strict');
const bridge = resolve(__dirname, '../../scripts/desktop-mcp.py');

function mcp(calls, reviewer = false) {
  const messages = [
    {id:1, method:'initialize', params:{protocolVersion:'2025-11-25', capabilities:{}, clientInfo:{name:'desktop-test',version:'1'}}},
    {method:'notifications/initialized'},
    ...calls.map(([name, args], i) => ({id:i+2, method:'tools/call', params:{name:'simmis_' + name, arguments:args}}))
  ];
  const input = messages.map(m => JSON.stringify({jsonrpc:'2.0', ...m})).join('\n') + '\n';
  const output = execFileSync(bridge, reviewer ? ['--reviewer'] : [], {input, encoding:'utf8'});
  const replies = output.trim().split('\n').map(line => JSON.parse(line));
  assert.equal(replies.length, calls.length + 1);
  return replies.slice(1).map((r, i) => {
    if (r.error) throw new Error(calls[i][0] + ': ' + r.error.message);
    return JSON.parse(r.result.content[0].text);
  });
}

module.exports = mcp;
