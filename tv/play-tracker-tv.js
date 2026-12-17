// Tells Playd on the SHIELD to fetch soon when a console stops being used, instead of waiting for the hourly job.
// Node 8 on the TV (root, Homebrew Channel); plain JavaScript, nothing newer than Node 8.
//
// A console "session" is its HDMI input on screen with a picture. It ends when the picture stays away LOST_MS (console off or asleep;
// a mode change comes back sooner), when another input or app comes on screen, or when the TV goes to standby or turns its screen off. If the
// picture was there for at least MIN_PLAY_MS, it POSTs {"console": ...} to the SHIELD's /v1/refresh, which books one early run.
// Everything comes from luna subscriptions the TV pushes, as in ~/dev/input-home: never eim/getHDMISignalInfo (it leaks in eim and
// rebooted the TV), never an input-device grab, no polling.
'use strict';
const cp = require('child_process'), fs = require('fs'), http = require('http'), path = require('path');

const LOST_MS = 8000, MIN_PLAY_MS = 2 * 60 * 1000;
const RETRY_MS = [30e3, 60e3, 120e3, 240e3, 480e3];

// The watcher itself, with its clock, timers and sender passed in so it is tested on the Mac (test.js).
// consoles: { "2": "ps5", ... } (HDMI number -> console). Feed it onApp(appId), onVideo(status message), onPower(state).
function createWatcher(o) {
  const consoles = o.consoles, now = o.now, setT = o.setTimeout, clearT = o.clearTimeout, send = o.send, log = o.log;
  let port = 0, since = null, timer = null, last = null, active = true;
  function clearLost() { if (timer) { clearT(timer); timer = null; } }
  function end(why) {
    clearLost();
    const c = consoles[String(port)], s = since;
    since = null;
    if (!c || s === null) return;
    const played = now() - s;
    if (played < MIN_PLAY_MS) { log(c + ': ' + why + ' after ' + Math.round(played / 1000) + ' s, too short to ask'); return; }
    log(c + ': ' + why + ' after ' + Math.round(played / 60000) + ' min, asking for a refresh');
    send(c, why);
  }
  function onApp(id) {
    const m = /^com\.webos\.app\.hdmi(\d)$/.exec(id || '');
    const p = m ? +m[1] : 0;
    if (p === port) return;
    end('input changed');
    port = p;
    if (last) onVideo(last);
  }
  // The main sink while an HDMI app shows a picture: source HDMI with a size, frame rate and videoInfo. On signal loss these drop to
  // 0/null, then a no-signal photo shows (source JPEG, with a size), and the sink still names the HDMI app (input-home's README).
  function onVideo(j) {
    if (!j || !Array.isArray(j.video)) return;
    last = j;
    if (!port || !consoles[String(port)] || !active) return;
    const v = j.video.filter(x => x && x.sink === 'MAIN')[0];
    if (!v || v.appId !== 'com.webos.app.hdmi' + port) return;
    if (v.connectedSource === 'HDMI' && v.width > 0 && v.frameRate > 0 && v.videoInfo) {
      clearLost();
      if (since === null) since = now();
      return;
    }
    if (since === null || timer) return;
    timer = setT(() => { timer = null; end('no picture'); }, LOST_MS);
  }
  function onPower(state) {
    if (typeof state !== 'string') return;
    // Off is standby, suspend or the screen off; Active and Screen Saver (seen on this TV while idle) are on.
    const was = active;
    active = !/standby|suspend|off/i.test(state);
    if (was && !active) end('TV off');
    if (!was && active && last) onVideo(last);
  }
  return { onApp: onApp, onVideo: onVideo, onPower: onPower };
}

// The consoles from the TV's own input names (eim/getAllInputStatus: the label you gave the input, the brand the TV detected, the HDMI-CEC
// name): { "3": "ps5", ... }. Called once at start; unlike getHDMISignalInfo it doesn't leak in eim (input-home's README).
function consolesFromInputs(j) {
  const out = {};
  const devices = j && Array.isArray(j.devices) ? j.devices : [];
  devices.forEach(d => {
    const m = /^com\.webos\.app\.hdmi(\d)$/.exec((d && d.appId) || '');
    if (!m) return;
    const names = [d.label].concat((d.subList || []).map(x => [x.labelName, x.brandName, x.osdName].join(' '))).join(' ');
    const c = /\b(ps5|playstation)/i.test(names) ? 'ps5' : /\bxbox/i.test(names) ? 'xbox' : /\bswitch/i.test(names) ? 'switch' : null;
    if (c) out[m[1]] = c;
  });
  return out;
}

// POST /v1/refresh, retried with backoff (the TV's network can be slow to come back, or the SHIELD asleep). A newer request for the
// same console replaces one still waiting.
function createSender(receiver, log, setT, clearT) {
  const waiting = {};
  function post(c, why, attempt) {
    const body = JSON.stringify({ console: c, why: why });
    const u = new (require('url').URL)(receiver + '/v1/refresh');
    let done = false;
    const finish = (ok, msg) => {
      if (done) return;
      done = true;
      if (ok) { log(c + ': ' + msg); return; }
      if (attempt >= RETRY_MS.length) { log(c + ': ' + msg + ', giving up'); return; }
      waiting[c] = setT(() => { delete waiting[c]; post(c, why, attempt + 1); }, RETRY_MS[attempt]);
    };
    const req = http.request({
      hostname: u.hostname, port: u.port || 80, path: u.pathname, method: 'POST', timeout: 5000,
      headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) },
    }, res => {
      let t = '';
      res.setEncoding('utf8');
      res.on('data', d => { if (t.length < 2048) t += d; });
      res.on('end', () => {
        if (res.statusCode === 200) {
          let at = '';
          try { at = JSON.parse(t).run_at || ''; } catch (_) {}
          finish(true, 'refresh booked' + (at ? ' for ' + at : ''));
        } else if (res.statusCode >= 400 && res.statusCode < 500) {
          done = true; log(c + ': refresh refused (' + res.statusCode + ')');
        } else finish(false, 'refresh failed (' + res.statusCode + ')');
      });
    });
    req.on('timeout', () => req.abort());
    req.on('error', e => finish(false, 'refresh failed (' + (e.code || 'error') + ')'));
    req.end(body);
  }
  return function send(c, why) {
    if (waiting[c]) { clearT(waiting[c]); delete waiting[c]; }
    post(c, why, 0);
  };
}

function main() {
  const DIR = __dirname, LOG = '/tmp/play-tracker-tv.log';
  const log = m => fs.appendFileSync(LOG, new Date().toISOString() + ' ' + m + '\n');
  let cfg;
  try { cfg = JSON.parse(fs.readFileSync(path.join(DIR, 'config.json'), 'utf8')); } catch (e) { log('no usable config.json, stopping'); return; }
  if (!cfg.receiver) { log('config.json needs receiver, stopping'); return; }
  // a luna subscription: onMsg gets each pushed JSON message; restarted if luna-send exits (as input-home)
  function subscribe(uri, onMsg) {
    const c = cp.spawn('luna-send', ['-i', uri, '{"subscribe":true}'], { stdio: ['pipe', 'pipe', 'ignore'] });
    let buf = '';
    c.stdout.on('data', d => {
      buf += d;
      let k;
      while ((k = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, k); buf = buf.slice(k + 1);
        const i = line.indexOf('{');
        if (i < 0) continue;
        let j;
        try { j = JSON.parse(line.slice(i)); } catch (_) { continue; }
        onMsg(j);
      }
    });
    c.on('exit', () => setTimeout(() => subscribe(uri, onMsg), 3000));
  }
  function luna(uri, body, cb) {
    cp.execFile('luna-send', ['-n', '1', '-w', '3000', uri, JSON.stringify(body)], { timeout: 5000 }, (e, out, err) => {
      const t = String(out) + String(err), i = t.indexOf('{');
      let j = null;
      try { j = JSON.parse(t.slice(i, t.lastIndexOf('}') + 1)); } catch (_) {}
      cb(j);
    });
  }
  // consoles in config.json (HDMI number -> console) override the names; otherwise the names, retried a few times while the TV is starting
  function start(consoles) {
    const w = createWatcher({
      consoles: consoles, now: Date.now, setTimeout: setTimeout, clearTimeout: clearTimeout, log: log,
      send: createSender(cfg.receiver.replace(/\/+$/, ''), log, setTimeout, clearTimeout),
    });
    log('started: ' + (Object.keys(consoles).map(k => 'HDMI ' + k + ' ' + consoles[k]).join(', ') || 'no consoles found'));
    subscribe('luna://com.webos.service.tvpower/power/getPowerState', j => w.onPower(j.state));
    subscribe('luna://com.webos.applicationManager/getForegroundAppInfo', j => { if (typeof j.appId === 'string') w.onApp(j.appId); });
    subscribe('luna://com.webos.service.videooutput/getStatus', w.onVideo);
  }
  if (cfg.consoles && Object.keys(cfg.consoles).length) { start(cfg.consoles); return; }
  let tries = 0;
  (function names() {
    luna('luna://com.webos.service.eim/getAllInputStatus', {}, j => {
      const found = consolesFromInputs(j);
      if (Object.keys(found).length || ++tries >= 5) start(found);
      else setTimeout(names, 30000);
    });
  })();
}
module.exports = { consolesFromInputs: consolesFromInputs, createWatcher: createWatcher, createSender: createSender, LOST_MS: LOST_MS, MIN_PLAY_MS: MIN_PLAY_MS };
if (require.main === module) main();
