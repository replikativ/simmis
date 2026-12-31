// Use only with the fictional desktop profile. Never print account data.
const {chromium} = require('playwright-core');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {origin, account, mcp, company} = require('./company.cjs');
// Rooms and Memories have different ids. Set once the company exists.
let TEAM, STUDIO, TEAM_FILES, STUDIO_FILES, GENERATION, colleague;

async function signIn(page, file) {
  const {email, password} = account(file);
  await page.locator('#login-email').fill(email);
  await page.locator('#login-password').fill(password);
  await page.locator('#login-password').press('Enter');
}

async function tabAction(page, label, action) {
  await page.locator('.tab-bar').getByRole('button',{name:label, exact:true}).first().click({button:'right'});
  await page.locator('.tab-actions:popover-open').getByRole('button',{name:action,exact:true}).click();
}

async function scrollProbe(page) {
  return page.locator('.conversation-scroll').first().evaluate(async box=>{
    const rows=Array.from(box.querySelectorAll('[data-message]'));
    const frame=()=>new Promise(resolve=>requestAnimationFrame(resolve));
    const measure=Element.prototype.getBoundingClientRect;
    let count=0;
    Element.prototype.getBoundingClientRect=function(){
      if(this.hasAttribute('data-message')) count++;
      return measure.call(this);
    };
    try {
      await frame();
      const samples=[];
      for(let n=1;n<=24;n++){
        box.scrollTop=-(box.scrollHeight-box.clientHeight)*n/25;
        await frame();
        count=0;
        box.dispatchEvent(new Event('scroll'));
        samples.push(count);
      }
      const first=rows.find(r=>measure.call(r).bottom>measure.call(box).top);
      const y=measure.call(first).top;
      const extra=document.createElement('div');
      extra.style.height='88px';
      rows.at(-1).append(extra);
      await frame();
      const drift=Math.abs(measure.call(first).top-y);
      extra.remove();
      await frame();
      return {rows:rows.length,reads:samples.reduce((n,x)=>n+x,0),max:Math.max(...samples),drift};
    } finally {
      Element.prototype.getBoundingClientRect=measure;
      box.scrollTop=0;
      await frame();
    }
  });
}

async function navigationProbe(page) {
  const box=page.locator('.conversation-scroll').first();
  const marks=box.locator('.timeline-mark');
  const jump=box.getByRole('button',{name:'Jump to latest'});
  await marks.first().waitFor();
  assert.ok(await marks.count()<=12);
  const height=await box.evaluate(b=>b.scrollHeight);
  await marks.first().hover();
  await marks.first().locator('.timeline-preview').waitFor();
  await marks.first().click();
  await jump.waitFor();
  assert.equal(await box.evaluate(b=>b.scrollHeight),height);
  assert.equal(await marks.first().getAttribute('aria-current'),'location');
  const button=await jump.boundingBox(), pane=await box.boundingBox();
  assert.equal(button.width,32);
  assert.ok(Math.abs(button.y+button.height-pane.y-pane.height+12)<2);
  // Local DOM fixture, no messages or model calls in the room.
  const arrivals=await box.evaluate(async b=>{
    const log=b.querySelector('.conversation-log');
    const row=log.querySelector('.message-row').cloneNode(true);
    row.dataset.message=crypto.randomUUID();
    log.append(row);
    await new Promise(requestAnimationFrame);
    const count=b.querySelector('.arrival-label').dataset.arrivals;
    row.remove();
    return count;
  });
  assert.equal(arrivals,'1 new message');
  await jump.click();
  await jump.waitFor({state:'hidden'});
  assert.equal(await box.evaluate(b=>b.scrollTop),0);
  console.log('Local transcript navigation and return to latest passed');
}

async function composerTest(page) {
  const [workspace]=mcp([['workspace',{room:STUDIO}]],true);
  if (workspace.chat.length<50) {
    const calls=Array.from({length:50},(_,i)=>['post',{room:STUDIO,command:require('node:crypto').randomUUID(),
      text:'Composer fixture **entry '+i+'**'+(' with a variable height paragraph and some text.').repeat(1+i%9)}]);
    assert.ok(mcp(calls,true).every(r=>r.receipt));
  }
  await page.goto(origin+'/?workspace=room.'+STUDIO);
  const input=page.getByLabel('Team message');
  await page.locator('[data-message]').nth(49).waitFor();
  await page.waitForFunction(()=>document.querySelectorAll('.message-body[style*="content-visibility"]').length>=49);
  const heights=await page.locator('.message-body').evaluateAll(ns=>new Set(ns.map(n=>n.offsetHeight)).size);
  assert.ok(heights>=3);
  await navigationProbe(page);
  const scroll=await scrollProbe(page);
  console.log('Scroll probe',scroll);
  assert.ok(scroll.max>0 && scroll.max<=Math.ceil(Math.log2(scroll.rows+1)));
  assert.ok(scroll.drift<=1);
  await input.focus();
  const requests=[];
  page.on('request', r=>requests.push(new URL(r.url()).pathname));
  const result=await page.evaluate(async () => {
    const box=document.querySelector('.message-composer simmis-message-box');
    const log=document.querySelector('.conversation-scroll');
    const rows=Array.from(log.querySelectorAll('[data-message]'));
    const counts={}, restore=[];
    // Compile builds expose CLJS vars. Release builds still check the DOM and draft.
    const d=window.is?.simm?.desktop;
    for (const [obj,key] of [[d?.markdown,'view'],[d?.shell,'sidebar'],[d?.session,'interests']]) {
      if (!obj?.[key]) continue;
      counts[key]=0;
      const f=obj[key];
      obj[key]=new Proxy(f,{apply(fn,self,args){counts[key]++;return Reflect.apply(fn,self,args);}});
      restore.push(()=>obj[key]=f);
    }
    const frame=()=>new Promise(resolve=>requestAnimationFrame(resolve));
    await frame();
    const times=[];
    for(const c of 'typing a short sentence') {
      const start=performance.now();
      box.value+=c;
      box.dispatchEvent(new InputEvent('input',{bubbles:true,data:c}));
      times.push(performance.now()-start);
      await frame();
    }
    await frame();
    restore.forEach(f=>f());
    return {counts,keys:times.length,ms:times.reduce((a,b)=>a+b,0),max:Math.max(...times),
      stable:rows.every(n=>log.contains(n)) && box.contains(document.activeElement)};
  });
  console.log('Typing in 50-message room',result,requests);
  assert.ok(result.stable);
  assert.ok(Object.values(result.counts).every(n=>n===0));
  assert.ok(!requests.includes('/command'));
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'typing a short sentence');
  await input.fill('@gu');
  await input.press('Enter');
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'@guide ');
  await input.fill('/res');
  await input.press('Enter');
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'@guide research ');
  await input.fill('keep this draft');
  const row=page.locator('[data-message]').first();
  await row.hover();
  await row.getByRole('button',{name:'Reply',exact:true}).click();
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'keep this draft');
  await page.getByRole('button',{name:/Reply to .*cancel/}).click();
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'keep this draft');
  // Hold the command while another edit supersedes its draft.
  let release;
  const gate=new Promise(resolve=>{release=resolve;});
  await page.route('**/command',async r=>{await gate; await r.continue();},{times:1});
  const sent='quick send '+require('node:crypto').randomUUID();
  const request=page.waitForRequest('**/command');
  await input.fill(sent);
  await input.press('Enter');
  try {
    assert.ok((await request).postData().includes(sent));
    await input.fill('new draft');
    await input.press('End');
    await input.pressSequentially(' still here');
  } finally { release(); }
  await page.locator('[data-message]').getByText(sent,{exact:true}).waitFor();
  await page.waitForFunction(()=>!document.querySelector('.message-composer .desk-action').disabled);
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'new draft still here');
  await page.getByRole('link',{name:'Team room',exact:true}).click();
  await page.getByRole('heading',{name:'Team room',exact:true}).waitFor();
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'');
  await page.getByRole('link',{name:'Research studio',exact:true}).click();
  await page.getByRole('heading',{name:'Research studio',exact:true}).waitFor();
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'new draft still here');
  console.log('Completion, reply, immediate send, delayed acknowledgement and room switching passed');
}

async function sharedScreen(page, button) {
  // A drawn screen and a hummed voice stand in for real ones.
  await page.evaluate(() => {
    const canvas = Object.assign(document.createElement('canvas'), {width:640, height:360});
    const draw = canvas.getContext('2d');
    window.showOnScreen = text => {
      draw.fillStyle='#fff'; draw.fillRect(0,0,640,360); draw.fillStyle='#000'; draw.font='24px sans-serif'; draw.fillText(text,40,80);
    };
    // A canvas gives a frame only when it is drawn. A real screen gives one at once.
    window.onScreen = 'Total $2,000';
    const redraw = setInterval(() => window.showOnScreen(window.onScreen), 200);
    navigator.mediaDevices.getDisplayMedia = async () => {
      const stream = canvas.captureStream(5);
      const context = new AudioContext(), voice = context.createOscillator(), out = context.createMediaStreamDestination();
      voice.connect(out); voice.start();
      out.stream.getAudioTracks().forEach(track => stream.addTrack(track));
      window.testScreen = stream;
      stream.getVideoTracks()[0].addEventListener('ended', () => clearInterval(redraw));
      return stream;
    };
    navigator.mediaDevices.getUserMedia = async () => {
      if (window.noMicrophone) throw new Error('no microphone');
      return window.testMicrophone = new AudioContext().createMediaStreamDestination().stream;
    };
  });
  let pictures = 0, pieces = [];
  const count = r => {
    if (r.url().endsWith('/screen/picture') && r.status() === 200) pictures++;
    if (r.url().endsWith('/screen/video') && r.status() === 200) pieces.push(r.request().headers()['x-piece']);
  };
  page.on('response', count);
  const bar = page.locator('.share-bar');
  await button('Share screen').click();
  await bar.getByRole('button',{name:'Cancel'}).click();
  assert.equal(await bar.count(),0);
  await button('Share screen').click();
  assert.ok(await bar.getByLabel(/Keep a video/).isChecked());
  await bar.getByLabel(/Record what is said/).check();
  await button('Choose what to share').click();
  await bar.getByRole('button',{name:'1 picture',exact:true}).waitFor();
  await bar.getByText(/recording the video/).waitFor();
  // The video goes out in pieces while it is recorded.
  await page.waitForResponse(r => r.url().endsWith('/screen/video') && r.request().headers()['x-piece'] === '1');
  const card = page.locator('.meeting-card').filter({hasText:/shar(ed|ing) their screen/});
  await card.getByText(/is sharing their screen/).waitFor();
  // One changed digit is worth another picture.
  await page.evaluate(() => { window.onScreen = 'Total $3,000'; });
  await bar.getByRole('button',{name:'2 pictures',exact:true}).waitFor({timeout:40000});
  await button('Stop sharing').click();
  await bar.waitFor({state:'detached'});
  assert.equal(pictures,2);
  assert.deepEqual(pieces, pieces.map((_, i) => String(i)));
  assert.ok(pieces.length >= 2);
  const released = name => page.evaluate(name => window[name].getTracks().every(track => track.readyState === 'ended'), name);
  assert.ok(await released('testScreen'));
  assert.ok(await released('testMicrophone'));
  await card.getByRole('button',{name:'View transcript'}).click();
  const said = page.locator('.meeting-card').filter({hasText:'others who could be heard'});
  await said.locator('summary').click();
  await said.getByText(/Please check the second line of the invoice/).waitFor();
  await button('Open room').click();
  await card.getByText(/Video · 2 pictures/).waitFor();
  await card.locator('.share-film img[src^="data:image/jpeg"]').waitFor();
  await card.getByRole('button',{name:'Watch the video'}).click();
  const viewer = page.locator('.picture-viewer'), film = viewer.locator('video');
  await film.waitFor();
  const shown = () => film.evaluate(v => {
    const c = Object.assign(document.createElement('canvas'), {width:v.videoWidth, height:v.videoHeight}).getContext('2d');
    c.drawImage(v, 0, 0);
    return {time:v.currentTime, light:c.getImageData(5, 5, 1, 1).data[0], sound:v.webkitAudioDecodedByteCount > 0};
  });
  // It plays at once, so nobody takes it for a picture.
  await page.waitForFunction(() => document.querySelector('.picture-viewer video')?.currentTime > 1);
  await viewer.getByRole('button',{name:'Pause',exact:true}).click();
  const played = await shown();
  assert.ok(played.light > 200 && played.sound, JSON.stringify(played));
  // The slider goes to any moment, and so does a line of what was said.
  await viewer.getByLabel('Moment').evaluate(slider => {
    slider.value = Number(slider.min) + 3000; slider.dispatchEvent(new Event('change', {bubbles:true}));
  });
  await page.waitForFunction(() => { const v = document.querySelector('.picture-viewer video'); return !v.seeking && Math.abs(v.currentTime - 3) < 1.5; });
  assert.ok((await shown()).light > 200);
  await viewer.locator('.watch-said button').first().click();
  await page.waitForFunction(() => document.querySelector('.picture-viewer video').currentTime < 1.5);
  await viewer.getByLabel('Speed').selectOption('2');
  await viewer.getByRole('button',{name:'Play',exact:true}).click();
  await page.waitForFunction(() => document.querySelector('.picture-viewer video').playbackRate === 2);
  await viewer.getByRole('button',{name:'Pause',exact:true}).click();
  await viewer.getByLabel(/longer than 30 days/).click();
  await page.waitForFunction(() => document.querySelector('.picture-viewer input[type=checkbox]').checked);
  await viewer.getByRole('button',{name:'Close'}).click();
  page.once('dialog', d=>d.accept());
  await card.getByRole('button',{name:'Delete video and pictures'}).click();
  await card.getByText(/Video and pictures deleted/).waitFor();
  // The screen is given back at once, also when the video does not get through.
  let let_go; const stuck = new Promise(resolve => { let_go = resolve; });
  await page.route('**/screen/video', async route => { await stuck; await route.continue(); });
  await button('Share screen').click();
  await button('Choose what to share').click();
  await page.waitForRequest(r => r.url().endsWith('/screen/video'));
  await button('Stop sharing').click();
  await page.waitForFunction(() => window.testScreen.getTracks().every(track => track.readyState === 'ended'), null, {timeout:3000});
  assert.equal(await bar.count(),1);
  let_go();
  await bar.waitFor({state:'detached'});
  await page.unroute('**/screen/video');
  // Without a microphone it says what is heard, and it ends when the browser's own button is pressed.
  await page.evaluate(() => { window.noMicrophone = true; });
  await button('Share screen').click();
  await bar.getByLabel(/Keep a video/).uncheck();
  await bar.getByLabel(/Record what is said/).check();
  await button('Choose what to share').click();
  await bar.getByText(/Only the sound of the tab/).waitFor();
  await page.evaluate(() => { const [track] = window.testScreen.getVideoTracks(); track.stop(); track.dispatchEvent(new Event('ended')); });
  await bar.waitFor({state:'detached'});
  assert.ok(await released('testScreen'));
  page.off('response', count);
  console.log('Shared screen with pictures, speech, a video to watch, and deleting passed');
}

async function roomCall(page) {
  // Exercise the host and Spindel lifecycle offline. No media permissions.
  const crypto = require('node:crypto');
  const session = await page.request.post(origin+'/login', {headers:{Origin:origin}, data:account('colleague.edn')});
  const headers = {Origin:origin,Authorization:'Bearer '+(await session.json()).token,'Content-Type':'application/edn'};
  const denied = await page.request.post(origin+'/meeting',{headers,data:'{:room "'+STUDIO+'"}'});
  assert.equal((await denied.text()).includes(':error :denied'),true);
  await page.request.post(origin+'/logout',{headers,data:'{}'});
  const invitations = [];
  await page.route('https://meet.example.invalid/**', async route => {
    const url = new URL(route.request().url());
    const [header, payload, signature] = url.searchParams.get('jwt').split('.');
    const mac = crypto.createHmac('sha256', process.env.SIMMIS_JITSI_JWT_SECRET);
    const claims = JSON.parse(Buffer.from(payload, 'base64url'));
    invitations.push({valid:mac.update(header+'.'+payload).digest('base64url') === signature,
                      claims, path:url.pathname});
    await route.fulfill({contentType:'text/html',body:'<p>Conference</p>'});
  });
  const button = name => page.getByRole('button',{name,exact:true});
  const frame = page.frameLocator('.room-call iframe');
  assert.equal(await page.locator('.message-composer').getByText('Import transcript').count(),0);
  const recordings = page.getByText('Meetings and recordings', {exact:true});
  if (!await recordings.isVisible()) await button('Participants').click();
  await recordings.click();
  const upload = async accept => {
    const chooser = page.waitForEvent('filechooser');
    await button('Import transcript').click();
    const prompt = page.waitForEvent('dialog');
    await (await chooser).setFiles('runtime/test/meetings/juniper.vtt');
    const dialog = await prompt;
    assert.equal(dialog.type(), 'confirm');
    assert.match(dialog.message(), /provider/);
    if (accept) await dialog.accept(); else await dialog.dismiss();
  };
  const transcript = page.getByText('Meeting transcript · juniper.vtt', {exact:true});
  await upload(false);
  await upload(true);
  await transcript.click();
  await page.getByText(/Sam: I will place the order by Friday/).waitFor();
  assert.equal(await transcript.count(), 1);
  console.log('Cancelled and confirmed meeting import, expandable speaker cues passed');
  // Supply a synthetic screen track without touching the real display.
  await page.evaluate(() => {
    navigator.mediaDevices.getDisplayMedia = async () => {
      const canvas = document.createElement('canvas');
      const stream = canvas.captureStream(4);
      canvas.getContext('2d').fillRect(0,0,30,30);
      window.testTrack = stream.getVideoTracks()[0];
      return stream;
    };
  });
  await button('Record screen').click();
  await button('Stop recording').waitFor();
  await page.evaluate(() => window.testTrack.requestFrame());
  await button('Stop recording').click();
  await page.getByText('Save video',{exact:true}).waitFor();
  assert.equal(await page.evaluate(() => window.testTrack.readyState),'ended');
  await button('Discard recording').click();
  assert.equal(await page.locator('.capture-bar').count(),0);
  await sharedScreen(page, button);
  await button('Join room call').click();
  await frame.getByText('Conference').waitFor();
  const emit = (name, on) => frame.locator('body').evaluate((_, [name,on]) => {
    const scope='jitsi_meet_external_api_'+new URLSearchParams(location.hash.slice(1)).get('jitsi_meet_external_api_id');
    parent.postMessage(JSON.stringify({postis:true, scope, method:'message', params:{type:'event',data:{name,on}}}), '*');
  }, [name,on]);
  // What Jitsi says about its recorder
  const film = (on, error) => frame.locator('body').evaluate((_, data) => {
    const scope='jitsi_meet_external_api_'+new URLSearchParams(location.hash.slice(1)).get('jitsi_meet_external_api_id');
    parent.postMessage(JSON.stringify({postis:true, scope, method:'message', params:{type:'event',data}}), '*');
  }, {name:'recording-status-changed',mode:'file',on,error});
  assert.equal(await page.getByText('Call in progress',{exact:true}).count(),0);
  // It is on, and says so before anybody joins
  await page.getByText(/This call is written down\. Everyone in this room can read it right away/).waitFor();
  assert.ok(await page.getByLabel('Write down what is said').isChecked());
  await page.getByText(/This call is recorded, with pictures and sound\. Everyone who can read/).waitFor();
  assert.ok(await page.getByLabel('Record video').isChecked());
  const named = await frame.locator('body').evaluate(() => new URLSearchParams(location.hash.slice(1)).get('config.localSubject'));
  assert.equal(JSON.parse(named), (await page.locator('.call-bar strong').textContent()));
  await emit('video-conference-joined');
  await page.getByText('Waiting for the transcriber',{exact:true}).waitFor();
  await emit('transcribing-status-changed',true);
  await page.getByText('Writing down · shared with room',{exact:true}).waitFor();
  await page.getByText('Call in progress',{exact:true}).waitFor();
  await page.getByText('Waiting for the recorder',{exact:true}).waitFor();
  await film(true);
  await page.getByText('Recording · shared with room',{exact:true}).waitFor();
  if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/call.png'});
  const first = invitations[0];
  assert.ok(first.valid);
  assert.equal(first.path,'/'+first.claims.room);
  assert.equal(first.claims.context.user.id,mcp([['rooms',{}]],true)[0].settings.personal.id);
  assert.equal(first.claims.exp-first.claims.nbf,310);
  // What the transcriber sends while people speak
  const say = (who, text, secret=process.env.SIMMIS_CALL_SPEECH_SECRET, room=first.claims.room) =>
    fetch(origin+'/calls/speech/'+secret, {method:'POST', headers:{'Content-Type':'application/json; charset=UTF-8'},
      body:JSON.stringify({room_name:room+'@muc.meet.jitsi',event:'SPEECH',type:'transcription-result',is_interim:false,
        timestamp:Date.now(),participant:{name:who},transcript:[{text}]})}).then(r=>r.status);
  assert.deepEqual([await say('Eve','Not mine.','0'.repeat(64)), await say('Eve','Elsewhere.',undefined,crypto.randomUUID())],[404,403]);
  for (const text of ['The pump arrives on Monday.','Who tells the client?','I will.','Then we are done.'])
    assert.equal(await say('Lee',text),200);
  const live = page.locator('.call-speech');
  await live.getByRole('log').getByText(/Lee: Then we are done/).waitFor();
  assert.equal(await live.getByRole('log').locator('p').count(),3);
  // The open call may lie over the card
  await button('Minimize call').click();
  await live.locator('summary').click();
  await live.locator('.call-speech-all').getByText(/Lee: The pump arrives on Monday/).waitFor();
  assert.equal(await live.getByText(/Eve:/).count(),0);
  // Anyone in the call turns it off for everyone, and on again
  await button('Restore call').click();
  await button('Turn off for everyone').click();
  await page.getByText(/Not written down · turned off by/).waitFor();
  assert.equal(await say('Lee','Off the record.'),403);
  await button('Write down for everyone').click();
  // Even if the transcriber that was sent away only leaves now
  await page.getByText('Writing down · shared with room',{exact:true}).waitFor();
  await emit('transcribing-status-changed',false);
  await page.getByText('Waiting for the transcriber',{exact:true}).waitFor();
  assert.equal(await say('Lee','On the record.'),200);
  await button('Minimize call').click();
  assert.equal(await live.getByText(/Off the record/).count(),0);
  // The recording ends for everyone, and the video comes into the room's Memory
  await button('Restore call').click();
  await button('Stop recording for everyone').click();
  await page.getByText(/Still recording · turned off by/).waitFor();
  await film(false);
  await page.getByText(/Not recorded · turned off by/).waitFor();
  await page.getByText('Writing down · shared with room',{exact:true}).or(page.getByText('Waiting for the transcriber',{exact:true})).waitFor();
  await button('Record for everyone').click();
  await page.getByText('Waiting for the recorder',{exact:true}).waitFor();
  await film(false,'resource-constraint');
  await page.getByText('Not recorded · the recorder is busy or not running',{exact:true}).waitFor();
  await button('Minimize call').click();
  const directory = process.env.SIMMIS_RECORDINGS_DIR+'/session';
  fs.mkdirSync(directory);
  fs.writeFileSync(directory+'/'+first.claims.room+'_'+new Date().toISOString().slice(0,19).replace(/[T:]/g,'-')+'.mp4','a film');
  fs.writeFileSync(directory+'/finished','');
  await page.getByRole('button',{name:'Watch recording',exact:true}).waitFor();
  assert.ok(!fs.existsSync(directory));
  if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/card.png'});
  const file = process.env.SIMMIS_TRANSCRIPTS_DIR+'/transcript_sample.json';
  const meeting = {room_name:first.claims.room+'@muc.meet.jitsi',start_time:'2024-01-01T09:00:00Z',
    end_time:'2024-01-01T09:05:00Z',events:[{event:'SPEECH',timestamp:1704099600000,
      participant:{name:'Lee'},transcript:[{text:'Stock check completed.'}]}]};
  fs.writeFileSync(file, JSON.stringify(meeting));
  const finished = page.locator('.meeting-card summary').filter({hasText:/Meeting · .*5 min/});
  await finished.click();
  await page.locator('.meeting-card').getByText(/Lee: Stock check completed/).waitFor();
  assert.equal(await finished.count(),1);
  console.log('Screen capture cleanup and automatic Jigasi delivery passed');
  await page.getByRole('link',{name:'Team room',exact:true}).click();
  await button('Restore call').click();
  await frame.getByText('Conference').waitFor();
  assert.equal(invitations.length,1);
  await button('Leave call').click();
  await page.locator('.room-call iframe').waitFor({state:'detached'});
  await button('Join room call').click();
  await frame.getByText('Conference').waitFor();
  assert.notEqual(invitations[1].path,first.path);
  // Who does not want it decides that before joining
  await page.getByLabel('Write down what is said').uncheck();
  await page.getByLabel('Record video').uncheck();
  assert.equal(await page.getByText(/This call is recorded/).count(),0);
  assert.equal(await page.getByText(/This call is written down/).count(),0);
  await emit('video-conference-joined');
  await page.getByText(/Not written down · turned off by/).waitFor();
  await page.getByText('Call in progress',{exact:true}).waitFor();
  assert.equal(await page.getByText('Recording · shared with room',{exact:true}).count(),0);
  await emit('video-conference-left');
  await page.locator('.room-call iframe').waitFor({state:'detached'});
  await page.locator('.meeting-card').filter({hasText:'Call ended'}).filter({hasText:/Not written down, .* turned it off/}).waitFor();
  // A room that does not record by default, where somebody records all the same. Who joins later is told.
  const edn = (path, body, token) => fetch(origin+path, {method:'POST', body, headers:{Origin:origin,'Content-Type':'application/edn',
    ...(token ? {Authorization:'Bearer '+token} : {})}}).then(r => r.text());
  const {email, password} = account('account.edn'), called = (reply, key) => reply.match(new RegExp(':'+key+' "([^"]+)"'))[1];
  const other = called(await edn('/login', `{:email ${JSON.stringify(email)} :password ${JSON.stringify(password)}}`), 'token');
  const {'call-version':basis} = mcp([['rooms',{}]],true)[0].directory.find(r => r.id===TEAM);
  assert.ok(mcp([['set-call-default',{room:TEAM,kind:'video',enabled:false,basis,command:crypto.randomUUID()}]],true)[0].receipt);
  await button('Join room call').click();
  await frame.getByText('Conference').waitFor();
  await page.waitForFunction(() => !Array.from(document.querySelectorAll('.call-choice')).find(l => l.textContent.includes('Record video')).querySelector('input').checked);
  assert.equal(await page.getByText(/This call is recorded/).count(),0);
  const seat = called(await edn('/meeting', `{:room "${TEAM}"}`, other), 'ticket');
  const tell = event => edn('/meeting', `{:room "${TEAM}" :ticket "${seat}" :event "${event}"}`, other);
  for (const event of ['joined','video']) assert.match(await tell(event),/:ok true/);
  await page.getByText(/This call is recorded, with pictures and sound/).waitFor();
  assert.ok(await page.getByLabel('Record video').isChecked());
  // Somebody ends it, which takes a moment
  await tell('video-off');
  await page.getByText(/Still recording · turned off by/).waitFor();
  await page.getByText(/This call is recorded, with pictures and sound/).waitFor();
  await tell('video-ended');
  await page.getByText(/Not recorded · turned off by/).waitFor();
  assert.equal(await page.getByText(/This call is recorded/).count(),0);
  await tell('left');
  await button('Leave call').click();
  await page.locator('.room-call iframe').waitFor({state:'detached'});
  await button('Join room call').click();
  await frame.getByText('Conference').waitFor();
  await button('Minimize call').click();
  await button('Sign out').click();
  await page.locator('.room-call iframe').waitFor({state:'detached'});
  console.log('Room-bound Jitsi invitations, minimize, tab switch and sign-out passed');
}

async function wikiActivity(page) {
  await page.getByRole('button',{name:'Participants',exact:true}).click();
  await page.locator('.context-jumps').getByRole('button',{name:'Activity'}).click();
  const panel=page.locator('.room-activity-panel');
  await panel.getByRole('button',{name:'Automations'}).click();
  await panel.getByRole('button',{name:'Review earlier posts'}).click();
  const card=panel.locator('.schedule').filter({hasText:'Wiki maintenance'});
  await card.getByText('Manual only').waitFor();
  assert.equal(await card.getByRole('button',{name:'Pause'}).count(),0);
  const row=page.locator('[data-message]').filter({hasText:'quick send'}).last();

  await card.getByText(/Revisit earlier posts/).click();
  await card.getByRole('checkbox',{name:'Friday deadline'}).check();
  const synthesize=card.getByRole('button',{name:'Propose update with @mira'});
  page.once('dialog', d=>d.dismiss());
  await synthesize.click();
  assert.equal(mcp([['workspace',{room:STUDIO}]],true)[0].models.runs.length,1);
  page.once('dialog', d=>d.accept());
  await synthesize.click();
  await page.locator('[data-message]').getByText('No wiki changes submitted.',{exact:true}).first().waitFor();
  await card.locator('.schedule-result').filter({hasText:'quick send'})
    .getByRole('button',{name:'Propose wiki note'}).click();
  await row.locator('.proposal-link').waitFor();
  page.once('dialog', d=>d.accept());
  await card.getByRole('button',{name:'Follow room with @mira'}).click();
  await card.getByText(/Watching new room posts/).waitFor();
  await card.getByRole('button',{name:'Pause'}).click();
  await card.getByRole('button',{name:'Resume'}).click();
  await card.getByRole('button',{name:'Run now'}).waitFor();
  await card.getByRole('button',{name:'Stop'}).click();
  await panel.getByRole('button',{name:'Review earlier posts'}).waitFor();
  const start=panel.getByRole('button',{name:'Follow room with @mira'});
  page.once('dialog', d=>d.dismiss());
  await start.click();
  assert.equal(mcp([['workspace',{room:STUDIO}]],true)[0].automations.monitor.activities
    .filter(a=>a.plan.kind==='wiki' && a.plan.state==='enabled').length,0);
  page.once('dialog', d=>d.accept());
  await start.click();
  const live=panel.locator('.schedule').filter({hasText:'Watching new room posts'});
  await live.getByRole('button',{name:'Stop'}).click();
  await panel.getByRole('button',{name:'Review earlier posts'}).waitFor();
  console.log('Wiki setup, consent, pause, resume, linked proposal and stop passed');
}

async function listeningTest(page) {
  const input=page.getByLabel('Team message');
  await input.fill('');
  await page.getByRole('button',{name:'Room settings',exact:true}).click();
  await page.locator('.assignment-name').filter({hasText:'@mira'}).click();
  const route=page.getByLabel('Direct reply model for @mira');
  await route.selectOption('rehearsal');
  await page.waitForFunction(()=>document.querySelector('[aria-label="Direct reply model for @mira"]')?.value==='rehearsal');
  assert.equal(await page.getByLabel('Reads the conversation').isChecked(),true);
  const summaries=page.getByLabel('Summarize long Runs');
  assert.equal(await summaries.isChecked(),true);
  await summaries.click();
  await page.getByText('The Run stops if its next step', {exact:false}).waitFor();
  assert.equal(await summaries.isChecked(),false);
  page.once('dialog', d=>d.accept());
  await summaries.click();
  await page.getByText('Near its context limit', {exact:false}).waitFor();
  assert.equal(await summaries.isChecked(),true);
  await page.getByRole('button',{name:'Back to conversation',exact:true}).click();
  await input.fill('Local detail');
  await page.getByRole('button',{name:'Post message',exact:true}).click();
  await page.locator('[data-message]').getByText('Local detail',{exact:true}).waitFor();
  await input.fill('Friday deadline');
  await page.getByRole('button',{name:'Post message',exact:true}).click();
  const shared=page.locator('[data-message]').filter({hasText:'Friday deadline'});
  await shared.waitFor();
  const view=()=>mcp([['workspace',{room:STUDIO}]],true)[0];
  assert.equal(view().models.runs.length,0);
  await input.fill('@mira when is the deadline?');
  await input.press('Enter');
  await page.locator('[data-message]').getByText(/Local rehearsal. Nothing was charged/).first().waitFor();
  const result=view();
  const given=result.models.runs[0].context['excerpt-ids'];
  for (const text of ['Local detail','Friday deadline']) assert.ok(given.includes(result.chat.find(m=>m.text===text).id));
  assert.equal(result.models.runs[0].context['compact?'],true);
  console.log('Room reading, direct rehearsal and evidence receipt passed');
}

async function attachedRooms(page) {
  await page.getByRole('link',{name:'Team room · Memory',exact:true}).click();
  await page.getByRole('button',{name:'Memory settings',exact:true}).click();
  const panel = page.locator('.room-preferences');
  const row = panel.locator('.settings-row').filter({has:page.getByRole('button',{name:'Team room',exact:true})});
  await row.getByText('Project · Default · Write',{exact:true}).waitFor();
  assert.doesNotMatch(await panel.innerText(), /:slots|:addr|#object/);
  await panel.getByText('https://example.invalid/notes.git · notes',{exact:true}).waitFor();
  await panel.getByRole('button',{name:'Preview pull'}).waitFor();
  assert.equal(await panel.getByRole('button',{name:'Preview import'}).count(),0);
  assert.equal(await panel.getByRole('button',{name:'Preview push'}).count(),0);
  await row.getByRole('button',{name:'Manage attachment'}).click();
  await page.getByText('Team room · Settings',{exact:true}).first().waitFor();
  console.log('Attached room renders and opens room settings');
}

async function contactReview(page) {
  const uuid = require('node:crypto').randomUUID;
  const ref = {room:STUDIO, memory:STUDIO_FILES, generation:GENERATION};
  const call = (op, args) => mcp([[op, args]], true)[0];
  const path = 'Entities/' + uuid() + '.md';
  const basis = call('files', ref).head;
  assert.ok(call('install-crm', {...ref, path:'Schema/managed.edn', basis, command:uuid()}).receipt);
  const draft = { ...ref, path, basis:call('wiki', ref).revision, command:uuid(), kind:'create',
    text:JSON.stringify({roles:['customer'], set:{'party/name':'Elena Example',
      'person/email':'elena@example.invalid', 'customer/status':'Active'},
      card:['customer/status'], body:'Discuss next steps.'}) };
  const proposal = call('propose-file', draft).receipt.proposal;
  const proposed = id => call('rooms', {}).proposals.find(p => p.id === id);
  const accept = row => ({memory:row.memory, proposal:row.id, tip:row.tip, decision:'accepted', command:uuid()});
  assert.equal(call('wiki', ref).rows.length, 0);
  // Lose the acknowledgement after the server commits. Both clients
  // must be able to retry without publishing another revision.
  const row = proposed(proposal);
  await page.goto(origin + '/?workspace=proposal.' + row.memory + '.' + row.id);
  await page.getByRole('button',{name:'Accept',exact:true}).waitFor();
  let lost=false;
  await page.route('**/command', async route => {
    // The page also reads the proposal with this address.
    if (lost || !route.request().postData().includes(':decide-proposal')) return route.continue();
    lost=true;
    const committed = await route.fetch();
    assert.equal(committed.status(), 200);
    await route.abort();
  });
  await page.getByRole('button',{name:'Accept',exact:true}).click();
  const retry = page.getByRole('button',{name:'Retry decide-proposal'});
  await retry.waitFor();
  const adopted = call('files',ref).head;
  assert.notEqual(adopted,draft.basis);
  assert.ok(call('decide-proposal', accept(row)).receipt);
  await retry.click();
  await retry.waitFor({state:'detached'});
  await page.locator('.review-meta').getByText('Accepted',{exact:true}).waitFor();
  assert.equal(call('files',ref).head,adopted);
  const record = call('wiki', {...ref,path});
  assert.equal(record.values['party/name'],'Elena Example');
  assert.equal(mcp([['wiki',{...ref,path}]])[0].error,'denied');
  const update = { ...draft, command:uuid(), basis:record.revision, kind:'patch',
    text:JSON.stringify({set:{'customer/status':'Updated'}}) };
  const second = call('propose-file', update).receipt.proposal;
  assert.ok(call('decide-proposal', accept(proposed(second))).receipt);
  assert.equal(call('wiki', {...ref,path}).values['customer/status'],'Updated');
  const citation = 'simmis:memory/'+STUDIO_FILES+'/'+GENERATION+'/' + record.revision + '/' + encodeURIComponent(path);
  assert.ok(call('post', {room:ref.room, command:uuid(), text:'Contact reviewed '+citation}).receipt);
  await page.goto(origin+'/?workspace=room.'+STUDIO);
  await page.getByRole('button',{name:'Preview record',exact:true}).click();
  const card = page.locator('.inline-record');
  await card.getByText('Elena Example',{exact:true}).waitFor();
  await card.getByText('Active',{exact:true}).waitFor();
  assert.equal(await card.getByText('elena@example.invalid').count(),0);
  await card.getByRole('button',{name:'Open revision'}).click();
  await page.getByRole('heading',{name:'Elena Example'}).waitFor();
  await page.getByText('elena@example.invalid',{exact:true}).waitFor();
  await page.getByRole('button',{name:'View source',exact:true}).click();
  const source = page.locator('.cm-content[aria-label="Record Markdown"]');
  await source.waitFor();
  assert.match(await source.innerText(), /party.name: "Elena Example"/);
  await page.getByRole('button',{name:'Back to note',exact:true}).click();
  await page.getByRole('button',{name:'Types',exact:true}).click();
  await page.getByRole('heading',{name:'Types',exact:true}).waitFor();
  console.log('Named contact proposal, MCP access, pinned preview and full record passed');
  const text = ['# Overview', '', '```clojure',
    '(simmis.ui/show [[:card "Summary" [["Contacts" "1"]]] [:table ["Stage"] [["Active"]]]])',
    '```', ''].join('\n');
  assert.ok(call('save-file',{...ref, path:'Overview.md', basis:call('files',ref).head,
    command:uuid(), text}).receipt);
  await page.goto(origin+'/?workspace=memory.'+STUDIO+'!!Overview.md');
  await page.getByRole('button',{name:/Run cell/}).click();
  const output = page.locator('.saved-cell .report-stack');
  await output.locator('.collection-card').getByText('Summary',{exact:true}).waitFor();
  await output.getByRole('cell',{name:'Active',exact:true}).waitFor();
  console.log('Composite saved cell rendered a card and table');
}

async function navigationTyping(page) {
  const hit=name=>page.getByRole('button',{name,exact:true}).first().click();
  await hit('Browse Research studio');
  const explorer=page.locator('.memory-explorer');
  const file=explorer.getByRole('button',{name:'Overview.md',exact:true});
  await file.waitFor();
  await hit('Markdown');
  const source=page.locator('.cm-content[aria-label="Markdown source"]');
  await source.press('Control+End');
  await page.evaluate(()=>{
    const shell=window.is?.simm?.desktop?.shell;
    window.railRenders=0;
    if(shell?.sidebar) {
      const fn=shell.sidebar;
      shell.sidebar=new Proxy(fn,{apply(f,self,args){
        window.railRenders++;
        return Reflect.apply(f,self,args);
      }});
      window.restoreRail=()=>{shell.sidebar=fn;};
    }
  });
  await source.pressSequentially(' draft');
  assert.match(await source.innerText(),/draft/);
  const field=explorer.getByRole('searchbox');
  await field.focus();
  const renders=await page.evaluate(()=>window.railRenders);
  assert.equal(renders,0,'Markdown edits should leave the sidebar alone');
  await field.pressSequentially('Overview');
  assert.equal(await page.evaluate(()=>window.railRenders),0,'file search should stay native until submitted');
  await page.evaluate(()=>window.restoreRail?.());
  await field.press('Enter');
  await explorer.getByRole('button',{name:'Clear file search'}).waitFor();
  await file.waitFor();
  await hit('Clear file search');
  assert.equal(await field.inputValue(),'');
  const filter=page.getByLabel('Find a room or memory');
  await filter.fill('Research studio');
  await page.locator('.nav-sidebar').getByRole('link',{name:'Team room',exact:true}).waitFor({state:'hidden'});
  await filter.fill('Overview');
  await filter.press('Enter');
  await page.locator('.search-results').getByRole('link',{name:/Overview.md/}).first().waitFor();
  assert.equal(await filter.inputValue(),'');
  await page.locator('.nav-sidebar').getByRole('link',{name:'Team room',exact:true}).waitFor();
  console.log('Markdown edits, native file search and immediate global search passed');
}

async function transcript(p) {
  const uuid=()=>require('node:crypto').randomUUID();
  const post=text=>['post',{room:STUDIO,command:uuid(),text}];
  const label='Transcript '+uuid().slice(0,6);
  const receipts=mcp(Array.from({length:54},(_,i)=>post(label+' **entry '+i+'**')),true);
  assert.ok(receipts.every(r=>r.receipt));
  await p.goto(origin+'/?workspace=room.'+STUDIO);
  const box=p.locator('.conversation-scroll').first();
  const rows=box.locator('[data-message]');
  await rows.getByText('entry 53',{exact:true}).waitFor();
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
  await rows.getByText('entry 0',{exact:true}).waitFor();
  await check();
  assert.ok(mcp([post(label+' live')],true)[0].receipt);
  await box.getByRole('button',{name:'Newer messages'}).waitFor();
  await check();
  await box.locator('.jump-live').click();
  await rows.getByText(label+' live',{exact:true}).waitFor();
  const composer=p.locator('.message-composer').first();
  await composer.getByRole('button',{name:'Attach file'}).click();
  const search=composer.getByLabel('Search files to cite');
  await search.fill('Calculation');await search.press('Enter');
  await composer.getByRole('button',{name:'Experiments/Calculation.md',exact:true}).click();
  assert.match(await composer.locator('simmis-message-box').evaluate(n=>n.value),/simmis:memory\/[0-9a-f-]{36}\/\d+\/[0-9a-f-]+\/Experiments%2FCalculation.md/);
  await composer.getByRole('button',{name:'Attach file'}).click();
  const [chooser] = await Promise.all([p.waitForEvent('filechooser'),
    composer.getByRole('button',{name:'Upload and attach'}).click()]);
  await chooser.setFiles({name:'Plan.txt',mimeType:'text/plain',buffer:Buffer.from('One small step')});
  await p.waitForFunction(()=>document.querySelector('.message-composer simmis-message-box').value.endsWith('/Plan.txt\n'));
  assert.match(await composer.locator('simmis-message-box').evaluate(n=>n.value),/Calculation.md\nsimmis:memory\/[0-9a-f-]{36}\//);
  assert.equal(mcp([['workspace',{room:STUDIO}]],true)[0].chat.at(-1).text,label+' live');
  const dropped=await p.evaluateHandle(()=>{
    const transfer=new DataTransfer();
    for(const name of ['First.txt','Second.txt']) transfer.items.add(new File(['Demo'],name,{type:'text/plain'}));
    return transfer;
  });
  p.once('dialog',d=>d.accept());
  await composer.dispatchEvent('dragover',{dataTransfer:dropped});
  await composer.dispatchEvent('drop',{dataTransfer:dropped});
  await p.waitForFunction(()=>document.querySelector('.message-composer simmis-message-box').value.endsWith('/Second.txt\n'));
  assert.match(await composer.locator('simmis-message-box').evaluate(n=>n.value),/First.txt\nsimmis:memory\/[0-9a-f-]{36}\//);
  assert.equal(mcp([['workspace',{room:STUDIO}]],true)[0].chat.at(-1).text,label+' live');
  const browse=p.getByLabel('Browse Research studio',{exact:true});
  if ((await browse.getAttribute('aria-expanded'))!=='true') await browse.click();
  await p.locator('.directory [data-file="Plan.txt"]').dragTo(composer.locator('simmis-message-box'));
  await p.waitForFunction(()=>document.querySelector('.message-composer simmis-message-box').value.endsWith('/Plan.txt\n'));
  console.log('Pinned history, arrival during reading, Markdown and draft-only attachments passed');
}

const saved = p => p.locator('.code-bar').getByText('Saved',{exact:true}).first().waitFor();

async function notebook(p,restored,open) {
  const path='Experiments/Calculation.md';
  const ref={room:STUDIO,memory:STUDIO_FILES,generation:GENERATION};
  const head=mcp([['files',ref]],true)[0].head;
  const text='# Test\n\nText **bold**\n\n```clojure\n(def x 40)\n(simmis.report/bars ["Status" "Count"] [["Ready" x] ["Review" 2]])\n(+ x 2)\n```';
  if (restored) {
    const [workspace]=mcp([['workspace',{room:STUDIO}]],true);
    assert.deepEqual(workspace.executions.map(x=>x.value),['41','42','43','42']);
    assert.ok(workspace.executions[1].basis);
    assert.ok(workspace.executions.slice(2).every(run=>!run.basis && !run.unit));
    assert.deepEqual(workspace.executions[1].report,{kind:'bars',columns:['Status','Count'],rows:[['Ready',40],['Review',2]]});
    assert.equal(mcp([['files',{...ref,path}]],true)[0].document.text,text.replace('**bold**','**bold**\nMore text'));
    return;
  }
  const ack=mcp([['save-file',{...ref,basis:head,path,text:text.replace('def x 40','def x 39'),command:require('crypto').randomUUID()}]],true)[0];assert.ok(ack.receipt,JSON.stringify(ack));
  await p.goto(origin+'/?workspace=memory.'+STUDIO+'!!'+encodeURIComponent(path));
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
  await p.getByText('Not saved',{exact:true}).waitFor();
  await src.evaluate(el=>window.originalProse=el);
  await src.press('Control+s');
  await saved(p);
  assert.ok(await src.evaluate(el=>el===window.originalProse && el===document.activeElement));
  assert.equal(await p.getByRole('button',{name:'Edit cell',exact:true}).count(),0);
  await p.locator('.saved-cell .cm-content').click();
  const code=p.locator('.cm-content[aria-label="Edit Clojure cell"]');
  const token=code.locator('.tok-string').first();
  await token.waitFor();
  const colors=await token.evaluate(el=>{
    const root=document.documentElement, original=root.getAttribute('data-theme');
    try {
      return ['light','dark'].map(theme=>{
        root.dataset.theme=theme;
        return getComputedStyle(el).color;
      });
    } finally {
      if (original===null) root.removeAttribute('data-theme');
      else root.dataset.theme=original;
    }
  });
  assert.deepEqual(colors,['rgb(34, 103, 71)','rgb(152, 214, 182)']);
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
  await p.getByRole('button',{name:'Save',exact:true}).click();
  await saved(p);
  const [result,graph,stale]=mcp([['files',{...ref,path}],['knowledge',{...ref,path}],['knowledge',{...ref,path,generation:ref.generation+1}]],true);
  assert.equal(result.document.text,text.replace('**bold**','**bold**\nMore text'));
  assert.equal(graph.revision,result.head);
  assert.ok(graph.outline.some(n=>n.kind==='FencedCodeBlock'));
  assert.equal(stale.error,'stale');
  assert.equal(mcp([['knowledge',{...ref,path}]])[0].error,'denied');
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
  const chart = p.locator('.notebook-page .report-table');
  assert.equal(await chart.getByRole('cell',{name:'Ready'}).innerText(),'Ready');
  assert.equal(await chart.locator('.report-track div').last().evaluate(el=>el.style.width),'5%');
  const scratch=p.locator('.cm-content[aria-label="Scratch Clojure"]');await scratch.click();await p.keyboard.insertText('(inc x)');await scratch.press('Control+Enter');
  await p.locator('summary').filter({hasText:'(inc x)'}).first().click();
  await p.getByText('⇒ 41',{exact:true}).first().waitFor();
  assert.deepEqual(await p.evaluate(()=>{watchPage.disconnect();return removed}),[]);
  assert.ok(await p.locator('.notebook details').first().evaluate(el=>el.open));
  console.log("Inline editing, saving in place, stable cell and REPL DOM passed");

  const listPath='Experiments/Outline.md';
  const outline='# Outline\n\n- First\n- Next\n  - Child';
  const [save]=mcp([['save-file',{...ref,basis:result.head,path:listPath,text:outline,command:require('crypto').randomUUID()}]],true);
  assert.ok(save.receipt,JSON.stringify(save));
  await p.goto(origin+'/?workspace=memory.'+STUDIO+'!!'+encodeURIComponent(listPath));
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
  await p.getByRole('button',{name:'Save',exact:true}).click();
  await saved(p);
  assert.equal(mcp([['files',{...ref,path:listPath}]],true)[0].document.text,outline+'\n  - Another');
  console.log('Outline subtree indent, outdent, continuation and source preservation passed');
  // Keep one draft while crossing a cell in both directions and following a link.
  const multi='Experiments/Sections.md';
  const original='# Sections\n\nSee [[Experiments/Calculation|calculation]] and `[[literal]]`.\n\n```clj\n(+ 1 2)\n```\n\nAfter the cell.\n';
  const [created]=mcp([['save-file',{...ref,path:multi,text:original,basis:mcp([['files',ref]],true)[0].head,
    command:require('crypto').randomUUID()}]],true);
  assert.ok(created.receipt);
  await p.goto(origin+'/?workspace=memory.'+STUDIO+'!!'+encodeURIComponent(multi));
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
  await p.getByRole('button',{name:'Save',exact:true}).click();
  await saved(p);
  const expected=original.replace('See ','Before. See ').replace('(+ 1 2)','(+ 1 2) ;; draft').replace('After the cell.','After the cell. More.');
  assert.equal(mcp([['files',{...ref,path:multi}]],true)[0].document.text,expected);
  console.log('Direct code and prose editing, wiki navigation and draft restoration passed');

}

async function backToNote(p,ref) {
  const path='Experiments/Return.md';
  const call=(op,args)=>mcp([[op,{...ref,...args}]],true)[0];
  const text='# Return\n\n<!-- simmis:block '+require('crypto').randomUUID()+' -->\n\nVisible.\n\n<!-- /simmis:block -->\n';
  assert.ok(call('save-file',{basis:call('files',{}).head,command:require('crypto').randomUUID(),path,text}).receipt);
  await p.goto(origin+'/?workspace=memory.'+STUDIO+'!!'+encodeURIComponent(path));
  const hit=name=>p.getByRole('button',{name,exact:true}).first().click();
  const note=p.locator('.notebook-page');
  const source=p.locator('.cm-content[aria-label="Markdown source"]');
  await hit('Markdown');await source.waitFor();
  await hit('Back to note');await note.waitFor();
  await note.locator('p').click();await hit('Markdown');await hit('Back to note');await note.waitFor();
  await hit('Markdown');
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
  await hit('Back to note'); await note.waitFor();await hit('Discard changes');
  await p.getByText('Visible.',{exact:true}).waitFor();
  // Text that is not saved survives a change from elsewhere. The person picks.
  const elsewhere=body=>assert.ok(call('save-file',{basis:call('files',{}).head,
    command:require('crypto').randomUUID(),path,text:text.replace('Visible.',body)}).receipt);
  const edit=async body=>{await note.locator('p').click();await source.press('Control+End');await p.keyboard.insertText(body);};
  await edit(' Mine.');elsewhere('Theirs.');
  await p.getByText('Changed elsewhere',{exact:true}).waitFor();
  assert.ok(await p.getByRole('button',{name:'Save',exact:true}).isDisabled());
  assert.match(await source.innerText(),/Visible\. Mine\./);
  await hit('Load the new version');
  await p.getByText('Theirs.',{exact:true}).waitFor();
  await edit(' Mine.');elsewhere('Again.');
  await hit('Keep mine');await hit('Save');await saved(p);
  assert.equal(call('files',{path}).document.text,text.replace('Visible.','Theirs. Mine.'));
  console.log('Markdown round trips and changes from elsewhere passed');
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
  const go=file=>p.goto(origin+'/?workspace=memory.'+STUDIO+'!!'+encodeURIComponent(file));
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
  await hit('Save');await saved(p);
  const source=read(path).document.text;
  assert.ok(source.startsWith(prefix));assert.ok(source.includes(id));assert.ok(source.includes('carefully. Yes.'));
  await hit('Block details');
  // The open panel keeps to its block when the page gets a new version
  write('save-file',{path,text:source+'\n\nAdded meanwhile.'});
  await note.getByText('Added meanwhile.',{exact:true}).waitFor();
  await p.context().grantPermissions(['clipboard-read','clipboard-write'],{origin});
  await hit('Copy block reference');
  await p.waitForFunction(async id=>(await navigator.clipboard.readText())==='[[Blocks/Method.md#^'+id+'|block]]',id);
  const prior=call('knowledge',{identity:id});
  assert.equal(prior.root.file,path);
  await p.locator('.block-panel').getByText('Move block',{exact:true}).click();
  await p.getByLabel('Destination file').fill(dest);await hit('Move here');
  await p.locator('.block-panel').waitFor({state:'hidden'});
  assert.ok(read(dest).document.text.includes(id));assert.ok(!read(path).document.text.includes(id));
  assert.equal(call('files',{locate:id,'as-of':prior['published-at']}).document.path,path);
  assert.equal(call('files',{locate:id}).document.path,dest);
  await p.goto(origin+'/?workspace='+encodeURIComponent('memory.'+STUDIO+'!'+prior.revision+'^'+id+'!'+dest));
  await p.getByText('Historical revision',{exact:true}).first().waitFor();
  await p.locator('.note-section[data-jump]').filter({hasText:'Measure carefully.'}).waitFor();
  await p.reload();
  await p.locator('.note-section[data-jump]').filter({hasText:'Measure carefully.'}).waitFor();
  await hit('Return to latest');
  await p.locator('.document-title').getByText('Results',{exact:true}).waitFor();
  const studio=mcp([['workspace',{room:STUDIO}]],true)[0];
  const msg=studio.chat.at(-1).id;
  const execution=studio.executions[0].command;
  write('save-file',{path:'Blocks/Link.md',text:'Read [[Blocks/Results.md#^'+id+'|the method]].\n\n[See conversation](simmis:message/'+STUDIO+'/'+msg+') [See receipt](simmis:execution/'+STUDIO+'/'+execution+')'});
  await go('Blocks/Link.md');await hit('See conversation');
  await p.locator('[data-message="'+msg+'"].anchored').waitFor();
  await go('Blocks/Link.md');await hit('See receipt');
  await p.locator('.conversation > .room-source pre').first().waitFor();
  await go('Blocks/Link.md');await hit('the method');
  await p.locator('.note-section[data-jump]').filter({hasText:'Measure carefully.'}).waitFor();
  const list='Blocks/List.md';
  write('save-file',{path:list,text:'# Tools\n\n## Workshop\n\n- Drill\n  - Battery\n- Saw\n\n## Office\n\nNone.\n'});
  await go(list);await hit('List actions');
  await p.getByLabel('Part of the list',{exact:true}).selectOption({label:'Battery'});
  await hit('Make item a block');
  await p.locator('.block-panel').waitFor({state:'hidden'});
  const item=read(list).document.text.match(/^  - Battery \^([0-9a-f-]{36})$/m)?.[1];assert.ok(item);
  await note.locator('li').getByText('Battery',{exact:true}).waitFor();
  assert.doesNotMatch(await note.innerText(),/\^/);
  write('save-file',{path:'Blocks/Link.md',text:'Charge the [[Blocks/List.md#^'+item+'|battery]].'});
  await go('Blocks/Link.md');await hit('battery');
  await p.locator('li[data-jump]').getByText('Battery',{exact:true}).waitFor();
  assert.equal(await p.locator('[data-jump]').count(),1);
  await hit('Section actions');await hit('Make section a block');
  await button('Block details').waitFor();
  assert.match(read(list).document.text,/\n<!-- simmis:block [0-9a-f-]{36} -->\n\n## Workshop[\s\S]*- Saw\n\n<!-- \/simmis:block -->\s*## Office\n/);
  console.log('Source-preserving block editing, list items and sections as blocks, atomic move and reference navigation passed');
}

async function arrangeFiles(page, call, ref) {
  const row = path => page.locator('.file-listing [data-file="'+path+'"]');
  const folder = path => page.locator('.file-listing summary[title="'+path+'"]');
  const undo = page.locator('.undo-change');
  const act = async (target, name) => { await target.hover(); await page.getByRole('button',{name,exact:true}).click(); };
  const answer = value => page.once('dialog',d => d.accept(value));
  const paths = () => call('files',ref).files.map(f => f.path).filter(p => p.endsWith('.txt')).sort();
  await act(row('First.txt'),'Delete First.txt');
  await row('First.txt').waitFor({state:'detached'});
  assert.deepEqual(paths(),['Second.txt']);
  await undo.getByText('Deleted First.txt',{exact:true}).waitFor();
  await undo.getByRole('button',{name:'Undo',exact:true}).click();
  await row('First.txt').waitFor();
  await undo.waitFor({state:'detached'});
  // Hidden from everybody, and shown again.
  const hidden = page.locator('.hidden-files');
  const before = call('files',{...ref}).revision;
  await row('First.txt').click({modifiers:['Control']});
  page.once('dialog',d => d.accept());
  await page.getByRole('button',{name:'Delete and hide',exact:true}).click();
  await row('First.txt').waitFor({state:'detached'});
  await undo.getByText(/Nobody can open any version/).waitFor();
  assert.equal(call('files',{...ref,path:'First.txt',revision:before}).error,'missing');
  await hidden.locator('summary').click();
  await hidden.getByRole('button',{name:'Show First.txt again',exact:true}).click();
  await hidden.waitFor({state:'detached'});
  assert.ok(call('files',{...ref,path:'First.txt',revision:before}).document);
  call('arrange-files',{...ref,kind:'restore',path:'First.txt',revision:before,command:require('node:crypto').randomUUID(),basis:call('files',ref).revision});
  await row('First.txt').waitFor();
  answer('Papers/Second.txt');
  await act(row('Second.txt'),'Rename or move Second.txt');
  await folder('Papers').waitFor();
  await row('First.txt').dragTo(folder('Papers'));
  await row('Papers/First.txt').waitFor();
  assert.deepEqual(paths(),['Papers/First.txt','Papers/Second.txt']);
  answer('Filed/Papers');
  await act(folder('Papers'),'Rename or move Papers');
  await row('Filed/Papers/First.txt').waitFor();
  await folder('Filed/Papers').dragTo(page.locator('.file-toolbar').first());
  await row('Papers/First.txt').waitFor();
  assert.deepEqual(paths(),['Papers/First.txt','Papers/Second.txt']);
  // Several at once: together into a folder, back again, and copied to another Memory.
  await row('Papers/First.txt').click({modifiers:['Control']});
  await row('Papers/Second.txt').click({modifiers:['Shift']});
  const marked = page.getByRole('group',{name:'Selected files',exact:true});
  await marked.getByText('2 selected',{exact:true}).waitFor();
  answer('Both');
  await marked.getByRole('button',{name:'Move',exact:true}).click();
  await row('Both/Second.txt').waitFor();
  assert.deepEqual(paths(),['Both/First.txt','Both/Second.txt']);
  await marked.waitFor({state:'detached'});
  await undo.getByRole('button',{name:'Undo',exact:true}).click();
  await folder('Papers').click({modifiers:['Control']});
  await marked.getByText('1 selected',{exact:true}).waitFor();
  await page.keyboard.press('Delete');
  await row('Papers/First.txt').waitFor({state:'detached'});
  assert.deepEqual(paths(),[]);
  await undo.getByRole('button',{name:'Undo',exact:true}).click();
  await folder('Papers').waitFor();
  await page.getByRole('link',{name:'Research studio · Memory',exact:true}).click({modifiers:['Shift']});
  await page.locator('.file-listing').nth(1).waitFor();
  const other = page.locator('.file-browser').filter({hasNot:page.locator('[data-file="Forecast.docx"]')});
  await folder('Papers').first().dragTo(other.locator('.file-toolbar').first());
  await other.locator('[data-file="Papers/Second.txt"]').waitFor();
  const studio = {room:STUDIO, memory:STUDIO_FILES, generation:GENERATION};
  assert.equal(call('files',{...studio,path:'Papers/First.txt'}).document.text,'Demo');
  assert.deepEqual(paths(),['Papers/First.txt','Papers/Second.txt']);
  await tabAction(page,'Research studio · Memory','Close');
  await page.locator('.file-listing').nth(1).waitFor({state:'detached'});
  const earlier = call('files',ref);
  assert.ok(call('save-file',{...ref,path:'Papers/First.txt',basis:earlier.head||earlier.revision,text:'Changed',
                              command:require('node:crypto').randomUUID()}).receipt);
  await row('Papers/First.txt').click();
  await page.getByText('Revision history',{exact:true}).click();
  await page.locator('.document-history .file-tree button').nth(1).click();
  await page.getByRole('button',{name:'Restore this version',exact:true}).click();
  await undo.getByText('Restored Papers/First.txt',{exact:true}).waitFor();
  assert.equal(call('files',{...ref,path:'Papers/First.txt'}).document.text,'Demo');
  await page.getByRole('button',{name:'All files',exact:true}).first().click();
  await row('Papers/First.txt').waitFor();
  console.log('Delete, undo, rename, move and restore of files passed');
}

// A pasted screenshot is saved to the room's Memory, attached to the draft, and shown in the chat.
async function issues(page) {
  const before = page.url();
  const button = name => page.getByRole('button',{name,exact:true});
  await page.getByLabel('Team message').fill('The printer jams');
  await page.getByLabel('Team message').press('Enter');
  const row = page.locator('.message-row').filter({hasText:'The printer jams'}).last();
  await row.hover();
  await row.getByRole('button',{name:'Make it an issue',exact:true}).click();
  await row.locator('.issue-in-room').waitFor();
  await page.getByRole('link',{name:'Issues',exact:true}).click();
  const card = title => page.locator('.issue-card').filter({hasText:title});
  await button('Add an issue').click();
  await page.getByLabel('Issue',{exact:true}).fill('Renew the contract');
  await button('Add').click();
  await card('Renew the contract').waitFor();
  const tops = await page.locator('.issue-column').evaluateAll(columns => columns.map(column => column.getBoundingClientRect().top));
  assert.ok(tops.length>1 && new Set(tops).size===1,'the columns of the board stand side by side');
  await card('The printer jams').click();
  await page.getByLabel('Responsible').selectOption({index:1});
  await page.getByText('Working on it',{exact:true}).waitFor();
  await button('Discuss it in the room').click();
  await page.locator('.thread-root').getByText('The printer jams').waitFor();
  await button('It is solved').first().click();
  await page.locator('.issue-page .issue-stage.good').waitFor();
  await button('All issues').click();
  await page.locator('.issue-column[aria-label="Done"]').getByText('The printer jams').waitFor();
  await page.getByRole('button',{name:/^Close Thread/}).click();
  await page.goto(before);
  await page.getByLabel('Team message').waitFor();
  console.log('Issues from a post and from the board, with their discussion, passed');
}

async function typingWhileRedrawn(page) {
  // Anything that changes on the page redraws the box with the draft of that
  // moment, and more letters arrive before the drawing is done.
  const input = page.getByLabel('Team message');
  const text = 'Every letter of this line stays where it was typed. '.repeat(4);
  await input.fill('');
  await page.evaluate(() => { window.redraws = setInterval(() => window.dispatchEvent(new PopStateEvent('popstate')), 7); });
  await input.press('Control+End');
  await page.keyboard.type(text, {delay:3});
  await page.evaluate(() => clearInterval(window.redraws));
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value), text);
  await input.fill('');
  console.log('Typing on while the box is redrawn passed');
}

async function pastedPicture(page) {
  const before = page.url();
  await page.goto(origin+'/?workspace=room.'+STUDIO);
  const input = page.getByLabel('Team message');
  await input.waitFor();
  const paste = kinds => input.evaluate(async (box, kinds) => {
    const canvas = Object.assign(document.createElement('canvas'), {width:900, height:500});
    const ink = canvas.getContext('2d'); ink.fillStyle = '#dde6ff'; ink.fillRect(0,0,900,500); ink.fillStyle = '#1b2a4a'; ink.font = '64px sans-serif'; ink.fillText('Total due: 418.20', 120, 260);
    const blob = await new Promise(done => canvas.toBlob(done));
    const data = new DataTransfer();
    if (kinds.includes('text')) data.setData('text/plain','Just text');
    data.items.add(new File([blob],'image.png',{type:'image/png'}));
    const event = new ClipboardEvent('paste',{bubbles:true,cancelable:true,clipboardData:data});
    box.dispatchEvent(event);
    return event.defaultPrevented;
  }, kinds);
  await paste(['text','image']);
  assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'Just text','text from an office program is pasted as text');
  await input.fill('');
  assert.equal(await paste(['image']),true);
  await page.waitForFunction(() => /simmis:memory\/\S*Pictures%2F\S+\.png/.test(document.querySelector('simmis-message-box').value));
  await input.press('Control+End');
  await page.keyboard.type('What is due?');
  await input.press('Enter');
  await page.locator('.message-body').getByText('What is due?',{exact:true}).waitFor();
  const shown = page.locator('.file-attachment .note-picture').last();
  await page.waitForFunction(() => [...document.querySelectorAll('.file-attachment .note-picture')].at(-1)?.naturalWidth === 900);
  assert.ok((await shown.boundingBox()).height <= 320);
  const path = await shown.getAttribute('alt');
  assert.match(path,/^Pictures\/\d{4}-\d\d-\d\d \d\d\.\d\d\.\d\d\.png$/);
  await input.fill('Here it is: ![[/memories/'+STUDIO_FILES+'/'+path+']]');
  await input.press('Enter');
  await page.waitForFunction(() => [...document.querySelectorAll('.message-body .note-picture')].at(-1)?.naturalWidth === 900);
  if (process.env.SHOT) await page.screenshot({path:process.env.SHOT});
  await shown.click();
  await page.waitForFunction(() => document.querySelector('.media-view > img')?.naturalWidth === 900);
  await page.goto(before);
  console.log('Pasted pictures are saved, attached and shown');
}

// Too large for the history: sent and played in parts.
async function large(page, call, ref) {
  const rate = 44100, size = 18 * 1024 * 1024, wav = Buffer.alloc(size, 128);
  wav.write('RIFF',0); wav.writeUInt32LE(size-8,4); wav.write('WAVEfmt ',8); wav.writeUInt32LE(16,16);
  wav.writeUInt16LE(1,20); wav.writeUInt16LE(1,22); wav.writeUInt32LE(rate,24); wav.writeUInt32LE(rate,28);
  wav.writeUInt16LE(1,32); wav.writeUInt16LE(8,34); wav.write('data',36); wav.writeUInt32LE(size-44,40);
  const file = path.join(fs.mkdtempSync(path.join(os.tmpdir(),'simmis-large-')),'Long.wav');
  fs.writeFileSync(file, wav);
  const [chooser] = await Promise.all([page.waitForEvent('filechooser'),
    page.getByRole('button',{name:'Upload file',exact:true}).click()]);
  await chooser.setFiles(file);
  const player = page.locator('.media-view > audio[src^="/play/"]');
  await player.waitFor();
  fs.rmSync(path.dirname(file),{recursive:true});
  await page.waitForFunction(() => document.querySelector('.media-view > audio')?.duration > 400);
  assert.ok(await player.evaluate(async audio => {
    audio.currentTime = 300; await new Promise(done => audio.addEventListener('seeked',done,{once:true})); return audio.currentTime >= 300; }));
  assert.equal(await page.getByRole('button',{name:'Write down what is said',exact:true}).count(),0);
  assert.equal(call('files',{...ref,path:'Long.wav'}).document.size,size);
  if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/large.png'});
  const [saved] = await Promise.all([page.waitForEvent('download'),
    page.getByRole('button',{name:'Download file',exact:true}).first().click()]);
  assert.equal(saved.suggestedFilename(),'Long.wav');
  assert.ok(fs.readFileSync(await saved.path()).equals(wav));
  // Its owner asks for it to be erased, and an admin decides. Here that is the same person.
  const place = page.url();
  page.once('dialog',d => d.accept());
  await page.getByRole('button',{name:'Erase for good…',exact:true}).click();
  await page.getByText('An admin was asked to erase this file for good.',{exact:true}).waitFor();
  await page.getByRole('button',{name:'People',exact:true}).click();
  const asked = page.getByRole('region',{name:'Files to erase for good',exact:true});
  await asked.getByText('Long.wav',{exact:true}).waitFor();
  if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/people.png'});
  page.once('dialog',d => d.accept());
  await asked.getByRole('button',{name:'Erase Long.wav for good',exact:true}).click();
  await asked.waitFor({state:'detached'});
  await page.goto(place);
  await page.getByText(/^This file was erased for good on /).waitFor();
  if (process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/erased.png'});
  assert.ok(call('arrange-files',{...ref,kind:'delete',command:require('node:crypto').randomUUID(),basis:call('files',ref).revision,
    files:[{path:'Long.wav'},{path:'.gitattributes'}]}).receipt);
  console.log('A large file passed');
  await page.getByRole('button',{name:'All files',exact:true}).first().click();
}

// Pictures, video and sound open in the browser; a note shows pictures of its own Memory.
async function media(page, call, ref) {
  const png = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==';
  const wav = Buffer.alloc(44 + 800, 128);
  wav.write('RIFF',0); wav.writeUInt32LE(836,4); wav.write('WAVEfmt ',8); wav.writeUInt32LE(16,16); wav.writeUInt16LE(1,20); wav.writeUInt16LE(1,22);
  wav.writeUInt32LE(8000,24); wav.writeUInt32LE(8000,28); wav.writeUInt16LE(1,32); wav.writeUInt16LE(8,34); wav.write('data',36); wav.writeUInt32LE(800,40);
  const webm = 'GkXfo59ChoEBQveBAULygQRC84EIQoKEd2VibUKHgQJChYECGFOAZwEAAAAAAAX+EU2bdLpNu4tTq4QVSalmU6yBoU27i1OrhBZUrmtTrIHWTbuMU6uEElTDZ1OsggEjTbuMU6uEHFO7a1OsggXo7AEAAAAAAABZAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAVSalmsCrXsYMPQkBNgIxMYXZmNjIuMy4xMDBXQYxMYXZmNjIuMy4xMDBEiYhAj0AAAAAAABZUrmvIrgEAAAAAAAA/14EBc8WI3ySpCPiuDLycgQAitZyDdW5kiIEAhoVWX1ZQOIOBASPjg4QL68IA4JCwgSC6gSCagQJVsIRVuYEBElTDZ/tzc59jwIBnyJlFo4dFTkNPREVSRIeMTGF2ZjYyLjMuMTAwc3PWY8CLY8WI3ySpCPiuDLxnyKFFo4dFTkNPREVSRIeUTGF2YzYyLjExLjEwMCBsaWJ2cHhnyKFFo4hEVVJBVElPTkSHkzAwOjAwOjAxLjAwMDAwMDAwMAAfQ7Z1RD/ngQCjQvuBAACAMBUAnQEqIAAgAAAHCIWFiIWEiAICAnW6JOn+A/g5+sHN07T9gf0vygnhb+A/gx7K+YB/iX4A8AH+A/xj+2f4D3/+kB/SL0AesB/QH0gP2r+AH9UP7p7h/8W/j13YfHvwz5zj07/WbLXvMfx6/KDSA/h5+QGYB/nn4T/jNlHPBQedz+Yfk9/YPQa/uXuCfyD+Lf2L8lP3t+gHqK/0a9rUTZwb6G+ZDUbbGaZ3HnT4OcCViQD+//8W+SVOYTWnlagaua4GlO6yBXCtSjZlvB3//nMP1p52BDYllDCi9qvwjonmzgbuf5cn8Gz+HU89k4bi/AY9QX4ZQfM5IiSI2Ji45urut7+XdcTDT9Ikp8l1VdnW2qkb5bMejrdvPD+CtS/Lz+yP/6FFeqG5/ZoLlBgKCX4x6lYBjGNLSk4Df+YMPdsQ/Uj1t1VS3QP95vP/9ph5oUlsTJNGQclHQd5B32kCq01WGhU+i6e236ayfoaZ6YCk8eSZUKAZiTfcWUUbZp9R3kH+Eytv8rv48s+Hg8YGo6FbZ3RHUOvwZUZCZzENxp3+MhmR3wxuJBhuLmzgl3LJMEu3bNT1nYvGRMf2kFMvvRT8+S5lUp9+8wCEVPaEiBXCSxId8+AenJwY65g6A/v/9FnmSuHes+itOb+Pmqz73pP/+2TIPB2r+jLmu78Z3Ep3WoHbPyJDNeK5Q4FVVr9eZ7f/8faGBZl+/9m54ieXUjkEh8DhC4qTpRfqiw1+JUUTMDunjFChd//Ist9sz7oqnLnQ4wwaQh6qN/7Mvuuk7TirntQ/G8Vywszu//kw72zrengq0HUvtKrAHD/UafmMBw47y0/lFroTGHu37lf8SNDg+gtxck1QTtWOSAMwmi3/550em5F4owKWmTf//UmGf+JSKQt2RIN/AK3RaJp8HxIadOBk0xAMOLoat9RSP1Q+ZZv9doL17J3x3/FG/yN1zQ+E0ILIqBV6576B2sREelI9wS+vEvaHiYebkNmFtt7BzBKMSXfAo7+BAMgAUQIABRCgABgHb/txBqgI3chDwPKQJWZfScqf1Qnx60AAa2YAP7118kSK5MsuZbJkwAA5IuGYAz6pjACjz4EBkADxAQAFEJwAGAAkQC/0AWxAUcAlbuc+ZiV5M8OCNJY2++8wAAqzft64/vgB92wBz64D1ZccC3xiLaY1ESKR7QAABSYxzyAEJkDkcgCj2oECWADxAQAFEKQAGAAkQC/0AWxAUcAlVp96E1s+Le/5ie/EnTcADtGhEICLgAB/fErA3vg8SKA1LT1N6+1/FMgIFo3mwVCfgAByTewIvsAAA0AWIJ+7PAp4AKPOgQMgADECAAUQtAAYAD2/5eAyc2GBgK3AIUTHvtm96n8cstDECkjPtkAATmqAD/B2DwMjP1GEnqJjQt9+1ybnQNd6YQ0ABDxgAhBFJC2AHFO7a5G7j7OBALeK94EB8YIBo/CBAw==';
  const files = {'Media/Dot.png':png, 'Media/Tone.wav':wav.toString('base64'), 'Media/Clip.webm':webm, 'Media/Broken.png':Buffer.from([0,1,2]).toString('base64')};
  const act = (name,cmd) => {
    const {receipt,error} = call(name,{...ref,basis:call('files',ref).head,command:require('node:crypto').randomUUID(),...cmd});
    assert.ok(receipt,`${name} ${cmd.path||""}: ${error}`);
  };
  const save = cmd => act('save-file',{'create-only':true,...cmd});
  for (const [path,base64] of Object.entries(files)) save({path,base64});
  save({path:'Media/Pictures.md',base64:Buffer.from('# Pictures\n\n![A dot](Dot.png)\n\n![[Media/Dot.png]]\n\n![Elsewhere](https://example.com/x.png)\n\nSee https://example.com/page or [the notes](https://example.com/notes), not [this](javascript:alert(1)).\n').toString('base64')});
  const open = async path => {
    await page.locator(`[data-file="${path}"]`).first().click();
  };
  const back = () => page.getByRole('button',{name:'All files',exact:true}).first().click();
  await open('Media/Dot.png');
  await page.waitForFunction(() => document.querySelector('.media-view > img')?.naturalWidth === 1);
  await back();
  for (const [path,tag] of [['Media/Tone.wav','audio'],['Media/Clip.webm','video']]) {
    await open(path);
    await page.waitForFunction(tag => document.querySelector(`.media-view > ${tag}`)?.duration > 0, tag);
    await back();
  }
  await open('Media/Broken.png');
  await page.getByText('Your browser cannot open this file').waitFor();
  await back();
  await open('Media/Pictures.md');
  await page.waitForFunction(() => { const all = [...document.querySelectorAll('.note-picture')]; return all.length === 2 && all.every(x => x.naturalWidth === 1); });
  await page.getByText('![Elsewhere](https://example.com/x.png)').waitFor();
  const web = page.locator('.reading-view .web-link');
  assert.deepEqual(await web.evaluateAll(xs => xs.map(x => [x.textContent, x.getAttribute('href'), x.target, x.rel])),
    [['https://example.com/page','https://example.com/page','_blank','noopener noreferrer'],['the notes','https://example.com/notes','_blank','noopener noreferrer']]);
  assert.deepEqual(await page.locator('.reading-view .web-host').allTextContents(), [' (example.com)']);
  await back();
  act('arrange-files',{kind:'delete',files:[...Object.keys(files),'Media/Pictures.md'].map(path => ({path}))});
  // The next step drops files on this listing.
  await page.locator('[data-file="Media/Dot.png"]').first().waitFor({state:'detached'});
}

async function workbook(page, call, ref) {
  const name = 'Workbook.xlsx';
  const cell = text => page.locator('simmis-sheet .sheet-cell').getByText(text,{exact:true});
  const cells = page.locator('simmis-sheet .sheet-scroll');
  const grid = () => call('files',{...ref,path:name,grid:true}).document.grid;
  await page.getByRole('button',{name:'New file',exact:true}).click();
  await page.getByRole('menuitem',{name:'Excel workbook',exact:true}).click();
  await cells.waitFor();
  const type = async (at, text) => {
    await page.getByLabel('Go to cell').fill(at);
    await page.keyboard.press('Enter');
    await page.keyboard.type(text);
    await page.keyboard.press('Enter');
  };
  await type('B1','20');
  await type('B2','22');
  await type('B3','=SUM(B1:B2)');
  await cell('42').waitFor();
  const save = page.locator('simmis-sheet').getByRole('button',{name:'Save',exact:true});
  await save.click();
  await save.waitFor({state:'hidden'});
  assert.match(JSON.stringify(grid()),/SUM\(B1:B2\)/);
  // Agents make the same changes. The open workbook follows.
  const latest = call('files',{...ref,path:name});
  assert.ok(call('save-file',{...ref,path:name,basis:latest.head||latest.revision,edits:[{sheet:'Sheet1',cell:'B1',number:30}],
                              command:require('node:crypto').randomUUID()}).receipt);
  await cell('52').waitFor();
  await page.getByRole('button',{name:'All files',exact:true}).first().click();
  const row = page.locator('.file-listing [data-file="'+name+'"]');
  await row.hover();
  await page.getByRole('button',{name:'Delete '+name,exact:true}).click();
  await row.waitFor({state:'detached'});
  console.log('New workbook, calculation, saving and an edit from outside passed');
}

// Text of older Windows programs is shown but not edited.
async function windowsText(page, call, ref) {
  const path = 'Invoice.vbs', back = page.getByRole('button',{name:'All files',exact:true}).first();
  assert.ok(call('save-file',{...ref,path,basis:call('files',ref).head,'create-only':true,base64:Buffer.from('MsgBox "Gr\u00fc\u00dfe"\r\n','latin1').toString('base64'),
                              command:require('node:crypto').randomUUID()}).receipt);
  await page.locator('.file-listing [data-file="'+path+'"]').click();
  await page.getByText(/^Read as Windows-1252/).waitFor();
  await page.locator('.file-editor').getByText('Gr\u00fc\u00dfe').waitFor();
  assert.equal(await page.locator('.file-editor [contenteditable="true"]').count(),0);
  await back.click();
  const row = page.locator('.file-listing [data-file="'+path+'"]');
  await row.hover();
  await page.getByRole('button',{name:'Delete '+path,exact:true}).click();
  await row.waitFor({state:'detached'});
  console.log('Text in Windows-1252 passed');
}

async function officeImport(page, call, ref) {
  const bytes = execFileSync('python3', ['-c', `
import io, sys, zipfile
out = io.BytesIO()
with zipfile.ZipFile(out, 'w') as z:
    z.writestr('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
    z.writestr('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
    z.writestr('word/document.xml', '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>Juniper shop forecast</w:t></w:r></w:p></w:body></w:document>')
sys.stdout.buffer.write(out.getvalue())`]);
  const name = 'Forecast.docx';
  const [chooser] = await Promise.all([page.waitForEvent('filechooser'),
    page.getByRole('button',{name:'Upload file',exact:true}).click()]);
  await chooser.setFiles({name, mimeType:'application/octet-stream', buffer:bytes});
  await page.getByText('Word preview',{exact:true}).waitFor();
  assert.equal(await page.locator('.office-table').isVisible(),false);
  assert.equal(call('files',{...ref,path:name}).document.base64, undefined);
  assert.equal(mcp([['files',{...ref,path:name,download:true}]])[0].error, 'denied');
  const save = page.getByRole('button',{name:'Download file',exact:true});
  const [download] = await Promise.all([page.waitForEvent('download'), save.click()]);
  assert.deepEqual(fs.readFileSync(await download.path()), bytes);
  const layout = page.frameLocator('.word-layout');
  await layout.getByText('Juniper shop forecast').waitFor();
  const paper = await layout.locator('section.docx').first().boundingBox();
  assert.ok(paper.width > 300 && paper.height > paper.width);
  await page.getByText('Corrections',{exact:true}).click();
  await page.getByRole('button',{name:'Juniper shop forecast',exact:true}).click();
  await page.getByLabel('Replacement text').fill('Juniper revised forecast');
  await page.getByRole('button',{name:'Save correction'}).click();
  await layout.getByText('Juniper revised forecast').waitFor();
  const dialog = page.getByRole('dialog',{name:'Edit '+name});
  const frame = page.frameLocator('.word-edit iframe');
  const append = async (current, text) => {
    await page.getByRole('button',{name:'Edit document',exact:true}).click();
    await frame.getByText(current,{exact:true}).first().click();
    await page.keyboard.press('End');
    await page.keyboard.type(text);
    await dialog.getByText('Unsaved edits').waitFor();
  };
  await append('Juniper revised forecast',' draft');
  const latest = call('files',{...ref,path:name});
  assert.ok(call('save-file',{...ref,path:name,basis:latest.head,base64:bytes.toString('base64'),
                              command:require('node:crypto').randomUUID()}).receipt);
  await dialog.getByText('Save revision').click();
  await dialog.getByText('Memory changed.',{exact:false}).waitFor();
  await frame.getByText('Juniper revised forecast draft').first().waitFor();
  const [draft] = await Promise.all([page.waitForEvent('download'), dialog.getByText('Download draft').click()]);
  assert.equal(draft.suggestedFilename(),name);
  page.once('dialog',d=>d.accept());
  await dialog.getByRole('button',{name:'Close'}).click();
  await layout.getByText('Juniper shop forecast').waitFor();
  await append('Juniper shop forecast',' updated');
  await dialog.getByText('Save revision').click();
  await dialog.waitFor({state:'detached'});
  await layout.getByText('Juniper shop forecast updated').waitFor();
  await page.getByRole('button',{name:'All files',exact:true}).first().click();
  const pdf = Buffer.from('%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 612 792]>>endobj\ntrailer<</Root 1 0 R>>');
  const [pdfs] = await Promise.all([page.waitForEvent('filechooser'),
    page.getByRole('button',{name:'Upload file',exact:true}).click()]);
  await pdfs.setFiles({name:'Letter.pdf', mimeType:'application/pdf', buffer:pdf});
  await page.locator('iframe.pdf-view[src^="blob:"]').waitFor();
  assert.deepEqual(await page.locator('.pdf-view').evaluate(async frame => {
    const blob = await (await fetch(frame.src)).blob(); return [blob.type, await blob.text()]; }), ['application/pdf', pdf.toString()]);
  await page.getByRole('button',{name:'All files',exact:true}).first().click();
  await media(page, call, ref);
  await large(page, call, ref);
  const batch = await page.evaluateHandle(() => {
    const data = new DataTransfer();
    for (const name of ['First.txt','Broken.docx','Second.txt']) data.items.add(new File(['Demo'],name));
    return data;
  });
  const skipped = page.waitForEvent('dialog').then(async d => { const text = d.message(); await d.accept(); return text; });
  await page.locator('.file-listing').dispatchEvent('drop',{dataTransfer:batch});
  assert.match(await skipped,/Not uploaded.*\n\nBroken\.docx$/s);
  const listed = page.locator('.file-listing [data-file="Second.txt"]');
  await listed.waitFor();
  const ticketed = page.waitForResponse(r => r.url().endsWith('/ticket') && r.ok());
  const [type, saved, address] = await listed.evaluate(button => {
    const data = new DataTransfer();
    button.dispatchEvent(new DragEvent('dragstart',{bubbles:true,dataTransfer:data}));
    return data.getData('DownloadURL').match(/^([^:]+):([^:]+):(.+)$/).slice(1);
  });
  assert.deepEqual([type,saved],['application/octet-stream','Second.txt']);
  await ticketed;
  assert.equal(await page.evaluate(async url => (await fetch(url)).text(), address),'Demo');
  assert.equal(await page.evaluate(async url => (await fetch(url)).status, address),404);
  // Side by side, a file dragged to another Memory is copied there.
  await page.getByRole('link',{name:'Research studio · Memory',exact:true}).click({modifiers:['Shift']});
  const listings = page.locator('.file-listing');
  await listings.nth(1).waitFor();
  const own = page.locator('.file-browser').filter({has:page.locator('[data-file="Forecast.docx"]')});
  const other = page.locator('.file-browser').filter({hasNot:page.locator('[data-file="Forecast.docx"]')});
  const studio = {room:STUDIO, memory:STUDIO_FILES, generation:GENERATION};
  const letter = own.locator('[data-file="Letter.pdf"]');
  await letter.dragTo(other.locator('.file-toolbar').first());
  await other.locator('[data-file="Letter.pdf"]').waitFor();
  assert.equal(call('files',{...studio,path:'Letter.pdf'}).document.size,pdf.length);
  const before = call('files',ref);
  assert.ok(before.files.some(f => f.path === 'Letter.pdf'));
  await letter.dragTo(own.locator('.file-toolbar').first());
  assert.equal(call('files',ref).head,before.head,'a drop within one Memory changes nothing');
  await tabAction(page,'Research studio · Memory','Close');
  await listings.nth(1).waitFor({state:'detached'});
  await arrangeFiles(page, call, ref);
  await workbook(page, call, ref);
  await windowsText(page, call, ref);
  console.log('Office import, preview, access and exact download passed');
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
    await page.getByLabel('Parent Memory').selectOption(STUDIO_FILES);
    await click('Create Memory');
  }
  await link(title).click();
  const {id, generation, parent} = call('rooms').owned.find(m => m.title === title);
  const ref = {memory:id,generation};
  assert.equal(parent,STUDIO_FILES);
  assert.equal(mcp([['files',ref]])[0].error,'denied');
  if (restored) {
    const {files} = call('files',ref);
    assert.ok(files.some(f => f.path === 'Forecast.docx'));
    assert.equal(call('files',{...ref,path:'Forecast.docx'}).document.office.rows[0].text,'Juniper shop forecast updated');
    assert.equal(call('files',{...ref,path:'Collections/Active clients.edn'}).document.domain.table.rows[0].title,'Elena Example');
    assert.deepEqual(call('wiki',{...ref,'as-type':'work-step'}).rows.map(r=>[r.path,r.title]),[['Procedures/Welcome.md','Welcome']]);
    await page.locator('.file-tree').getByRole('button',{name:'Welcome.md',exact:true}).click();
    await page.locator('.reading-view .wiki-link').filter({hasText:'Team notes'}).waitFor();
    assert.equal(call('workspace',{room:STUDIO}).chat.filter(m=>m.text.includes('Research plan')).length,1);
    console.log('Recovered standalone files, typed record and Guide turn');
    return;
  }
  const first = {command:uuid(),basis:'empty',path:'Notes.md',text:'Call back tomorrow.',...ref};
  const put = call('save-file',first);
  assert.ok(put.receipt, JSON.stringify(put));
  assert.deepEqual(put,call('save-file',first));
  assert.deepEqual(call('files',{...ref,'if-head':put.receipt.revision}),{'unchanged?':true});
  await ready('Notes.md');
  await officeImport(page, call, ref);
  await click('New file');
  await page.getByRole('menuitem',{name:'Word document',exact:true}).click();
  await page.locator('.open-document').first().waitFor();
  assert.equal(call('files',{...ref,path:'Document.docx'}).document.path,'Document.docx');
  call('arrange-files',{...ref,kind:'delete',command:uuid(),basis:call('files',ref).revision,files:[{path:'Document.docx'}]});
  await click('All files');
  await click('New file');
  await page.getByRole('menuitem',{name:'Note, text or code',exact:true}).click();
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
  assert.equal(await page.getByRole('button',{name:'Markdown',exact:true}).count(),0);
  await click('Return to latest');
  await click('All files');
  await page.locator('.file-browser summary').filter({hasText:/^Schemas$/}).click();
  await click('Set up CRM');
  await page.getByText('Customize Person',{exact:true}).click();
  await page.getByLabel('Name of the property or type').fill('preferred-language');
  await click('Add property');
  await page.getByLabel('Collection property').locator('option').filter({hasText:'Preferred language'}).waitFor({state:'attached'});
  await click('Customer');
  await click('New record');
  await click('Partner');
  await page.getByRole('textbox',{name:'Party · Name',exact:true}).fill('Elena Example');
  await page.getByRole('textbox',{name:'Person · Email',exact:true}).fill('elena@example.test');
  await page.getByRole('textbox',{name:'Customer · Status',exact:true}).fill('Active');
  await page.getByRole('textbox',{name:'Partner · Status',exact:true}).fill('Trial');
  await page.getByLabel('Record notes').fill('See [[Notes]]');
  await click('Save record');
  await page.getByRole('heading',{name:'Elena Example'}).waitFor();
  await page.locator('.collection-card .wiki-link').filter({hasText:'Notes'}).waitFor();
  // An ordinary page gets a type of its own, and keeps its name and text.
  await click('All files');
  await page.locator('.file-tree').getByRole('button',{name:'Welcome.md',exact:true}).click();
  await click('Add a type');
  await page.locator('summary').filter({hasText:/^New type$/}).click();
  await page.getByLabel('Name of the new type').fill('Work step');
  await click('Create type');
  await page.getByText('Customize Work step',{exact:true}).click();
  await page.getByLabel('Kind of property').selectOption('decimal');
  await page.getByLabel('Name of the property or type').fill('Hours');
  await click('Add property');
  await page.getByRole('spinbutton',{name:'Work step · Hours',exact:true}).fill('1.50');
  await click('Save properties');
  await page.locator('.page-types').getByText('1.50',{exact:true}).waitFor();
  const steps = call('wiki',{...ref,'as-type':'work-step'}).rows;
  assert.deepEqual(steps.map(r=>[r.path,r.title]),[['Procedures/Welcome.md','Welcome']]);
  // A file of the Memory says what people can do with such pages.
  const rules = `(def action {:title "Book time" :button "Book" :on :work-step
    :inputs [[:step :work-step] [:hours :decimal]] :says "Book {hours} h on {step}" :said "Booked {hours} h on {step}"})
(defn problem [_ {:keys [hours]}] (when-not (pos? hours) "Book at least some time."))
(defn changes [{:keys [row]} {:keys [step hours]}] [[:set step {:hours (+ hours (:hours (row step)))}]])`;
  assert.ok(call('save-file',{...ref,command:uuid(),basis:call('files',ref).head,path:'Actions/book.action.clj',text:rules}).receipt);
  const hours = value => page.locator('.page-types').getByText(value,{exact:true}).waitFor();
  await click('Book');
  await page.getByLabel('Hours',{exact:true}).fill('0');
  await click('Book');
  await page.getByText('Book at least some time.',{exact:true}).waitFor();
  await page.getByLabel('Hours',{exact:true}).fill('2.25');
  await click('Book');
  await page.getByText('Booked 2.25 h on Welcome',{exact:true}).waitFor();
  await hours('3.75');
  await page.locator('.undo-change').getByRole('button',{name:'Undo',exact:true}).click();
  await hours('1.50');
  await click('All files');
  await click('Types');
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
  await click('Types');
  await click('Matter');
  await click('New record');
  await page.getByRole('textbox',{name:'Matter · Title',exact:true}).fill('Initial assessment');
  await page.getByLabel('Search references').fill('Elena');
  await click('Search references');
  await page.getByRole('combobox',{name:'Matter · Client',exact:true}).selectOption({index:1});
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
  const attach = mode => call('link-memory',{command:uuid(),memory:id,destination:STUDIO,
      mode});
  assert.ok(attach('attach').receipt);
  const path = call('rooms').directory.find(r=>r.id===STUDIO).memories.find(m=>m.id===id);
  const via = {room:STUDIO, memory:id, generation:path.generation};
  assert.equal(call('save-file',{...first,...via,command:uuid()}).error,'denied');
  await link(title+' · Research studio').click();
  await ready('Notes.md');
  assert.equal(await page.getByRole('button',{name:'New file',exact:true}).count(),0);
  await page.locator('.file-tree').getByRole('button',{name:'Notes.md',exact:true}).click();
  await page.getByText('Call back tomorrow.',{exact:true}).waitFor();
  assert.equal(await page.getByRole('button',{name:'Markdown',exact:true}).count(),0);
  await page.getByLabel('Document actions').click();
  await click('Discuss revision');
  assert.match(await page.getByLabel('Team message').evaluate(n=>n.closest('simmis-message-box').value),/^simmis:memory\//);
  await click('Post message');
  const citation=page.getByRole('button',{name:'Open revision · Notes.md',exact:true}).first();
  const [note] = await Promise.all([page.waitForEvent('download'),
    page.getByRole('button',{name:'Download Notes.md',exact:true}).first().click()]);
  const savedNote = call('files',{...via,path:'Notes.md'}).document.text;
  assert.match(savedNote,/Call back tomorrow\.$/);
  assert.equal(fs.readFileSync(await note.path(),'utf8'),savedNote);
  await citation.hover();
  await page.locator('.directory .related-resource').first().waitFor();
  await page.mouse.move(0,0);
  await page.locator('.directory .related-resource').waitFor({state:'detached'});
  await citation.focus();
  await page.locator('.directory .related-resource').first().waitFor();
  await citation.click();
  await page.getByText('Historical revision',{exact:true}).waitFor();
  assert.ok(attach('detach').receipt);
  await link(title+' · Research studio').waitFor({state:'detached'});
  assert.equal(call('files',{...via,'if-head':put.receipt.revision}).error,'denied');
  const remaining = call('files',ref).files;
  assert.equal(remaining.filter(f => f.path !== 'Forecast.docx').length,10);
  assert.equal(remaining.filter(f => f.path === 'Forecast.docx').length,1);
  console.log('Standalone ownership, typed forms, Markdown history, wiki and read-only mounts passed');
  await link('Research studio').click();
  const studioPane = page.locator('.pane-frame').filter({has:page.getByRole('heading',{name:'Research studio',exact:true})});
  const context = studioPane.getByRole('button',{name:'Room context',exact:true});
  await context.waitFor();
  if ((await context.getAttribute('aria-expanded')) !== 'true') {
    await studioPane.getByRole('button',{name:'Participants'}).click();
  }
  await studioPane.locator('.context-body').waitFor();
  const inspect=page.getByRole('button',{name:'Inspect Guide',exact:true});
  await studioPane.getByRole('button',{name:'Room settings',exact:true}).click();
  await inspect.click();
  await page.locator('.room-source pre').filter({hasText:'room/commit'}).waitFor();
  const source = call('source',{room:STUDIO});
  assert.ok(source.files.includes('user.clj'));
  assert.equal(call("files",{room:STUDIO,memory:STUDIO_FILES,generation:GENERATION,revision:source.revision,path:"user.clj"}).document.text,call("source",{room:STUDIO,path:"user.clj",revision:source.revision}).text);
  await page.locator('.room-advanced > summary').click();
  await page.getByText(/Installed template ·/).click();
  await click('user.clj');
  await page.locator('.room-source pre').filter({hasText:call('source',{room:STUDIO,path:'user.clj',revision:source.revision}).text.slice(0,20)}).waitFor();
  await page.getByText('Guide checklist',{exact:true}).first().click();
  await page.getByLabel('Required checklist keys').first().fill('contact summary');
  page.once('dialog', dialog=>dialog.accept());
  await click('Review checklist');
  await page.getByText('Try @guide check contact summary',{exact:true}).first().waitFor();
  await click('Pause Guide');
  await ready('Enable Guide');
  assert.equal(call('post',{room:STUDIO,command:uuid(),text:'@guide help'}).error,'paused');
  await click('Enable Guide');
  await ready('Pause Guide');
  await click('Back to conversation');
  await context.click();
  await page.getByLabel('Team message').fill('@gu');
  await page.getByLabel('Team message').press('Enter');
  assert.equal(await page.getByLabel('Team message').evaluate(n=>n.closest('simmis-message-box').value),'@guide ');
  await page.getByLabel('Team message').fill('/res');
  await page.getByLabel('Team message').press('Enter');
  assert.equal(await page.getByLabel('Team message').evaluate(n=>n.closest('simmis-message-box').value),'@guide research ');
  await page.getByLabel('Team message').fill('@guide research callback delays');
  await click('Post message');
  await page.locator('[data-message]').getByText(/Research plan — callback delays/).first().waitFor();
  await page.getByText('Guide activity',{exact:true}).first().click();
  await page.getByText(/0 model calls/).first().waitFor();
  await ready('Inspect program');
  await tabAction(page, 'Research studio', 'Duplicate');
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
  await ready('Open room');
  assert.equal(await page.getByRole('button',{name:'Open room',exact:true}).count(),1);
  const threadPane = page.locator('section.column').filter({has:page.locator('.thread-root')});
  const rootText = await threadPane.locator('.thread-root p').innerText();
  await threadPane.getByLabel('Team message').fill('Implicit thread reply');
  await threadPane.getByRole('button',{name:'Post message'}).click();
  await threadPane.getByText('Implicit thread reply',{exact:true}).waitFor();
  const messages = call('workspace',{room:STUDIO}).chat;
  assert.equal(messages.find(m=>m.text==='Implicit thread reply').reply, messages.find(m=>m.text===rootText).id);
  await click('Open room');
  await click('Join columns');
  const draft = page.getByLabel('Team message', {exact:true});
  await draft.fill('Pending room note');
  await click('Conversations');
  const rows = page.getByRole('region',{name:'Room conversations'});
  const row = rows.getByRole('button').filter({hasText:'Implicit thread reply'});
  await row.waitFor();
  assert.equal(await row.count(),1);
  await row.click();
  await threadPane.getByText('Implicit thread reply',{exact:true}).waitFor();
  assert.equal(await threadPane.locator('.thread-root p').innerText(),rootText);
  await click('Open room');
  await click('Join columns');
  await click('Chat');
  await page.locator('.conversation-scroll').waitFor();
  assert.equal(await draft.evaluate(n=>n.closest('simmis-message-box').value),'Pending room note');
  await draft.fill('');
  console.log('Room source, inspected SCI Guide, pause, research and independent thread panes passed');
}

async function sharedMemory(page, restored) {
  const link = name => page.getByRole('link', {name,exact:true});
  const click = name => page.getByRole('button', {name,exact:true}).first().click();
  const [before] = mcp([['rooms',{}]],true);
  if (!restored) {
    await page.getByText('+ Add room',{exact:true}).click();
    assert.equal(await page.getByLabel('Parent room').inputValue(),'');
    await click('Add child under Team room');
    await page.getByLabel('Parent room').locator('option[value="'+TEAM+'"]:checked').waitFor({state:'attached'});
    assert.equal(await page.getByLabel('Parent room').inputValue(),TEAM);
    await page.getByLabel('Room name').fill('Case review');
    await click('Create room');
  }
  await link('Case review').waitFor();
  const [roster] = mcp([['rooms',{}]],true);
  const room = roster.directory.find(r => r.title === 'Case review').id;
  const child = roster.directory.find(r=>r.id===room);
  assert.equal(child.parent,TEAM);
  assert.equal(child.memories.find(m=>m['native?']).title,restored?'Case files':'Case review');
  assert.equal(roster.settings.organization.people.length,3);
  const [created,team] = mcp([['workspace',{room}],['workspace',{room:TEAM}]],true);
  for (const desk of [created,team]) {
    assert.equal(desk.models.microdollars,10000000);
    assert.deepEqual(desk.models.routes,['rehearsal']);
  }
  assert.notEqual(child.native,room);
  const project=child.memories.find(m=>m['native?']);
  assert.equal(project.id,child.native);
  const [installed]=mcp([['files',{room,memory:project.id,generation:project.generation,
    revision:created.source.revision,path:'AGENTS.md'}]],true);
  assert.match(installed.document.text,/Memory marked project/);
  assert.notEqual(created.source.repository,team.source.repository);
  await page.locator('.room-children').getByRole('link',{name:'Case review',exact:true}).waitFor();
  assert.equal(roster.rooms.length,4);
  const [visible, forbidden] = mcp([['rooms',{}],['workspace',{room}]]);
  assert.equal(visible.settings.system,undefined);
  assert.equal(visible.settings.organization,undefined);
  assert.deepEqual(visible.settings.people.map(p=>p.name),['Admin','Robin Vale','Team colleague']);
  assert.ok(!JSON.stringify(visible.settings).includes('@example.invalid'));
  const teamView=visible.directory.find(r=>r.id===TEAM);
  assert.equal(teamView['manage-room?'],false);
  assert.equal(teamView.memories[0]['rename?'],false);
  assert.equal(visible.directory.find(r=>r['personal?'])['manage-room?'],true);
  assert.deepEqual(new Set(visible.rooms),new Set([TEAM,visible.directory.find(r=>r['personal?']).id]));
  assert.equal(forbidden.error,'denied');
  if (restored) {
    assert.equal(child.memories.length,2);
    const shared = roster.directory.find(r=>r.id===STUDIO).memories.find(m=>m.id===child.native);
    assert.equal(shared['read-only?'],true);
    const [document] = mcp([['document',{room:STUDIO,memory:shared.id,generation:shared.generation}]],true);
    assert.equal(document.memory,shared.id);
    await link('Team room · Case review').click();
    await page.locator('.file-panes').getByRole('button',{name:'AGENTS.md',exact:true}).waitFor();
    assert.equal(await page.getByRole('button',{name:'New file',exact:true}).count(),0);
    return;
  }
  const [again,receipt] = mcp([['create-room',{command:room,title:'Case review',parent:TEAM}],
                               ['receipt',{command:room}]],true);
  assert.equal(again.receipt.command,room);
  assert.equal(receipt.recorded,true);
  assert.equal(again.receipt.id,room);
  const [wrong, missing, own] = mcp([
    ['create-room',{command:room,title:'Case review',parent:STUDIO}],
    ['create-room',{command:require('node:crypto').randomUUID(),title:'Orphan',parent:require('node:crypto').randomUUID()}],
    ['document',{room,memory:child.native,generation:child.memories[0].generation}]],true);
  assert.equal(wrong.error,'conflict');
  assert.equal(missing.error,'denied');
  assert.equal(own.memory,child.native);
  await link('Case review').hover();
  await page.locator('.related-resource').getByRole('link',{name:'Case review · Memory',exact:true}).waitFor();
  await page.mouse.move(0,0);
  await link('Case review · Memory').focus();
  await page.locator('.related-resource').getByRole('link',{name:'Case review',exact:true}).waitFor();
  await click('Settings');
  const settings=page.locator('.room-preferences');
  await settings.getByText('Personal settings').waitFor();
  assert.equal(await settings.locator('.settings-rename').count(),0);
  assert.deepEqual(await settings.locator('.access-list h3').allTextContents(),['Access tokens']);
  assert.equal(await settings.getByText('Template for new rooms').count(),0);
  assert.equal(child['manage-room?'],true);
  await settings.getByLabel('Appearance').selectOption('dark');
  await page.locator('html[data-theme="dark"]').waitFor();
  await settings.getByLabel('Appearance').selectOption('light');
  await page.locator('html[data-theme="light"]').waitFor();
  await link('Case review · Memory').click();
  await click('Memory settings');
  const rename=settings.getByLabel('Memory name for Case review',{exact:true});
  assert.equal(await rename.inputValue(),'Case review');
  await rename.fill('Case files');
  await rename.press('Enter');
  await link('Case files').waitFor();
  const filter=page.getByLabel('Find a room or memory');
  await filter.fill('Case files');
  await link('Case review').waitFor();
  await filter.fill('Case review');
  await link('Case files').waitFor();
  await filter.fill('Case files');
  await filter.press('Enter');
  const results=page.locator('.search-results');
  await results.getByRole('link',{name:'Case files',exact:true}).waitFor();
  const [found]=mcp([['search',{query:'Case files'}]],true);
  assert.ok(found.groups.some(g=>g.title==='Case files' && g['matched?']));
  await filter.fill('AGENTS');
  await filter.press('Enter');
  await results.getByRole('link',{name:/AGENTS.md/}).first().waitFor();
  await click('Close Search');
  await results.waitFor({state:'detached'});
  await link('Case files').click();
  await click('Document context');
  await page.locator('.context-body').getByRole('button',{name:'Case review',exact:true}).waitFor();
  await click('Document context');
  await link('Case review').click();
  await click('Room context');
  await click('Dock below');
  await page.getByRole('separator',{name:'Context height'}).waitFor();
  await click('Dock at right');
  await page.getByRole('separator',{name:'Context height'}).waitFor({state:'hidden'});
  assert.equal(await page.locator('.context-body .mount-picker').count(),0);
  await click('Room settings');
  if (!await page.getByLabel('Find a Memory',{exact:true}).isVisible())
    await page.getByText('Attach Memory',{exact:true}).click();
  await click('Attach Team room');
  await click('Use Team room by default');
  await page.locator('.path-row').filter({hasText:'Team room'}).getByText('Default',{exact:true}).waitFor();
  await click('Back to conversation');
  await click('Open Team room');
  await page.locator('.file-panes').getByRole('button',{name:'AGENTS.md',exact:true}).waitFor();
  assert.equal(await page.getByRole('button',{name:'New file',exact:true}).count(),0);
  const [current] = mcp([['rooms',{}]],true);
  const path = current.directory.find(r=>r.id===room).memories.find(m=>m.id===TEAM_FILES);
  const args = {room,memory:TEAM_FILES,generation:path.generation};
  const [read] = mcp([['document',args]],true);
  assert.equal(read.memory,TEAM_FILES);
  assert.equal(mcp([['document',args]])[0].error,'denied');
  await click('Pin Team room · Case review');
  await click('Memory settings');
  await settings.getByText('Read only through Case review.').waitFor();
  // Its owner may rename it from anywhere it is attached.
  assert.equal(await settings.locator('.settings-rename').count(),1);
  await link('Case review').click();
  await click('Room settings');
  page.once('dialog',d=>d.accept());
  await click('Detach Team room');
  await page.getByRole('button',{name:'Close Team room · Case review · Settings',exact:true}).waitFor({state:'detached'});
  await link('Team room · Case review').waitFor({state:'detached'});
  await page.getByRole('button',{name:'Unpin Team room · Case review'}).waitFor({state:'detached'});
  if (!await page.getByLabel('Find a Memory',{exact:true}).isVisible())
    await page.getByText('Attach Memory',{exact:true}).click();
  await click('Attach Team room');
  await link('Team room · Case review').waitFor();
  assert.equal(mcp([['document',args]],true)[0].error,'stale');
  await link('Team room · Memory').click();
  await page.getByRole('button',{name:'New file',exact:true}).waitFor();
  await tabAction(page, 'Team room · Memory', 'Duplicate');
  await tabAction(page, 'Team room · Memory · 2', 'Duplicate');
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
    destination:STUDIO,memory:child.native,mode:'attach'}]],true);
  assert.equal(attached.receipt.memory,child.native);
  console.log('Private creation, MCP replay, explicit sharing, grant changes and three columns passed');
}

async function checkAssignmentPanel(page) {
  const settings = page.locator('.assignment').filter({hasText: '@mira'}).first();
  const sizes = await settings.evaluate(el => {
    const dock = el.closest('.room-settings');
    return {overflow: dock.scrollWidth - dock.clientWidth,
            controls: Array.from(el.querySelectorAll('select'), s => s.offsetHeight)};
  });
  assert.ok(sizes.overflow <= 1, 'Room controls fit the settings tab');
  assert.equal(sizes.controls.length, 4);
  assert.ok(sizes.controls.every(h => h > 0 && h <= 44), 'Selectors stay on one line');
}

async function studioRun(page, restored) {
  const room = STUDIO;
  const call = (name,args) => mcp([[name,{room,...args}]],true)[0];
  if (!restored) {
    const view = call('workspace',{});
    const agent = view.agents.find(a=>a.handle==='@mira').id;
    assert.equal(view.models.microdollars,10000000);
    assert.deepEqual(view.models.routes,['rehearsal']);
    assert.equal(view.agents.find(a=>a.id===agent).policy,'contextual');
    await page.getByRole('link',{name:'Research studio',exact:true}).click();
    assert.equal(await page.getByLabel('Send as',{exact:true}).count(),0);
    await page.getByRole('button',{name:'Participants',exact:true}).click();
    assert.equal(await page.getByText('Room message',{exact:true}).count(),0);
    await page.getByRole('button',{name:'Room settings',exact:true}).click();
    await page.locator('.assignment-name').filter({hasText:'@mira'}).click();
    await page.getByText('Instructions',{exact:true}).click();
    await checkAssignmentPanel(page);
    await page.getByLabel('Room instructions for @mira').fill('Always include units.');
    await page.getByRole('button',{name:'Save and start fresh'}).click();
    await page.getByLabel('Room instructions for @mira').waitFor({state:'hidden'});
    const changed=call('workspace',{}).agents.find(a=>a.id===agent);
    assert.equal(changed.instructions,'Always include units.');
    await page.getByRole('button',{name:'Back to conversation',exact:true}).click();
    assert.equal(await page.getByText('One-off request',{exact:true}).count(),0);
    const detached = view.chat.find(x=>x.text.startsWith('simmis:memory/')).text.trim();
    assert.equal(call('ask-model',{agent,route:'rehearsal',text:'Check',citation:detached,
      command:require('node:crypto').randomUUID()}).error,'denied');
    const {generation}=mcp([['rooms',{}]],true)[0].directory.find(r=>r.id===STUDIO).memories.find(m=>m.id===STUDIO_FILES);
    const {head}=call('files',{memory:STUDIO_FILES,generation});
    const citation='simmis:memory/'+STUDIO_FILES+'/'+generation+'/'+head+'/Experiments%2FCalculation.md';
    await page.getByRole('button',{name:'Room context',exact:true}).click();
    // Explicit pinned reads remain available to programmatic callers.
    const request=call('ask-model',{agent,route:'rehearsal',citation,
      text:'Compare these fictional hypotheses '+citation,command:require('node:crypto').randomUUID()});
    assert.equal(request.error,undefined);
    await page.locator('[data-message]').getByText(/Local rehearsal. Nothing was charged. No prompt left/).first().waitFor();
    await page.locator('.active-speaker').waitFor({state:'detached'});
    assert.doesNotMatch(await page.locator('.message-composer').first().innerText(), /wallet closed|charged|budget left/);
  }
  if (!restored) {
    await page.getByRole('button',{name:'Participants',exact:true}).click();
    await page.locator('.context-jumps').getByRole('button',{name:'Activity'}).click();
    const panel=page.locator('.room-activity-panel');
    await panel.getByRole('button',{name:'Automations'}).click();
    await panel.getByText("Recurring research",{exact:true}).waitFor();
    await panel.getByText(/Ask a room agent/).waitFor();
    await panel.getByText("Local Guide",{exact:true}).click();
    await panel.getByText(/Responds to @guide/).waitFor();
    await panel.getByRole('button',{name:'Waiting'}).click();
    await panel.getByRole('button',{name:'Review history'}).waitFor();
    await panel.getByRole('button',{name:'Runs',exact:true}).click();
    const run=page.locator('.room-runs .run-entry').first();
    await run.locator('summary').first().click();
    await run.getByText(/wallet closed/).waitFor();
    await run.getByRole('button',{name:'Inspect child Runs'}).click();
    await run.getByText(/No visible child Runs/).waitFor();
    await page.getByRole('button',{name:'Room context',exact:true}).click();
  }
  const {models} = call('workspace',{});
  assert.equal(models.microdollars,10000000);
  assert.equal(models.runs.length,1);
  const receipt=call('model-run',{run:models.runs[0].run}).run;
  assert.ok(receipt.source.path);
  assert.equal(receipt.status,'completed');
  assert.equal(receipt['settled?'],true);
  assert.equal(receipt.charged,0);
  assert.equal(receipt['execution-status'],'completed');
  assert.equal(receipt.accounting.granted+receipt.accounting.drawn,receipt.accounting.returned+receipt.charged);
  assert.equal(receipt.accounting.forfeited,0);
  assert.equal(receipt.harness['model-steps'],1);
  assert.ok(receipt.context.tools.includes('read_file'));
  assert.equal(receipt.context['prompt-id'],receipt.harness['prompt-id']);
  assert.equal(receipt['published?'],true);
  await page.locator('a.nav-item').filter({hasText:'Timelines'}).click();
  await page.getByLabel('History room').selectOption(STUDIO);
  const history = page.locator('.activity-view');
  await page.getByLabel('Timeline source').selectOption('timeline');
  const overview=history.locator('.memory-timeline');
  await overview.getByText('Current main',{exact:true}).waitFor();
  const current=await overview.locator('.timeline-cut').getAttribute('data-revision');
  const slider=overview.getByLabel('Published revision');
  await slider.press('Home');
  await overview.getByText('Past revision',{exact:true}).waitFor();
  assert.notEqual(await overview.locator('.timeline-cut').getAttribute('data-revision'),current);
  await overview.getByRole('button',{name:'Reset selection'}).click();
  await overview.getByText('Current main',{exact:true}).waitFor();
  await page.getByLabel('Timeline source').selectOption('runs');
  await history.locator('a[href*="message"]').filter({hasText:'Reply'}).first().waitFor();
  assert.ok(await history.locator('code[title="'+receipt.run+'"]').count());
  await history.getByRole('button',{name:'Graph'}).click();
  await history.locator('.ancestry-dot.main').waitFor();
  const head=call('file-history',{memory:STUDIO_FILES,generation:mcp([['rooms',{}]],true)[0].directory.find(r=>r.id===STUDIO).memories.find(m=>m.id===STUDIO_FILES).generation});
  assert.equal(await history.locator('.ancestry-row').first().getAttribute('data-revision'),head.revision);
  await history.locator('a[href*="revision"]').first().click();
  await page.getByText('Historical revision',{exact:true}).first().waitFor();
  assert.equal(await page.getByRole('button',{name:'New file',exact:true}).count(),0);
  await page.goBack();
  await history.getByRole('button',{name:'Timeline',exact:true}).click();
  await page.getByLabel('Timeline source').selectOption('messages');
  if (restored) {
    await history.getByRole('button',{name:'Older',exact:true}).click();
    await history.getByText(/entry 0\b/).first().waitFor();
    await history.getByRole('button',{name:'Newer',exact:true}).click();
    await history.getByText(/entry 53\b/).first().waitFor();
  }
  await history.locator('a[href*="message"]').first().click();
  await page.locator('.message-row.anchored').waitFor();
  assert.equal(call('workspace',{}).models.runs.length,models.runs.length);
  console.log('Studio Run, passive History, pinned revisions and message navigation passed');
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
    // A first question in a new room explains itself and leads to the setting.
    await page.getByLabel('Team message').fill('@var are you there?');
    await page.getByLabel('Team message').press('Enter');
    const silence=page.locator('[data-message]').filter({hasText:'are you there?'}).getByRole('status');
    await silence.getByText('@var cannot answer. This room has no model yet. Change that, then ask again.').waitFor();
    await silence.getByRole('button',{name:'Choose a model',exact:true}).click();
    await page.getByLabel('Room model',{exact:true}).waitFor();
    await page.getByRole('button',{name:'Back to conversation',exact:true}).click();
    await silence.waitFor();
    await page.getByRole('button',{name:'Room context',exact:true}).click();
    assert.equal(await page.getByLabel('Room model',{exact:true}).isVisible(),false);
    await page.getByRole('button',{name:'Room settings',exact:true}).click();
    await page.getByText('Add an agent',{exact:true}).click();
    await page.getByLabel('Agent name').fill('Ada');
    await page.getByLabel('Agent handle').fill('ada');
    await page.getByLabel('Agent persona').selectOption('reviewer');
    await page.getByLabel('Response policy',{exact:true}).selectOption('mention');
    await page.getByRole('button',{name:'Add agent',exact:true}).click();
    await page.locator('.assignment-name').filter({hasText:'@ada'}).click();
    await page.getByLabel('Response policy for @ada').waitFor();
    await page.locator('.room-advanced > summary').click();
    await page.getByLabel('Room model',{exact:true}).selectOption('rehearsal');
    await page.waitForFunction(()=>document.querySelector('[aria-label="Room model"]')?.value==='rehearsal');
    assert.equal(await page.getByLabel('Direct reply model for @var').inputValue(),'inherit');
    await page.getByRole('button',{name:'Back to conversation',exact:true}).click();
    await silence.waitFor({state:'detached'});
    await page.getByRole('button',{name:'Room context',exact:true}).click();
    const input=page.getByLabel('Team message');
    await input.fill('Can you summarize the meeting?');
    await page.getByRole('button',{name:'Send to Vár'}).waitFor();
    await input.press('Enter');
    await page.locator('[data-message]').getByText(/Local rehearsal. Nothing was charged/).first().waitFor();
    await page.locator('.active-speaker').waitFor({state:'detached'});
    assert.doesNotMatch(await page.locator('.message-composer').first().innerText(), /wallet closed|charged|budget left/);
    assert.equal(await page.getByRole('button',{name:/Rehearse with|Ask @var via/}).count(),0);
    await input.fill('@va');
    await input.press('Enter');
    assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'@var ');
    await input.fill('@var review my meeting notes');
    await page.getByRole('button',{name:'Send to Vár'}).waitFor();
    await input.press('Enter');
    await page.locator('[data-message]').getByText(/Local rehearsal. Nothing was charged/).nth(1).waitFor();
    await page.locator('.active-speaker').waitFor({state:'detached'});
    assert.doesNotMatch(await page.locator('.message-composer').first().innerText(), /wallet closed|charged|budget left/);
    // Each question has a thread of its own. The answer below it is no hidden reply.
    assert.equal(await page.locator('.thread-summary').count(),0);
    const asked = page.locator('[data-message]').filter({hasText:'@var review my meeting notes'}).first();
    await asked.hover();
    await asked.getByRole('button',{name:'Open thread'}).click();
    const side = page.locator('section.column').filter({has:page.locator('.thread-root')});
    await side.getByLabel('Team message').fill('And the second page?');
    await side.getByRole('button',{name:'Send to Vár'}).waitFor();
    await side.getByLabel('Team message').fill('');
    await page.getByRole('button',{name:'Close Thread · My assistants'}).click();
    await side.waitFor({state:'detached'});
    await input.fill('Please @typo check');
    await input.press('Enter');
    await page.getByText(/Action refused · unknown-mention/).first().waitFor();
    await input.fill('Please @ad');
    await input.press('Enter');
    assert.equal(await input.evaluate(n=>n.closest('simmis-message-box').value),'Please @ada ');
    await input.fill('Please @ada review the draft');
    await input.press('Enter');
  }
  // An SCI assignment has no model Run. Its direct reply still belongs in the room.
  await page.getByRole('log',{name:'Room messages'}).locator('[data-message]').getByText('Ada',{exact:true}).waitFor();
  await page.getByRole('button',{name:'Open My assistants',exact:true}).waitFor();
  const workspace = (r,admin) => mcp([['workspace',{room:r.id}]],admin)[0];
  assert.equal(workspace(mine,true).chat.length,7);
  assert.equal(workspace(mine,true).agents.find(a=>a.handle==='@var').route,'rehearsal');
  assert.equal(workspace(mine,true).models.microdollars,10000000);
  const theirs = workspace(peer,false);
  assert.equal(theirs.chat.length,0);
  assert.equal(theirs.agents.filter(a=>a.handle==='@var').length,1);
  assert.equal(theirs.agents.some(a=>a.handle==='@ada'),false);
  if (!restored) {
    const command = () => require('node:crypto').randomUUID();
    const change = {agent:theirs.agents.find(a=>a.handle==='@var').id,basis:theirs['agent-version'],policy:'manual'};
    const [denied,changed] = mcp([['set-agent',{...change,room:TEAM,command:command()}],
                                 ['set-agent',{...change,room:peer.id,command:command()}]]);
    assert.equal(denied.error,'denied');
    assert.ok(changed.receipt);
  }
  assert.equal(workspace(peer,false).agents.find(a=>a.handle==='@var').policy,'manual');
  assert.equal(workspace(mine,true).agents.find(a=>a.handle==='@var').policy,'contextual');
  console.log('Per-user assistants, mention completion and selective local reply passed');
}

// An admin adds someone, who chooses a password through the link they were sent.
async function invitation(page, context, button) {
  const standard=page.getByLabel('Model for new rooms',{exact:true});
  const choose=async route=>{await standard.selectOption(route);
    await page.waitForFunction(r=>document.querySelector('[aria-label="Model for new rooms"]')?.value===r,route);};
  assert.equal(await standard.inputValue(),'off');
  await choose('rehearsal');
  await choose('off');
  await page.getByLabel("Person's name").fill('Robin Vale');
  await page.getByLabel("Person's email").fill('robin@example.invalid');
  await button('Create account').click();
  const link = await page.getByLabel('Invitation link',{exact:true}).inputValue();
  assert.ok(link.startsWith(origin+'/#join='));
  // Only the admin's screen ever held it.
  assert.ok(!await page.evaluate(token => JSON.stringify([{...sessionStorage},{...localStorage}]).includes(token), link.split('=')[1]));
  await button('Done').click();
  await page.getByLabel('Invitation link',{exact:true}).waitFor({state:'detached'});
  const other = await (await context.browser().newContext()).newPage();
  const password = require('node:crypto').randomBytes(12).toString('hex');
  try {
    // This server has no mail account, so a link would go into its private folder.
    await other.goto(origin);
    await other.getByRole('button',{name:'Forgot password?',exact:true}).click();
    await other.locator('#login-email').fill('nobody@example.invalid');
    await other.getByRole('button',{name:'Send me a link',exact:true}).click();
    await other.getByText(/whoever runs this server now has a link/).waitFor();
    if (process.env.SHOTS) await other.screenshot({path:process.env.SHOTS+'/forgot.png'});
    await other.getByRole('button',{name:'Back to sign in',exact:true}).click();
    await other.locator('#login-password').waitFor();
    await other.goto(origin+'/#reset=guess');
    await other.locator('#login-password').fill(password);
    await other.getByRole('button',{name:'Save and sign in',exact:true}).click();
    await other.getByText(/already used or has expired/).waitFor();
    await other.getByRole('button',{name:'Send me a link',exact:true}).waitFor();
    await other.goto(link);
    await other.getByRole('button',{name:'Join',exact:true}).waitFor();
    assert.equal(new URL(other.url()).hash,'');
    await other.locator('#login-password').fill(password);
    await other.getByRole('button',{name:'Join',exact:true}).click();
    await other.getByRole('link',{name:'My assistants',exact:true}).waitFor();
    assert.equal(await other.getByRole('link',{name:'Team room',exact:true}).count(),0);
    // A changed password replaces the first one.
    await other.getByRole('button',{name:'Settings',exact:true}).click();
    const next = password + 'x';
    await other.getByLabel('Current password').fill('not this one');
    await other.getByLabel('New password').fill(next);
    await other.getByRole('button',{name:'Change password'}).click();
    await other.getByText('The current password is not right.').waitFor();
    await other.getByLabel('Current password').fill(password);
    await other.getByLabel('New password').fill(next);
    await other.getByRole('button',{name:'Change password'}).click();
    await other.getByText(/Password changed/).waitFor();
    await other.getByRole('button',{name:'Sign out'}).click();
    await other.locator('#login-email').fill('robin@example.invalid');
    await other.locator('#login-password').fill(next);
    await other.locator('#login-password').press('Enter');
    await other.getByRole('link',{name:'My assistants',exact:true}).waitFor();
    await other.getByRole('button',{name:'Sign out'}).click();
    await other.locator('#login-email').waitFor();
    await other.goto('about:blank');
    await other.goto(link);
    await other.locator('#login-password').fill('another password');
    await other.getByRole('button',{name:'Join',exact:true}).click();
    await other.getByText(/already used or has expired/).waitFor();
  } finally { await other.context().close(); }
  await page.locator('.settings-row').filter({hasText:'robin@example.invalid'}).waitFor();
  console.log('Invitation, own password, password change and single use passed');
}

async function team(context, page, button, restored) {
  const nav = (p, name) => p.getByRole('link',{name,exact:true}).click();
  const checklist = 'Confirm the callback time before assessment.';
  const privateNote = 'Private hypothesis 17';
  await nav(page, 'Research studio');
  if (!restored) {
    await page.getByLabel('Team message').fill(privateNote);
    await button('Post message').click();
    await page.locator('[data-message]').getByText(privateNote,{exact:true}).waitFor();
    await button('Open Research studio').click();
    await tabAction(page, 'Research studio · Memory', 'Duplicate');
    const drafts = page.getByLabel('File path');
    await page.locator('section.column[aria-label="Research studio · Memory · 2"]').waitFor();
    const start = page.getByRole('button',{name:'New file',exact:true});
    await start.nth(1).waitFor();
    await start.first().click();await page.getByRole('menuitem',{name:'Note, text or code',exact:true}).click();await drafts.first().waitFor();
    await start.last().click();await page.getByRole('menuitem',{name:'Note, text or code',exact:true}).click();await drafts.nth(1).waitFor();
    await drafts.first().fill('First draft');
    await drafts.last().fill('Second draft');
    assert.deepEqual(await drafts.evaluateAll(fields => fields.map(f => f.value)), ['First draft', 'Second draft']);
    await drafts.first().evaluate(f => {f.setSelectionRange(1, 4); window.movingEditor = f;});
    await button('Swap columns').click();
    await page.locator('section.column:first-child[aria-label="Research studio · Memory · 2"]').waitFor();
    assert.equal(await drafts.first().inputValue(),'Second draft');
    assert.equal(await drafts.last().inputValue(),'First draft');
    assert.deepEqual(await drafts.last().evaluate(f => [f === window.movingEditor, f.selectionStart, f.selectionEnd]),
                     [true, 1, 4]);
    const tabs = page.locator('.tab-bar .tab.active');
    await tabs.first().locator('.tab-title').dragTo(tabs.last());
    await page.locator('section.column').nth(1).waitFor({state:'detached'});
    // The drop selected the copy. Keep the original visible on the left
    // when splitting the copy out of a stack containing other tabs.
    await page.locator('.tab-bar').getByRole('button',{name:'Research studio · Memory',exact:true}).click();
    await tabAction(page, 'Research studio · Memory · 2', 'Split right');
    await drafts.nth(1).waitFor();
    assert.equal(await drafts.last().inputValue(),'Second draft');
    await page.locator('section.column:first-child[aria-label="Research studio · Memory"]').waitFor();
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
    await page.getByRole('link',{name:'Inbox',exact:true}).waitFor();
    await button('Close menu').press('Escape');
    await button('Menu').waitFor();
    assert.ok(await page.locator('.column .team-view').evaluateAll(nodes =>
      nodes.length===2 && nodes.every(n=>n.clientHeight>220)));
    await page.getByRole('button',{name:'Document context',exact:true}).first().press('Escape');
    await page.locator('.context-body').nth(1).waitFor({state:'detached'});
    await page.setViewportSize({width:1420,height:980});
    await button('Discard draft').click();await drafts.nth(1).waitFor({state:'detached'});
    await button('Discard draft').click();await drafts.waitFor({state:'detached'});
    await button('Join columns').click();
  } else {
    await page.locator('[data-message]').getByText(privateNote,{exact:true}).waitFor();
  }
  const [studio] = mcp([['workspace',{room:STUDIO}]],true);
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
  const [roster, refused, teamView] = mcp([['rooms',{}],['workspace',{room:STUDIO}],['workspace',{room:TEAM}]]);
  assert.deepEqual(new Set(roster.rooms),new Set([TEAM,roster.directory.find(r=>r['personal?']).id]));
  assert.equal(refused.error,'denied');
  assert.ok(!JSON.stringify(teamView).includes(privateNote));
  console.log('Private studio, independent drafts and scoped MCP access passed');
  await nav(page, 'Team room');
  if (!restored) {
    const peer = await context.newPage();
    await peer.goto(origin + '/?workspace=room.' + TEAM);
    await signIn(peer, 'colleague.edn');
    await peer.getByLabel('Team message').waitFor();
    assert.equal(await peer.getByRole('link',{name:'Research studio'}).count(), 0);
    await peer.getByRole('button',{name:'Settings',exact:true}).click();
    await peer.getByLabel('Appearance').waitFor();
    assert.equal(await peer.locator('.settings-rename').count(),0);
    assert.equal(await peer.getByText('Template for new rooms').count(),0);
    assert.equal(await peer.getByRole('button',{name:/^(People|System settings)$/}).count(),0);
    await nav(peer,'Team room');
    await peer.getByLabel('Team message').waitFor();
    // A member sees who is here, but manages nothing.
    await peer.getByRole('button',{name:'Room settings',exact:true}).click();
    await peer.getByRole('button',{name:'Leave · Team room',exact:true}).waitFor();
    assert.equal(await peer.locator('.room-settings').getByText(/^(Make owner|Remove|Add to room|Add an agent)$/).count(),0);
    await peer.getByRole('button',{name:'Back to conversation',exact:true}).click();
    await peer.locator('.tab-title').filter({hasText:/^Settings$/}).dblclick();
    await peer.getByRole('button',{name:'Close Settings',exact:true}).waitFor({state:'detached'});
    await peer.getByRole("button",{name:"Close Inbox",exact:true}).click();
    await peer.getByRole("button",{name:"Close Inbox",exact:true}).waitFor({state:"detached"});
    // Restore an unauthorized deep link over a saved team tab. Reconciliation
    // must retire the old subscription and resume the surviving room.
    await peer.goto(origin + '/?workspace=room.'+STUDIO);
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
    await signIn(peer, 'colleague.edn');
    await peer.getByText('Check interrupted command', {exact:true}).click();
    await peer.getByText('The interrupted command was recorded.').waitFor();
    // The author of a message corrects it. The owner of the room can only delete it.
    await nav(peer, 'Team room');
    const messageOf = (who, text) => who.locator('.message-row').filter({hasText:text}).last();
    await peer.getByLabel('Team message').fill('Meet at nine');
    await peer.getByLabel('Team message').press('Enter');
    await messageOf(peer,'Meet at nine').hover();
    await messageOf(peer,'Meet at nine').getByRole('button',{name:'Edit message',exact:true}).click();
    const wording = peer.getByLabel('Edit message',{exact:true}).and(peer.locator('textarea'));
    assert.equal(await wording.inputValue(),'Meet at nine');
    await wording.fill('Meet at ten');
    await wording.press('Enter');
    const corrected = messageOf(page,'Meet at ten');
    await corrected.getByText('edited').waitFor();
    assert.equal(await page.getByText('Meet at nine',{exact:true}).count(),0);
    assert.equal(await corrected.getByRole('button',{name:'Edit message',exact:true}).count(),0);
    await corrected.hover();
    page.once('dialog',dialog=>dialog.accept());
    await corrected.getByRole('button',{name:'Delete message',exact:true}).click();
    await peer.getByText('Message deleted',{exact:true}).waitFor();
    assert.equal(await peer.getByText('Meet at ten',{exact:true}).count(),0);
    console.log('Message corrected by its author and deleted by the owner of the room passed');
    await nav(peer, 'Team room · Memory');
    // A member proposes a change to a shared note. The owner of the room decides.
    const agreed = () => mcp([['files',{room:TEAM,memory:TEAM_FILES,generation:GENERATION,path:'AGENTS.md'}]])[0].document;
    assert.ok(!agreed().text.includes(checklist));
    await peer.locator('.file-panes').getByRole('button',{name:'AGENTS.md',exact:true}).click();
    // Nobody is asked before the member proposes the draft.
    const draftPage = peer.locator('.workspace-comparison');
    const typeAt = async (key, text) => {
      await peer.getByRole('button',{name:'Markdown',exact:true}).click();
      const source = peer.locator('.source-editor .cm-content');
      await source.click();
      await source.press(key);
      // Unlike a person, insertText loses a line of the page when the text begins with a line break.
      await peer.keyboard.type(text);
    };
    const save = peer.locator('.code-bar').getByRole('button',{name:'Save',exact:true});
    const inDraft = peer.getByRole('note',{name:'In a draft',exact:true});
    const proposeDraft = async title => {
      await inDraft.getByRole('link',{name:'Compare or propose',exact:true}).click();
      await draftPage.locator('.review-meta').getByText('Draft',{exact:true}).waitFor();
      if (title) await draftPage.getByLabel('Title of the proposal',{exact:true}).fill(title);
      await draftPage.getByRole('button',{name:'Propose',exact:true}).click();
      await draftPage.locator('.review-meta').getByText('Open',{exact:true}).waitFor();
    };
    await typeAt('Control+End','\n\n'+checklist);
    assert.equal(await save.count(),0);
    await peer.getByRole('button',{name:'Save in a draft',exact:true}).click();
    // The page goes on in the draft, where a new file is saved too.
    await inDraft.waitFor();
    await peer.locator('.notebook-page').getByText(checklist).first().waitFor();
    await peer.getByRole('button',{name:'All files',exact:true}).click();
    await peer.getByRole('button',{name:'New file',exact:true}).click();
    await peer.getByRole('menuitem',{name:'Note, text or code',exact:true}).click();
    await peer.getByLabel('File path').fill('First day.md');
    await peer.locator('.cm-content[aria-label="Markdown source"]').fill('# First day');
    await peer.getByRole('button',{name:'Save file',exact:true}).click();
    await inDraft.waitFor();
    await peer.locator('.document-title').getByText('First day',{exact:true}).waitFor();
    assert.equal(mcp([['files',{room:TEAM,memory:TEAM_FILES,generation:GENERATION,path:'First day.md'}]])[0].error,'missing');
    await nav(page, 'Proposals');
    await page.locator('.proposal-link:not(.pending-review)').filter({hasText:'AGENTS.md'}).getByText('Draft',{exact:true}).waitFor();
    await proposeDraft('Checklist for new colleagues');
    await page.locator('.proposal-link.pending-review').filter({hasText:'Checklist for new colleagues'}).waitFor();
    await nav(peer, 'Team room · Memory');
    await peer.locator('.file-panes').getByRole('button',{name:'AGENTS.md',exact:true}).click();
    await page.locator('.proposal-link').filter({hasText:'AGENTS.md'}).first().click();
    await page.locator('.review-versions').getByText(checklist).first().waitFor();
    // The colleague can see the commit even when the reviewer loses its reply.
    await page.route('**/command', async route => {
      assert.match(route.request().postData(), /:decide-proposal/);
      const committed = await route.fetch();
      assert.equal(committed.status(), 200);
      await route.abort();
    }, {times:1});
    await button('Accept').click();
    await peer.locator('.notebook-page').getByText(checklist).first().waitFor();
    const beforeRetry = agreed();
    assert.ok(beforeRetry.text.includes(checklist));
    const retryApproval = button('Retry decide-proposal');
    await retryApproval.click();
    await retryApproval.waitFor({state:'detached'});
    assert.equal(agreed().revision, beforeRetry.revision);
    assert.equal(await peer.getByRole('button',{name:'Accept',exact:true}).count(), 0);
    await nav(peer, 'Team room · Memory');
    await peer.getByRole('button',{name:'Pin Team room · Memory',exact:true}).click();
    await nav(page, 'Team room');
    assert.equal(await button('Remove · Team colleague').count(),0);
    await button('Room settings').click();
    assert.equal(await page.locator('.room-settings .btn-primary').count(),0);
    await page.getByText('Attach Memory',{exact:true}).click();
    await page.getByLabel('Find a Memory',{exact:true}).fill('studio');
    await button('Attach Research studio').click();
    const sharedLink=peer.getByRole('link',{name:'Research studio · Team room',exact:true});
    await sharedLink.click();
    await peer.locator('.file-panes').getByRole('button',{name:'AGENTS.md',exact:true}).waitFor();
    assert.equal(await peer.getByRole('button',{name:'New file',exact:true}).count(),0);
    const access=page.getByLabel('Access to Research studio',{exact:true});
    assert.equal(await access.inputValue(),'read');
    const [grant]=mcp([['rooms',{}]]);
    assert.ok(!grant.rooms.includes(STUDIO));
    const old=grant.directory.find(r=>r.id===TEAM).memories.find(m=>m.id===STUDIO_FILES);
    page.once('dialog',dialog=>dialog.accept());
    await access.selectOption('propose');
    await peer.getByRole('button',{name:'Close Research studio · Team room',exact:true}).waitFor({state:'detached'});
    await sharedLink.click();
    await peer.locator('.file-panes').getByRole('button',{name:'AGENTS.md',exact:true}).click();
    await typeAt('Control+End','\nA peer suggestion for review.');
    await peer.getByRole('button',{name:'Save in a draft',exact:true}).click();
    await inDraft.waitFor();
    // More of the page joins the same draft.
    await typeAt('Control+Home','Read this first.\n\n');
    await save.click();
    await peer.locator('.code-bar').getByText('Saved',{exact:true}).waitFor();
    await proposeDraft();
    await nav(page,'Proposals');
    await page.locator('.proposal-link.pending-review').filter({hasText:'AGENTS.md'}).click();
    await page.locator('.review-versions').getByText(/A peer suggestion/).waitFor();
    const reviewPane = page.locator('.workspace-comparison');
    assert.equal(await reviewPane.locator('.message-composer,.conversation,.pane-context').count(),0);
    await page.locator('.nav-item.active').getByText('Proposals',{exact:true}).waitFor();
    const versions=reviewPane.locator('.review-versions');
    await versions.locator('.patch-add').getByText(/A peer suggestion/).waitFor();
    assert.equal(await versions.locator('.patch-remove').count(),0,'both edits joined and nothing of the page is lost');
    for (const mode of ['Split','Blocks','Three-way','Source','Unified']) {
      await versions.getByRole('button',{name:mode,exact:true}).click();
      await versions.getByRole('button',{name:mode,pressed:true}).waitFor();
      await versions.getByText(/A peer suggestion/).first().waitFor();
      assert.doesNotMatch(await versions.innerText(), /:tag :div|:addr :el-/);
      if (mode==='Split' || mode==='Unified')
        await versions.locator('.patch-add code').filter({hasText:/A peer suggestion/}).waitFor();
    }
    await reviewPane.getByText('Drafted in 2 steps',{exact:true}).waitFor();
    await reviewPane.getByText(/^\d+ commits$/).click();
    await reviewPane.locator('.schedule-result code').first().waitFor();
    await button('Reject').click();
    await reviewPane.locator('.review-meta').getByText('Rejected',{exact:true}).waitFor();
    await page.locator('.workspace-comparison').getByText('View ancestry',{exact:true}).click();
    const branch = page.locator('.ancestry-fork').filter({hasText:'AGENTS.md'});
    await branch.getByText('Rejected',{exact:true}).waitFor();
    await branch.getByText(/^Base /).waitFor();
    await branch.getByRole('link',{name:/AGENTS.md/}).click();
    await reviewPane.locator('.review-meta').getByText('Rejected',{exact:true}).waitFor();
    await reviewPane.getByRole('button',{name:'Back to proposals'}).click();
    await page.locator('.review-queue').waitFor();
    await nav(page,'Team room');
    await button('Room settings').click();
    page.once('dialog',dialog=>dialog.accept());
    await access.selectOption('write');
    await peer.getByRole('button',{name:'Close Research studio · Team room',exact:true}).waitFor({state:'detached'});
    await sharedLink.click();
    await peer.getByRole('button',{name:'New file',exact:true}).waitFor();
    assert.equal(mcp([['files',{room:TEAM,memory:STUDIO_FILES,generation:old.generation}]])[0].error,'stale');
    page.once('dialog',dialog=>dialog.accept());
    await button('Detach Research studio').click();
    await sharedLink.waitFor({state:'detached'});
    await peer.getByRole('button',{name:'New file',exact:true}).waitFor({state:'detached'});
    console.log('Shared room attachment, changed generation, peer editing and withdrawal passed');
    const change = async label => {
      page.once('dialog', dialog=>dialog.accept());
      await button(label+' · Team colleague').click();
    };
    const add = async () => {
      page.once('dialog', dialog=>dialog.accept());
      await page.getByLabel('Person to add').selectOption(colleague);
      await button('Add to room').click();
    };
    // Hold an already decoded response. Switching subscriptions aborts the
    // network request, but a late completion must also be ignored after regrant.
    await nav(peer, 'My assistants');
    await peer.getByLabel('Team message').waitFor();
    await peer.evaluate(checklist => {
      const read = Response.prototype.text;
      Response.prototype.text = async function() {
        const body = await read.call(this);
        if (this.url.endsWith('/observe') && body.includes(checklist)) {
          Response.prototype.text = read;
          await new Promise(resolve => { window.releaseOldListing = resolve; });
        }
        return body;
      };
    }, checklist);
    await nav(peer, 'Team room · Memory');
    await peer.locator('.file-panes').getByRole('button',{name:'AGENTS.md',exact:true}).click();
    await peer.waitForFunction(() => typeof window.releaseOldListing === 'function');
    await nav(peer, 'My assistants');
    await peer.getByLabel('Team message').waitFor();
    await change('Remove');
    await peer.getByRole('link',{name:'Team room',exact:true}).waitFor({state:'detached'});
    await nav(peer,'My assistants');
    await peer.getByLabel('Team message').waitFor();
    assert.equal(await peer.getByRole('button',{name:'Unpin Team room · Memory'}).count(),0);
    await peer.getByLabel('Team message').fill('Private draft retained');
    await add();
    await peer.getByRole('link',{name:'Team room',exact:true}).waitFor();
    await peer.evaluate(async () => {
      window.releaseOldListing();
      delete window.releaseOldListing;
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    });
    assert.equal(await peer.getByRole('button',{name:'Unpin Team room · Memory'}).count(),0);
    assert.equal(await peer.getByText(checklist,{exact:true}).count(),0);
    assert.equal(await peer.getByLabel('Team message').evaluate(n=>n.closest('simmis-message-box').value),'Private draft retained');
    await button('System settings').click();
    await page.getByText('Template for new rooms').waitFor();
    await button('Close System').click();
    await button('People').click();
    await change('Suspend');
    await peer.locator('#login-email').waitFor();
    await signIn(peer, 'colleague.edn');
    await peer.getByText('Check your email and password.').waitFor();
    await button('Restore · Team colleague').click();
    await button('Suspend · Team colleague').waitFor();
    await signIn(peer, 'colleague.edn');
    await peer.getByRole('link',{name:'Team room',exact:true}).waitFor();
    await invitation(page, context, button);
    await button('Close People').click();
    await peer.close();
    console.log('Colleague chat, Memory proposal, approval and pinned withdrawal passed');
  } else {
    await page.locator('[data-message]').getByText('Can we confirm callback times?', {exact:true}).waitFor();
    await nav(page, 'Team room · Memory');
    await page.locator('.file-panes').getByRole('button',{name:'AGENTS.md',exact:true}).click();
    await page.locator('.notebook-page').getByText(checklist).first().waitFor();
  }
  const [snapshot] = mcp([['files',{room:TEAM,memory:TEAM_FILES,generation:GENERATION,path:'AGENTS.md'}]]);
  assert.ok(snapshot.document.text.includes(checklist));
  await page.evaluate(() => document.fonts.ready);
  assert.equal(await page.evaluate(() => ['IBM Plex Sans', 'Space Grotesk'].every(name =>
    Array.from(document.fonts).some(face => face.family.includes(name) && face.status === 'loaded'))), true);
  if (restored) {
    await nav(page, 'Proposals');
    await page.getByRole('heading',{name:'Proposals',exact:true}).waitFor();
    assert.equal(new URL(page.url()).searchParams.get('workspace'),'proposals');
  }
  console.log('Shared note, fonts and MCP state agree');
}

// Company books and the credit that pays for agents, as an admin uses them.
async function creditAndBooks(page) {
  const button = name => page.getByRole('button', {name, exact:true}).first();
  const nav = (p, name) => p.getByRole('link',{name,exact:true}).click();
  const accept = () => page.once('dialog', d => d.accept());
  const view = page.locator('.accounting-view');
  await nav(page, 'Accounting');
  await view.getByText('No book here yet. The owner of a Memory can start one.').waitFor();
  await view.getByText('Start a book',{exact:true}).click();
  await view.getByLabel('Memory for the book').selectOption({label:'Research studio'});
  await view.getByLabel('Title of the book').fill('Northwind fictional');
  await view.getByLabel('Currency',{exact:true}).fill('cad');
  await button('Start book').click();
  await view.getByLabel('Entry amount').waitFor();
  const post = async (note, debit, credit, amount) => {
    if (!await view.getByLabel('Entry amount').isVisible()) await view.getByText('Post an entry',{exact:true}).click();
    await view.getByLabel('Entry note').fill(note);
    await view.getByLabel('Debit account').fill(debit);
    await view.getByLabel('Credit account').fill(credit);
    await view.getByLabel('Entry amount').fill(amount);
    await button('Post').click();
  };
  await post('Opening capital','Bank','Equity:Owner','5000');
  await view.getByText(/Account names start with/).waitFor();
  assert.equal(await view.getByLabel('Entry note').inputValue(),'Opening capital','a refused entry keeps what was typed');
  await post('Opening capital','Assets:Bank','Equity:Owner','5000');
  await view.getByRole('cell',{name:'5000.00',exact:true}).first().waitFor();
  await post('Hosting','Expenses:Hosting','Assets:Bank','89.50');
  await view.getByRole('heading',{name:'Income statement · CAD'}).waitFor();
  await view.getByRole('row',{name:/Net income/}).getByText('-89.50').waitFor();
  await button('Journal').click();
  await view.getByText('Posted by Admin').first().waitFor();
  accept();
  await button('Reverse · Hosting').click();
  await view.getByRole('heading',{name:/Reversal: Hosting/}).waitFor();
  assert.equal(await button('Reverse · Hosting').count(),0);
  await button('Trial balance').click();
  await view.getByRole('row',{name:'Assets:Bank 5000.00'}).waitFor();
  assert.equal(await view.getByText('Out of balance').count(),0);
  await view.getByRole('button',{name:'Assets:Bank',exact:true}).click();
  await view.getByRole('columnheader',{name:'Running balance'}).waitFor();
  assert.deepEqual(await view.locator('tbody tr').evaluateAll(rows => rows.map(r => [1,4].map(i => r.cells[i].textContent))),
    [['Reversal: Hosting','5000.00'],['Hosting','4910.50'],['Opening capital','5000.00']]);
  if (process.env.SIMMIS_SHOTS) await page.screenshot({path:process.env.SIMMIS_SHOTS + '/book.png'});

  await button('People').click();
  const people = page.locator('.room-preferences');
  await people.getByText('$100.00 left',{exact:true}).waitFor();
  await people.getByLabel('Credit to add in US dollars').fill('20.5');
  await button('Add credit').click();
  await people.getByText('$120.50 left',{exact:true}).waitFor();
  assert.equal(await people.getByLabel('Credit to add in US dollars').inputValue(),'');
  await people.getByText('$0.00 of $10.00 used this month').last().click();
  await people.getByLabel('Allowance of Team colleague in US dollars').fill('3');
  await people.locator('details[open]').getByRole('button',{name:'Set allowance'}).click();
  await people.getByText('$0.00 of $3.00 used this month').waitFor();
  if (process.env.SIMMIS_SHOTS) await page.screenshot({path:process.env.SIMMIS_SHOTS + '/people.png'});
  const [theirs] = mcp([['rooms',{}]]);
  assert.equal(theirs.settings.personal.credit.available,3000000);
  assert.equal(theirs.settings.organization,undefined);
  await button('Settings').click();
  await page.getByText('$10.00 left',{exact:true}).waitFor();
  if (process.env.SIMMIS_SHOTS) await page.screenshot({path:process.env.SIMMIS_SHOTS + '/personal.png'});
  console.log('Company book, corrections, credit and allowances passed');
}

(async () => {
  ({TEAM, STUDIO, TEAM_FILES, STUDIO_FILES, GENERATION, colleague} = await company());
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
  const context = await browser.newContext({viewport: {width: 1420, height: 980}});
  const errors = [];
  context.on('page', p => {
    p.on('pageerror', e => errors.push(e.message));
    // Spindel catches rendering errors before they can reach pageerror.
    p.on('console', m => {
      if (/:render\/error|::addr-collision/.test(m.text())) {
        errors.push('Spindel render error');
        console.error(m.text().replace(/^.*discharge /,'').replaceAll('\n',' ').slice(0, 260));
      }
    });
  });
  // An exception of a compiled build reaches pageerror as its class alone.
  await context.addInitScript(() => {
    const tell = x => console.log('PAGE EXCEPTION '+String(x)+'\n'+(x?.stack || ''));
    addEventListener('error', e => tell(e.error));
    addEventListener('unhandledrejection', e => tell(e.reason));
  });
  context.on('page', p => p.on('console', m => m.text().startsWith('PAGE EXCEPTION') && console.error(m.text().slice(0,2000))));
  context.setDefaultTimeout(20000);
  await context.route('**/*', r => r.request().url().startsWith(origin + '/') ? r.continue() : r.abort());
  const page = await context.newPage();
  const button = name => page.getByRole('button', {name, exact: true}).first();
  let disconnected = true;
  async function open(p) {
    await p.goto(origin + '/?workspace=inbox');
    assert.equal(await p.locator('meta[name=dev-login]').count(),0);
    const status = await p.evaluate(async () => (await fetch('/login', {
      method:'POST', headers:{'Content-Type':'application/edn'}, body:'{:dev-login nil}'
    })).status);
    assert.equal(status,401);
    await signIn(p, 'account.edn');
    if (disconnected) {
      await p.getByText('Offline', {exact: true}).waitFor();
      disconnected = false;
    }
    await p.locator('.activity-view').waitFor();
  }
  try {
    await page.route('**/observe', route => disconnected ? route.abort() : route.continue());
    await open(page);
    await page.getByText('Online', {exact: true}).waitFor();
    console.log('Initial subscription recovered after a disconnect');
    if (process.argv.includes('--scene')) {
      const uuid = require('node:crypto').randomUUID;
      const ref = {room:STUDIO, memory:STUDIO_FILES, generation:GENERATION};
      const base = 'Test' + uuid();
      function save(path, text) {
        const basis = mcp([['files',ref]],true)[0].head;
        assert.ok(mcp([['save-file',{...ref,path,text,basis,command:uuid()}]],true)[0].receipt);
      }
      save(base+'.model.clj', `(ns town)
        (def simmis-interface
          {:metrics {:near {:label "Near" :unit "s" :decimals 1}
                     :far {:label "Setback" :unit "s" :decimals 1}
                     :played {:label "Played" :format :boolean :group "Controls"}}
           :summary [:far :played] :compare [:near :far]
           :inputs [{:id :wait :type :integer :label "Wait in seconds" :min 0 :max 30}
                    {:id :bay :type :choice :label "Stop" :choices [0 1]}
                    {:id :open :type :boolean :label "Open"}]})
        (defn init [_] {:played 0 :wait 5 :bay 1 :open true})
        (defn step [s inputs _]
          (reduce (fn [s {:keys [play type value]}]
                    (cond play (assoc s :played 1)
                          (and (= type "wait") (integer? value)) (assoc s :wait value)
                          (and (= type "bay") (integer? value)) (assoc s :bay value)
                          (and (= type "open") (boolean? value)) (assoc s :open value)
                          :else s)) s inputs))
        (defn view [s]
          (assoc s :simmis-report [[:card "Stop" [["Wait" (str (:wait s) " seconds")]]]
                                   [:table ["Played" "Missing"] [[(:played s) nil]]]
                                   [:bars ["Stop" "Seconds"] [["Here" (:wait s)]]]]
                   :metrics (cond-> {:far 4.5 :played (:played s) "Other" 153.39999999999998}
                              (zero? (:played s)) (assoc :near 16.299999999999997))))`);
      save(base+'.assets/marker.glb', 'Ready');
      save(base+'.scene.js', `// @asset marker.glb
        export default async function(world){
          const marker = await world.file('marker.glb');
          const text = await marker.text();
          console.log('Loaded',text);
          const button = document.createElement('button');
          button.textContent = text;
          button.onclick = () => world.send({play:true});
          document.body.append(button);
        }`);
      await page.goto(origin+'/?workspace=memory.'+STUDIO+'!!'+base+'.scene.js');
      await page.frameLocator('.scene-frame').getByText('Ready').waitFor();
      await button('Try something from here').click();
      await page.getByLabel('Name of the copy').waitFor();
      await require('./scene.cjs')(page);
      const bar = page.locator('.scene-bar');
      const results = bar.locator('.scene-results');
      const summary = results.locator('.scene-highlights');
      await summary.getByText('No',{exact:true}).waitFor();
      assert.deepEqual(await summary.locator('dt').allTextContents(), ['Setback','Played']);
      await results.locator('summary').click();
      await results.getByText('Controls',{exact:true}).waitFor();
      assert.deepEqual(await results.locator('.scene-compare dd').allTextContents(), ['16.3 s','4.5 s']);
      assert.equal(await results.locator('.scene-results-panel dd').count(),4);
      await results.getByText('153.4',{exact:true}).waitFor();
      await results.locator('summary').click();
      const diagnostics = bar.locator('.scene-diagnostics');
      await diagnostics.locator('summary').click();
      await diagnostics.getByText(/Loaded Ready/).waitFor();
      const report = bar.locator('.scene-report');
      await report.locator('summary').click();
      await report.getByText('5 seconds',{exact:true}).waitFor();
      await report.getByRole('cell',{name:'—'}).waitFor();
      assert.equal(await report.locator('.report-track').count(),1);
      await report.locator('summary').click();
      const inputs = bar.locator('.scene-inputs');
      await inputs.locator('summary').click();
      const wait = inputs.getByRole('spinbutton',{name:'Wait in seconds'});
      const apply = inputs.getByRole('button',{name:'Apply Wait in seconds'});
      await wait.fill('31');
      assert.ok(await apply.isDisabled());
      await wait.fill('12');
      const slider = bar.getByLabel('Look back');
      await slider.evaluate(el => {el.value=el.min; el.dispatchEvent(new Event('input')); el.dispatchEvent(new Event('change'));});
      const live = bar.getByRole('button',{name:'Live',exact:true});
      await live.waitFor();
      assert.ok(await wait.isDisabled());
      assert.equal(await wait.inputValue(), '5');
      assert.ok(await bar.getByRole('button',{name:'Pause',exact:true}).isDisabled());
      const press = () => page.frameLocator('.scene-frame').getByText('Ready',{exact:true}).click();
      await press();
      await diagnostics.getByText(/Viewing history/).waitFor();
      await live.click();
      await live.waitFor({state:'hidden'});
      assert.equal(await wait.inputValue(), '12');
      await press();
      await diagnostics.getByText(/input 1 recorded/).waitFor();
      assert.equal(await wait.inputValue(), '12');
      await inputs.getByText('Current · 5').waitFor();
      await apply.click();
      await inputs.getByText('Current · 12').waitFor();
      await inputs.getByText('Input 2 recorded').waitFor();
      await inputs.getByRole('combobox',{name:'Stop'}).selectOption('0');
      await inputs.getByRole('button',{name:'Apply Stop'}).click();
      await inputs.getByText('Current · 0').waitFor();
      assert.equal(await inputs.getByRole('combobox',{name:'Stop'}).inputValue(),'0');
      await inputs.getByRole('combobox',{name:'Open'}).selectOption('false');
      await inputs.getByRole('button',{name:'Apply Open'}).click();
      await inputs.getByText('Current · No').waitFor();
      assert.equal(await inputs.getByRole('combobox',{name:'Open'}).inputValue(),'false');
      await press();
      await diagnostics.getByText(/input 5 recorded/).waitFor();
      await inputs.getByText('Input 4 recorded').waitFor();
      await inputs.locator('summary').click();
      await summary.getByText('Yes',{exact:true}).waitFor();
      // With one member of the pair absent, show the other as an ordinary measure.
      assert.equal(await results.locator('.scene-compare').count(),0);
      assert.equal(await results.locator('.scene-values dd').count(),3);
      await report.locator('summary').click();
      await report.getByText('12 seconds',{exact:true}).waitFor();
      // The live copy has changed. Rewind without changing its current result.
      await slider.evaluate(el => {el.value=el.min; el.dispatchEvent(new Event('input')); el.dispatchEvent(new Event('change'));});
      await live.waitFor();
      await summary.getByText('No',{exact:true}).waitFor();
      assert.equal(await results.locator('.scene-compare dd').count(),2);
      await report.getByText('5 seconds',{exact:true}).waitFor();
      await live.click();
      await report.getByText('12 seconds',{exact:true}).waitFor();
      await summary.getByText('Yes',{exact:true}).waitFor();
      const draft = mcp([['save-draft', {...ref, command:uuid(),
        path:base+'.assets/marker.glb', text:'Changed', basis:mcp([['files',ref]],true)[0].head}]],true)[0];
      assert.ok(draft.receipt?.proposal);
      await page.goto(origin+'/?workspace=proposal.'+STUDIO_FILES+'.'+draft.receipt.proposal);
      await page.getByRole('button',{name:'Playtest · '+base+'.scene.js',exact:true}).click();
      await page.frameLocator('.review-playtest .scene-frame').getByText('Changed').waitFor();
      await page.locator('.review-playtest .scene-highlights').getByText('No',{exact:true}).waitFor();
      const previewReport = page.locator('.review-playtest .scene-report');
      await previewReport.locator('summary').click();
      await previewReport.getByText('5 seconds',{exact:true}).waitFor();
      await previewReport.locator('summary').click();
      await page.locator('.review-playtest .scene-inputs summary').click();
      assert.equal(await page.locator('.review-playtest .scene-inputs input').inputValue(), '5');
      console.log('Scene media, full screen and a playtest changing only a scene asset passed');
      assert.deepEqual(errors, []);
      return;
    }
    if (process.argv.includes('--composer')) {
      await composerTest(page);
      await listeningTest(page);
      await wikiActivity(page);
      await pastedPicture(page);
      await typingWhileRedrawn(page);
      await issues(page);
      await roomCall(page);
      assert.deepEqual(errors, []);
      return;
    }
    if (process.argv.includes('--credit')) {
      await creditAndBooks(page);
      assert.deepEqual(errors, []);
      return;
    }
    if (process.argv.includes('--wiki')) {
      await attachedRooms(page);
      await contactReview(page);
      await navigationTyping(page);
      await creditAndBooks(page);
      assert.deepEqual(errors, []);
      return;
    }
    if (!await button('Join columns').count()) {
      await page.getByRole('link',{name:'Timelines',exact:true}).click();
      await page.getByRole('link',{name:'Inbox',exact:true}).click();
      await button('Split columns').click();
    }
    const divider = page.getByRole('separator', {name:'Left column width'});
    await divider.press('ArrowRight');
    await page.locator('.shell-divider[aria-valuenow="55"]').waitFor();
    await page.locator('.shell-theme').click();
    await page.locator('html[data-theme="light"]').waitFor();
    if (await button('Pin Timelines').count()) await button('Pin Timelines').click();
    await page.reload();
    await button('Unpin Timelines').waitFor();
    await page.locator('.shell-divider[aria-valuenow="55"]').waitFor();
    await page.locator('html[data-theme="light"]').waitFor();
    const widths = await page.locator('.room-desktop .column').evaluateAll(
      cols => cols.map(col => col.getBoundingClientRect().width));
    assert.ok(widths.length === 2 && widths[0] > widths[1] && widths[1] > 200, 'Split column sizes');

    await button('Join columns').click();
    await page.locator('a.nav-item').filter({hasText:'Timelines'}).click();
    await team(context, page, button, process.argv.includes('--restore'));
    await sharedMemory(page, process.argv.includes('--restore'));
    await collaboration(page, process.argv.includes('--restore'));
    await notebook(page, process.argv.includes('--restore'), open);
    if (process.argv.includes('--restore')) await transcript(page);
    else {
      const studio={room:STUDIO,memory:STUDIO_FILES,generation:GENERATION};
      await blocks(page,studio);
      await backToNote(page,studio);
    }
    await studioRun(page,process.argv.includes('--restore'));
    await assistants(page,process.argv.includes('--restore'));
    await button('Sign out').click();
    await page.locator('#login-email').waitFor();
    assert.equal(await page.locator('.activity-view').count(), 0);
    assert.deepEqual(errors, []);
    console.log('History, layout restoration, back navigation and sign-out passed');
  } finally {
    await browser.close();
  }
})().catch(e => {console.error(e.message.slice(0, 650), e.stack?.match(/browser[.]cjs:\d+:\d+/)?.[0]); process.exitCode = 1;});
