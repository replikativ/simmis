// Start one isolated provider per test. Only this fixture changes remote state.
import {files} from './files.mjs';
import {createServer as calendarServer} from 'emulates/google-calendar/server';
import {createServer} from 'node:http';
import {createInterface} from 'node:readline';
import {once} from 'node:events';

async function calendar(primaryOnly = false) {
  const server = await calendarServer({host: '127.0.0.1', port: 0});
  const grant = await fetch(server.url + '/token', {
    method: 'POST',
    body: new URLSearchParams({grant_type:'authorization_code', code:'4/mock-team',
      client_id:'fixture', client_secret:'fixture', redirect_uri:'postmessage'})
  });
  const {access_token: token} = await grant.json();
  if (primaryOnly) {
    return {setup: {port:Number(new URL(server.url).port), token}, close: () => server.close()};
  }
  async function change(path, data, method = 'POST') {
    const response = await fetch(server.url + '/calendar/v3/calendars' + path, {
      method, headers: {Authorization: 'Bearer ' + token, 'Content-Type': 'application/json'},
      body: JSON.stringify(data)
    });
    if (!response.ok) throw new Error('Calendar fixture HTTP ' + response.status);
    if (method !== 'DELETE') return response.json();
  }
  const {id} = await change('', {summary:'Team'});
  const events = '/' + encodeURIComponent(id) + '/events';
  const meeting = await change(events, {
    summary:'Planning', location:'Simmis', start:{dateTime:'2026-04-01T23:30:00-07:00'},
    end:{dateTime:'2026-04-02T00:30:00-07:00'}
  });
  await change(events, {
    summary:'Team retreat', start:{date:'2026-04-03'}, end:{date:'2026-04-05'}
  });
  await change(events, {
    summary:'Budget, costs; path\\review\nATTENDEE:sample ' + '🇨🇦雪'.repeat(15),
    start:{date:'2026-04-01'}, end:{date:'2026-04-02'}
  });
  await change(events, {
    summary:'Milestone', start:{dateTime:'2026-04-21T06:30:00.100Z'},
    end:{dateTime:'2026-04-21T06:30:00.900Z'}
  });
  for (const [summary, start, end] of [
    ['Dispatch', '08:30', '09:30'], ['Loading', '09:00', '10:00'], ['Follow up', '10:00', '10:30']
  ]) {
    await change(events, {summary, start:{dateTime:'2026-04-03T'+start+':00Z'},
                           end:{dateTime:'2026-04-03T'+end+':00Z'}});
  }
  const personal = await change(events, {
    summary:'Private appointment', location:'Simmis', visibility:'private',
    start:{date:'2026-04-02'}, end:{date:'2026-04-03'}
  });
  return {
    setup: {port:Number(new URL(server.url).port), token, calendar:id},
    async update() {
      await change(events + '/' + meeting.id, {summary:'Rescheduled', location:'Office',
        start:{dateTime:'2026-04-02T18:00:00Z'}, end:{dateTime:'2026-04-02T19:00:00Z'}}, 'PATCH');
      await change(events + '/' + personal.id, undefined, 'DELETE');
    },
    close: () => server.close()
  };
}

// The general Google emulator omits version, trashed and capabilities.
// Serve exactly the Drive folder import contract, including denied copies.
async function drive(firstText = 'one') {
  let issued;
  const identified = new Set();
  const probed = new Set();
  let version = '1';
  const folder = (id, name) => ({id, name, mimeType:'application/vnd.google-apps.folder', trashed:false});
  const root = folder('team', 'Operations');
  const sub = {...folder('plans', 'Plans'), parents:['team']};
  const file = id => ({id, name:'meeting.txt', parents:['plans'], mimeType:'text/plain',
    size:String(Buffer.byteLength(version === '1' ? firstText : 'two')), version:id === 'notes' ? version : '1', trashed:false, capabilities:{canDownload:true, canCopy:id === 'notes'}});
  const server = createServer(async (req, res) => {
    const {pathname, searchParams: q} = new URL(req.url, 'http://127.0.0.1');
    if (pathname === '/token' && req.method === 'POST') {
      let raw = '';
      for await (const part of req) raw += part;
      const form = new URLSearchParams(raw);
      const first = form.get('grant_type') === 'authorization_code';
      if (form.get('client_id') !== 'test' || form.get('client_secret') !== 'fixture-secret')
        return res.writeHead(401).end();
      if (first ? form.get('code') !== 'test' || !/^[A-Za-z0-9_-]{43}$/.test(form.get('code_verifier')) ||
                  form.get('redirect_uri') !== 'https://desk.invalid/connections/callback/google'
                : form.get('grant_type') !== 'refresh_token' || form.get('refresh_token') !== 'fixture-refresh')
        return res.writeHead(400, {'Content-Type':'application/json'}).end(JSON.stringify({error:'invalid_grant'}));
      if (!first && !probed.has('Bearer initial')) return res.writeHead(403).end();
      issued = first ? 'initial' : 'renewed';
      return res.writeHead(200, {'Content-Type':'application/json'}).end(JSON.stringify({
        access_token:issued, expires_in:3600, token_type:'Bearer',
        scope:'openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/drive.readonly',
        ...(first ? {refresh_token:'fixture-refresh'} : {})
      }));
    }
    let account = req.headers.authorization;
    if (req.method !== 'GET') return res.writeHead(403).end();
    const json = data => res.writeHead(200, {'Content-Type':'application/json'}).end(JSON.stringify(data));
    if (issued) {
      if (account !== 'Bearer ' + issued) return res.writeHead(403).end();
      if (pathname === '/v1/userinfo') {
        identified.add(account);
        return json({iss:'https://accounts.google.com', sub:'fixture', email:'ada@example.invalid', email_verified:true});
      }
      if (identified.has(account) && pathname === '/drive/v3/files/root' && q.get('fields') === 'id') {
        probed.add(account);
        return json({id:root.id});
      }
      if (issued !== 'renewed' || !probed.has(account)) return res.writeHead(403).end();
      account = 'Bearer fixture';
    }
    if (!['Bearer fixture', 'Bearer east', 'Bearer west'].includes(account)) return res.writeHead(403).end();
    if (pathname !== '/drive/v3/drives' && q.get('supportsAllDrives') !== 'true') return res.writeHead(403).end();
    if (pathname === '/drive/v3/drives') {
      if (q.get('pageToken') === 'opaque-page') return json({drives:[{id:'shared',name:'Logistics'}]});
      const drives = account === 'Bearer east' ? [{id:'east',name:'East'}] : [];
      return json({drives,nextPageToken:'opaque-page'});
    }
    if (account !== 'Bearer fixture') {
      const owner = account.slice(7);
      const drive = q.get('driveId') || pathname.split('/').pop().split('_')[0];
      if (drive !== owner && drive !== 'shared') return res.writeHead(403).end();
      const cursor = owner + '-' + drive;
      const row = {...file('notes'), id:drive + '_notes', driveId:drive, parents:[drive]};
      if (pathname === '/drive/v3/changes/startPageToken') return json({startPageToken:cursor});
      if (pathname === '/drive/v3/changes' && cursor === q.get('pageToken'))
        return json({newStartPageToken:cursor, changes:[]});
      if (pathname === '/drive/v3/files/' + drive) return json({...folder(drive, drive), driveId:drive});
      if (pathname === '/drive/v3/files' && q.get('corpora') === 'drive')
        return json({files:q.get('q').includes('mimeType') ? [] : [row]});
      if (pathname === '/drive/v3/files/' + row.id)
        return q.get('alt') === 'media' ? res.end(drive.slice(0,3)) : json(row);
      return res.writeHead(404).end();
    }
    switch (pathname) {
      case '/drive/v3/changes/startPageToken': return json({startPageToken:version});
      case '/drive/v3/changes': {
        const cursor = q.get('pageToken');
        if (!cursor || q.get('includeRemoved') !== 'true') break;
        return json({changes:cursor === version ? [] : [{fileId:'notes'}], newStartPageToken:version});
      }
      case '/drive/v3/files/root':
      case '/drive/v3/files/team': return json(root);
      case '/drive/v3/files/plans': return json(sub);
      case '/drive/v3/files':
        if (q.get('q') === "'team' in parents and trashed = false and mimeType = 'application/vnd.google-apps.folder'")
          return json({files:[sub]});
        if (q.get('q') === "'plans' in parents and trashed = false and mimeType = 'application/vnd.google-apps.folder'")
          return json({files:[]});
        if (q.get('q') === "'team' in parents and trashed = false") return json({files:[sub]});
        if (q.get('q') === "'plans' in parents and trashed = false") return json({files:[file('notes'), file('restricted')]});
        break;
      case '/drive/v3/files/notes':
        if (q.get('alt') === 'media') return res.end(version === '1' ? firstText : 'two');
        return json(file('notes'));
    }
    res.writeHead(404).end();
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return {
    setup: {port:server.address().port, token:'fixture'},
    update() { version = '2'; },
    close: () => server.close()
  };
}

const fixture = await ({calendar, primary: () => calendar(true), drive, windows:() => drive('one\r\n'), graph:() => files('graph'), dropbox:() => files('dropbox')})[process.argv[2]]();
const input = createInterface({input:process.stdin});
console.log(JSON.stringify(fixture.setup));
try {
  for await (const line of input) {
    if (line !== 'update') throw new Error('Unknown fixture command');
    await fixture.update();
    console.log('updated');
  }
} finally {
  await fixture.close();
}
