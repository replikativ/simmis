// Small stateful services for the contracts used by Simmis. One process
// per test. No production endpoints, tenant, API keys or external traffic.
import {createServer} from 'node:http';
import {once} from 'node:events';

export async function files(provider) {
  let step = 0;
  let upload;
  let revision = 0;
  let siteTest = false;
  const server = createServer(async (req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const json = (body, status = 200) => res.writeHead(status, {'Content-Type':'application/json'}).end(JSON.stringify(body));
    const graph = provider === 'graph';
    const tenant = '11111111-1111-1111-1111-111111111111';
    const site = 'example.sharepoint.com,' + tenant + ',' + tenant;
    const selected = graph && url.pathname === '/' + tenant + '/oauth2/v2.0/token';
    const tokenPath = graph ? '/consumers/oauth2/v2.0/token' : '/oauth2/token';
    if (req.method === 'POST' && (url.pathname === tokenPath || selected)) {
      let raw = '';
      req.setEncoding('utf8');
      for await (const part of req) raw += part;
      const form = new URLSearchParams(raw);
      if (!['test','writer'].includes(form.get('client_id')) || form.get('client_secret') !== 'fixture-secret')
        return json({error:'invalid_client'}, 401);
      const first = form.get('grant_type') === 'authorization_code';
      if (first ? form.get('code') !== 'test' || !/^[A-Za-z0-9_-]{43}$/.test(form.get('code_verifier')) ||
                  form.get('redirect_uri') !== 'https://desk.invalid/connections/callback/' + (graph ? 'microsoft' : 'dropbox')
                : form.get('grant_type') !== 'refresh_token' || form.get('refresh_token') !== 'fixture-refresh')
        return json({error:'invalid_grant'}, 400);
      if (selected) siteTest = true;
      if (graph) return json({scope:selected ? 'User.Read Sites.Selected' : 'https://graph.microsoft.com/Files.Read User.Read',
                              access_token:'fixture', token_type:'Bearer', expires_in:3600,
                              refresh_token:first ? 'fixture-refresh' : 'rotated'});
      const write = form.get('client_id') === 'writer';
      const scope = 'account_info.read files.metadata.read files.content.' + (write ? 'write' : 'read');
      if (!first && form.has('scope') && form.get('scope') !== scope) return json({error:'invalid_scope'}, 400);
      return json({...(first || form.has('scope') ? {scope} : {}), ...(first ? {account_id:'dbid:ada'} : {}),
                   access_token:write ? 'writer' : 'fixture', token_type:'bearer', expires_in:3600,
                   ...(first ? {refresh_token:'fixture-refresh'} : {})});
    }
    if (provider === 'graph' && url.pathname === '/private/plan' && !req.headers.authorization)
      return res.end(step >= 2 && !siteTest ? 'two' : 'one');
    const writing = req.headers.authorization === 'Bearer writer' && provider === 'dropbox';
    if (writing && !['/2/users/get_current_account','/2/files/get_metadata','/2/files/upload'].includes(url.pathname))
      return json({}, 403);
    if (!writing && req.headers.authorization !== 'Bearer fixture') return json({}, 403);
    const text = upload ?? (step >= 2 ? 'two' : 'one');
    const folder = step && !siteTest ? 'Archive' : 'Notes';
    const rev = upload != null ? 'written' + revision : step >= 2 && !siteTest ? 'v2' : 'v1';
    if (provider === 'dropbox' && req.method === 'POST') {
      const chunks = [];
      for await (const part of req) chunks.push(part);
      const raw = Buffer.concat(chunks);
      const file = {'.tag':'file', name:'plan.txt', id:'id:plan', rev, size:Buffer.byteLength(text), is_downloadable:true,
        path_lower:'/' + folder.toLowerCase() + '/plan.txt', path_display:'/' + folder + '/plan.txt'};
      const deleted = name => ({'.tag':'deleted', path_lower:'/' + name});
      if (url.pathname === '/2/files/download') {
        const arg = JSON.parse(req.headers['dropbox-api-arg']);
        if (arg.path !== file.id || arg.rev !== rev || step === 3) return json({}, 409);
        res.setHeader('Dropbox-API-Result', JSON.stringify(file));
        return res.end(text);
      }
      if (url.pathname === '/2/files/upload') {
        if (!writing || req.headers['content-type'] !== 'application/octet-stream') return json({}, 403);
        const arg = JSON.parse(req.headers['dropbox-api-arg']);
        if (arg.mode?.['.tag'] !== 'update' || arg.strict_conflict !== true || arg.autorename !== false)
          return json({}, 400);
        if (arg.path !== file.path_display || arg.mode.update !== rev || step === 3) return json({}, 409);
        upload = raw;
        ++revision;
        return json({...file, size: Buffer.byteLength(raw), rev: 'written' + revision});
      }
      const body = JSON.parse(raw);
      if (url.pathname === '/2/files/get_metadata' && body.path === file.id)
        return step === 3 ? json({}, 409) : json(file);
      if (url.pathname === "/2/users/get_current_account" && body === null)
        return json({email_verified:true, email:"ada@example.invalid", account_id:"dbid:ada"});
      const dir = {'.tag':'folder', id:'id:folder', name:folder,
        path_lower:'/' + folder.toLowerCase(), path_display:'/' + folder};
      if (url.pathname === '/2/files/get_metadata' && body.path === dir.id)
        return step === 3 ? json({},409) : json(dir);
      if (url.pathname === '/2/files/list_folder' && body.recursive === false &&
          !body.include_deleted && !body.include_mounted_folders) {
        if (body.path === '') return json({entries:[], cursor:'folders', has_more:true});
        if (body.path === dir.id) return json({entries:[file], cursor:'last', has_more:false});
      }
      if (url.pathname === '/2/files/list_folder' && body.path === dir.id && body.recursive &&
          body.include_deleted && !body.include_mounted_folders)
        return json({entries:[file], cursor:'subtree', has_more:false});
      if (url.pathname === '/2/files/list_folder' && body.path === '' && body.recursive &&
          body.include_deleted && !body.include_mounted_folders)
        return json({entries:[], cursor:'start', has_more:true});
      if (url.pathname === '/2/files/list_folder/continue') {
        const token = body.cursor;
        if (token === 'folders') return json({entries:[dir], cursor:'last', has_more:false});
        if (step === 4 && token === '3') return json({error:{'.tag':'reset'}}, 409);
        if (step === 5) return json({error:{'.tag':'path'}}, 409);
        const entries = token === String(step) ? [] : step === 3 ? [deleted('archive')]
          : step === 1 ? [deleted('notes'), file] : [file];
        return json({entries, cursor:String(step), has_more:false});
      }
    }
    if (provider === 'graph' && req.method === 'GET') {
      if (url.pathname === '/v1.0/me' && url.searchParams.get('$select') === 'id,mail,userType,proxyAddresses')
        return json({id:'ada-id', mail:'ada@example.invalid', userType:'Member', proxyAddresses:['SMTP:ada@example.invalid']});
      if (url.pathname === '/v1.0/me' && url.searchParams.get('$select') === 'id,mail')
        return json({id:'ada-id', mail:'ada@example.invalid'});
      const partial = site.replace('example.', 'other.');
      if (url.pathname === '/v1.0/sites/' + partial) return json({id:partial, displayName:'Partial'});
      if (url.pathname === '/v1.0/sites/' + partial + '/drives') {
        if (url.searchParams.has('page')) return json({}, 403);
        return json({value:[{driveType:'documentLibrary', name:'Hidden', id:'hidden'}],
                     '@odata.nextLink':'https://graph.microsoft.com/v1.0/sites/' + partial + '/drives?page=2'});
      }
      if (url.pathname === '/v1.0/sites/' + site)
        return step >= 2 ? json({}, 403) : json({id:site, displayName:'Delivery'});
      if (url.pathname === '/v1.0/sites/' + site + '/drives') {
        if (step === 1) return json({value:[]});
        if (!url.searchParams.has('page')) return json({value:[],
          '@odata.nextLink':'https://graph.microsoft.com/v1.0/sites/' + site + '/drives?page=2'});
        return json({value:[{driveType:'documentLibrary', name:'Operations', id:'library'}]});
      }
      if (url.pathname === '/v1.0/me/drives') {
        if (url.searchParams.get('$skiptoken') === 'second')
          return json({value:[{id:'library', driveType:'documentLibrary', name:'Operations'}]});
        return json({value:[{id:'personal',driveType:'personal',name:'OneDrive'}],
                     '@odata.nextLink':'https://graph.microsoft.com/v1.0/me/drives?$skiptoken=second'});
      }
      const drive = url.pathname.split('/')[3];
      if (!['personal','library'].includes(drive)) return json({}, 404);
      const base = '/v1.0/drives/' + drive;
      const delta = base + '/root/delta';
      const link = token => 'https://graph.microsoft.com' + delta + '?token=' + token;
      const node = (id, name, parent, data) => ({id, name, parentReference:{id:parent,driveId:drive}, ...data});
      const parent = node('folder', folder, 'root', {folder:{}});
      const file = node('plan','plan.txt','folder',{file:{}, size:3, eTag:rev});
      if (url.pathname === base + '/root') return json({id:'root', name:'root', folder:{}, root:{}});
      if (url.pathname === base + '/root/children')
        return json({value:[parent, node('external','Mounted','root',{folder:{},remoteItem:{}})]});
      if (url.pathname === base + '/items/folder' && step !== 3) return json(parent);
      if (url.pathname === base + '/items/folder/children' && step !== 3)
        return json({value:[file]});
      if (url.pathname === base + '/items/plan' && step !== 3) return json(file);
      if (url.pathname === base + '/items/plan/content' && step !== 3) {
        return res.writeHead(302, {Location:'https://fixture.sharepoint.com/private/plan'}).end();
      }
      if (url.pathname === delta) {
        const token = url.searchParams.get('token');
        if (!token) return json({value:[{id:'root', name:'root', folder:{}, root:{}}],
                                 '@odata.nextLink':link('start')});
        if (step === 4 && token === '3') return json({}, 410);
        if (step === 5) return json({value:[], '@odata.nextLink':'https://elsewhere.invalid/'});
        const value = token === String(step) ? [] : step === 3 ? [{id:'folder',deleted:{}}]
          : token === 'start' ? [file, parent] : step === 1 ? [parent] : [file];
        return json({value, '@odata.deltaLink':link(step)});
      }
    }
    return json({}, 404);
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return {setup:{port:server.address().port, token:'fixture'}, update(){ ++step; upload = undefined; }, close:() => server.close()};
}
