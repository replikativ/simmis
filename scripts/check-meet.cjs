// Join real calls of a Jitsi for Simmis, and try to get in without a right to:
//   node scripts/check-meet.cjs deploy/meet/simmis.env [speech.wav]
// With a recording of speech it also asks for a transcript and waits for words. RECORD=1 also has the call recorded
// for ten seconds. CHROME_BIN names the browser.
// MEET_AT=127.0.0.1:8443 tries a server before its name points to it, with https and any certificate.
const fs = require('fs'), crypto = require('crypto')
const {chromium} = require('../desktop/node_modules/playwright-core')

const settings = Object.fromEntries(fs.readFileSync(process.argv[2], 'utf8').split('\n').filter(l => l.includes('='))
  .map(l => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1)]))
const speech = process.argv[3]
const origin = settings.SIMMIS_JITSI_URL, at = process.env.MEET_AT
const part = x => Buffer.from(JSON.stringify(x)).toString('base64url')
// The same as is.simm.desktop.meeting/issuer
function invitation(room, {name = 'Check', secret = settings.SIMMIS_JITSI_JWT_SECRET, expires = 300} = {}) {
  const now = Math.floor(Date.now() / 1000), app = settings.SIMMIS_JITSI_APP_ID
  const body = part({alg: 'HS256', typ: 'JWT'}) + '.' + part({iss: app, aud: app, sub: '*', room, nbf: now - 600, exp: now + expires,
    context: {user: {id: crypto.randomUUID(), name}, features: {transcription: true, recording: true}}})
  return body + '.' + crypto.createHmac('sha256', secret).update(body).digest('base64url')
}
const failures = []
const check = (ok, what, more = '') => { console.log(ok ? 'ok     ' : 'FAILED ', what, more); if (!ok) failures.push(what) }

async function main() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN,
    args: ['--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream',
           ...(at ? [`--host-resolver-rules=MAP ${new URL(origin).hostname} ${at}`] : []),
           ...(speech ? ['--use-file-for-fake-audio-capture=' + fs.realpathSync(speech)] : [])]})
  const open = async (room, token) => {
    const page = await (await browser.newContext({permissions: ['camera', 'microphone'], ignoreHTTPSErrors: !!at})).newPage()
    await page.goto(`${origin}/${room}${token ? '?jwt=' + token : ''}#config.disableDeepLinking=true`)
    // The preview, as people see it. Without it Jitsi leaves the microphone and the camera off.
    page.locator('[data-testid="prejoin.joinMeeting"]').click({timeout: 20000}).catch(() => {})
    return page
  }
  const joined = (page, seconds) => page.waitForFunction(() => window.APP?.conference?.isJoined?.(), null, {timeout: seconds * 1000})
    .then(() => true, () => false)
  // Bytes of sound and pictures that arrived, and the address that they came from
  const received = page => page.evaluate(async () => {
    const pc = [...APP.conference._room.rtc.peerConnections.values()][0]
    const stats = [...(await pc.peerconnection.getStats()).values()]
    const bytes = kind => stats.filter(s => s.type === 'inbound-rtp' && s.kind === kind).reduce((n, s) => n + s.bytesReceived, 0)
    const pair = stats.find(s => s.type === 'candidate-pair' && s.nominated && s.state === 'succeeded')
    const remote = pair && stats.find(s => s.id === pair.remoteCandidateId)
    return {audio: bytes('audio'), video: bytes('video'), from: remote && `${remote.protocol} ${remote.address}:${remote.port}`}
  })
  try {
    const room = crypto.randomUUID(), other = crypto.randomUUID()
    const strangers = Promise.all([
      ['without an invitation', room, null],
      ['with the invitation of another room', room, invitation(other)],
      ['with a forged invitation', room, invitation(room, {secret: 'x'.repeat(64)})],
      ['with an invitation that ran out', room, invitation(room, {expires: -300})]
    ].map(async ([how, to, token]) => [how, await joined(await open(to, token), 20)]))
    const [a, b] = await Promise.all(['First', 'Second'].map(name => open(room, invitation(room, {name}))))
    check((await Promise.all([joined(a, 30), joined(b, 30)])).every(Boolean), 'two people with invitations join')
    if (failures.length) return // a server that lets nobody in proves nothing
    for (const [how, inside] of await strangers) check(!inside, 'nobody joins ' + how)
    const before = await received(b)
    await b.waitForTimeout(4000)
    const after = await received(b)
    check(after.audio > before.audio, 'sound arrives', after.from)
    check(after.video > before.video, 'pictures arrive', after.from)
    check(await a.evaluate(() => APP.conference._room.getParticipants().length) === 1, 'they see only each other')
    if (speech) {
      const second = await b.evaluate(() => APP.conference._room.isModerator()) ? a : b
      await second.evaluate(() => {
        window.words = []
        APP.conference._room.on('conference.endpoint_message_received', (_, m) => m?.type === 'transcription-result' && words.push(m))
        APP.conference._room.on('conference.non_participant_message_received', (_, m) => m?.type === 'transcription-result' && words.push(m))
        // The same as the button of Simmis
        APP.store.dispatch({type: 'SET_REQUESTING_SUBTITLES', enabled: true, displaySubtitles: true, language: null})
      })
      const heard = await second.waitForFunction(() => { const w = words.filter(m => !m.is_interim); return w.length > 1 && w.map(m => m.transcript[0].text).join(' ') },
        null, {timeout: 60000}).then(h => h.jsonValue(), () => null)
      check(heard, 'a participant who is no moderator gets a transcript', heard || '')
    }
    if (process.env.RECORD) {
      // The same commands as those of Simmis, from both, as neither knows who the moderator is
      const status = on => page => page.waitForFunction(on => {
        const s = APP.store.getState()['features/recording'].sessionDatas.find(s => s.mode === 'file')
        return on ? s?.status === 'on' : s?.status === 'off'
      }, on, {timeout: 90000}).then(() => true, () => false)
      const enabled = await a.evaluate(() => !!APP.store.getState()['features/base/config'].recordingService?.enabled)
      check(enabled, 'the calls offer recordings')
      const moderator = await a.evaluate(() => APP.conference._room.isModerator()) ? a : b
      await moderator.evaluate(() => APP.conference._room.startRecording({mode: 'file', appData: JSON.stringify({file_recording_metadata: {share: false}})}))
      check((await Promise.all([a, b].map(status(true)))).every(Boolean), 'the recording starts, and both are told')
      await a.waitForTimeout(10000)
      await moderator.evaluate(() => {
        const s = APP.store.getState()['features/recording'].sessionDatas.find(s => s.status === 'on')
        return APP.conference._room.stopRecording(s.id)
      })
      check((await Promise.all([a, b].map(status(false)))).every(Boolean), 'it stops')
    }
    // Leave, so that the transcriber finishes its file
    for (const page of [a, b]) await page.evaluate(() => APP.conference._room.leave()).catch(() => {})
  } finally { await browser.close() }
}
main().then(() => process.exit(failures.length ? 1 : 0)).catch(e => { console.error(String(e).replace(/jwt=[^\s"&#]+/g, 'jwt=…')); process.exit(1) })
