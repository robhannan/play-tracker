// Tests for the watcher, on the Mac: node tv/test.js
'use strict';
const assert = require('assert'), http = require('http');
const W = require('./play-tracker-tv.js');

function rig() {
  let t = 0, seq = 0;
  const timers = {}, sent = [], logs = [];
  const w = W.createWatcher({
    consoles: { 2: 'ps5', 3: 'xbox' }, now: () => t, log: m => logs.push(m), send: (c, why) => sent.push(c + ':' + why),
    setTimeout: (f, ms) => { const id = ++seq; timers[id] = { f: f, at: t + ms }; return id; },
    clearTimeout: id => { delete timers[id]; },
  });
  function advance(ms) {
    const end = t + ms;
    for (;;) {
      const due = Object.keys(timers).map(Number).filter(id => timers[id].at <= end).sort((a, b) => timers[a].at - timers[b].at)[0];
      if (due === undefined) break;
      const x = timers[due]; delete timers[due]; t = x.at; x.f();
    }
    t = end;
  }
  return { w: w, sent: sent, logs: logs, advance: advance };
}
const pic = n => ({ video: [{ sink: 'MAIN', appId: 'com.webos.app.hdmi' + n, connectedSource: 'HDMI', width: 3840, frameRate: 60, videoInfo: {} }] });
const lost = n => ({ video: [{ sink: 'MAIN', appId: 'com.webos.app.hdmi' + n, connectedSource: 'HDMI', width: 0, frameRate: 0, videoInfo: null }] });
const noSignalPhoto = n => ({ video: [{ sink: 'MAIN', appId: 'com.webos.app.hdmi' + n, connectedSource: 'JPEG', width: 3840, frameRate: 60, videoInfo: {} }] });
const MIN = 60e3;

const tests = {
  'consoles come from the input names'() {
    const j = { devices: [
      { label: 'SHIELD', appId: 'com.webos.app.hdmi1', subList: [{ osdName: 'SHIELD' }] },
      { label: 'XBOX', appId: 'com.webos.app.hdmi2', subList: [{ brandName: 'XBOX', labelName: 'XBOX' }] },
      { label: 'HDMI3', appId: 'com.webos.app.hdmi3', subList: [{ osdName: 'PlayStation 5' }] },
      { label: 'Switch2', appId: 'com.webos.app.hdmi4', subList: [{ brandName: 'Switch2', labelName: 'Switch2' }] },
    ] };
    assert.deepStrictEqual(W.consolesFromInputs(j), { 2: 'xbox', 3: 'ps5', 4: 'switch' });
    assert.deepStrictEqual(W.consolesFromInputs(null), {});
  },
  'console turned off after play asks once'() {
    const r = rig();
    r.w.onPower('Active'); r.w.onApp('com.webos.app.hdmi2'); r.w.onVideo(pic(2));
    r.advance(30 * MIN);
    r.w.onVideo(lost(2)); r.advance(3000); r.w.onVideo(noSignalPhoto(2));
    r.advance(10000);
    assert.deepStrictEqual(r.sent, ['ps5:no picture']);
    r.advance(60 * MIN);
    assert.strictEqual(r.sent.length, 1);
  },
  'a mode change shorter than the lost time is not an end'() {
    const r = rig();
    r.w.onApp('com.webos.app.hdmi3'); r.w.onVideo(pic(3)); r.advance(10 * MIN);
    r.w.onVideo(lost(3)); r.advance(4000); r.w.onVideo(pic(3)); r.advance(20000);
    assert.deepStrictEqual(r.sent, []);
  },
  'switching input ends the session at once'() {
    const r = rig();
    r.w.onApp('com.webos.app.hdmi3'); r.w.onVideo(pic(3)); r.advance(5 * MIN);
    r.w.onApp('com.webos.app.hdmi1'); r.w.onVideo(pic(1));
    assert.deepStrictEqual(r.sent, ['xbox:input changed']);
    r.advance(5 * MIN); r.w.onApp('com.webos.app.home');
    assert.strictEqual(r.sent.length, 1, 'HDMI 1 is not a console');
  },
  'TV off ends the session'() {
    const r = rig();
    r.w.onPower('Active'); r.w.onApp('com.webos.app.hdmi2'); r.w.onVideo(pic(2)); r.advance(45 * MIN);
    r.w.onPower('Screen Saver');
    assert.deepStrictEqual(r.sent, [], 'the screen saver is not off');
    r.w.onPower('Active Standby');
    assert.deepStrictEqual(r.sent, ['ps5:TV off']);
    r.w.onVideo(lost(2)); r.advance(20000); r.w.onApp('com.webos.app.home');
    assert.strictEqual(r.sent.length, 1);
  },
  'a short look is not play'() {
    const r = rig();
    r.w.onApp('com.webos.app.hdmi2'); r.w.onVideo(pic(2)); r.advance(MIN);
    r.w.onApp('com.webos.app.home');
    assert.deepStrictEqual(r.sent, []);
  },
  'no picture yet when the input comes up does not start a session'() {
    const r = rig();
    r.w.onVideo(noSignalPhoto(2)); r.w.onApp('com.webos.app.hdmi2'); r.advance(10 * MIN);
    r.w.onApp('com.webos.app.home');
    assert.deepStrictEqual(r.sent, []);
  },
  'the session starts when the picture first shows, not when the input was chosen'() {
    const r = rig();
    r.w.onApp('com.webos.app.hdmi2'); r.w.onVideo(lost(2)); r.advance(5 * MIN);
    r.w.onVideo(pic(2)); r.advance(MIN);
    r.w.onApp('com.webos.app.home');
    assert.deepStrictEqual(r.sent, []);
  },
};

// The sender against a local server standing in for the SHIELD.
function senderTest(done) {
  const bodies = [];
  const srv = http.createServer((req, res) => {
    let b = ''; req.on('data', d => { b += d; });
    req.on('end', () => {
      bodies.push(req.method + ' ' + req.url + ' ' + b);
      res.writeHead(200, { 'Content-Type': 'application/json' }); res.end('{"console":"ps5","run_at":"2026-12-17T20:03:00Z"}');
    });
  });
  srv.listen(0, '127.0.0.1', () => {
    const logs = [];
    const send = W.createSender('http://127.0.0.1:' + srv.address().port, m => logs.push(m), setTimeout, clearTimeout);
    send('ps5', 'no picture');
    setTimeout(() => {
      srv.close();
      assert.deepStrictEqual(bodies, ['POST /v1/refresh {"console":"ps5","why":"no picture"}']);
      assert.deepStrictEqual(logs, ['ps5: refresh booked for 2026-12-17T20:03:00Z']);
      done();
    }, 300);
  });
}

let failed = 0;
for (const name of Object.keys(tests)) {
  try { tests[name](); console.log('ok   ' + name); } catch (e) { failed++; console.log('FAIL ' + name + '\n  ' + e.message); }
}
senderTest(() => {
  console.log('ok   sender posts to /v1/refresh');
  if (failed) { console.log(failed + ' failed'); process.exit(1); }
});
