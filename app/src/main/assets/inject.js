(function () {
if (window.__live) return;
var bridge = window.LiveBridge;
var isYsp = location.hostname.indexOf('yangshipin') >= 0;
var EPG_URL = 'https://capi.yangshipin.cn/api/yspepg/program/';
var HEART_IDLE = 1200, HEART_FAST = 260, STALL_LIMIT = 15000, EPG_EVERY = 300000;
var armed = true, oldVideo = null, oldSrc = '', quality = '', lastHeight = 0;
var lastTime = -1, lastMove = Date.now(), heart = 0, channels = [];
function bigVideo() {
var best = null, area = 0, list = document.querySelectorAll('video');
for (var i = 0; i < list.length; i++) {
var v = list[i], a = (v.videoWidth || 1) * (v.videoHeight || 1) + v.clientWidth * v.clientHeight;
if (a > area) { area = a; best = v; }
}
return best;
}
function addStyle() {
if (document.getElementById('__live_css')) return;
var s = document.createElement('style');
s.id = '__live_css';
s.textContent =
'html,body{background:#000!important;overflow:hidden!important}' +
'body *{visibility:hidden!important}' +
'video[data-live]{visibility:visible!important;position:fixed!important;' +
'left:0!important;top:0!important;right:0!important;bottom:0!important;' +
'width:100vw!important;height:100vh!important;min-width:0!important;min-height:0!important;' +
'max-width:none!important;max-height:none!important;margin:0!important;padding:0!important;' +
'border:0!important;transform:none!important;z-index:2147483647!important;' +
'object-fit:contain!important;background:#000!important}';
(document.head || document.documentElement).appendChild(s);
}
function freeAncestors(v) {
var props = ['transform', 'filter', 'perspective', 'contain', 'will-change', 'clip-path'];
for (var e = v.parentElement; e && e !== document.documentElement; e = e.parentElement) {
for (var i = 0; i < props.length; i++) e.style.setProperty(props[i], 'none', 'important');
}
}
function pin() {
addStyle();
var v = bigVideo();
if (!v) return null;
var list = document.querySelectorAll('video[data-live]');
for (var i = 0; i < list.length; i++) if (list[i] !== v) list[i].removeAttribute('data-live');
if (!v.hasAttribute('data-live')) v.setAttribute('data-live', '1');
freeAncestors(v);
return v;
}
function isFresh(v) {
return v !== oldVideo || v.currentSrc !== oldSrc;
}
function checkPlaying() {
var v = pin();
if (!armed || !v || v.paused || !v.videoWidth || v.readyState < 2 || !isFresh(v)) return;
armed = false;
v.muted = false;
v.volume = 1;
lastMove = Date.now();
setHeart(HEART_IDLE);
var t = isYsp ? tva() : null;
bridge.onPlaying(v.videoWidth, v.videoHeight, location.hostname, t && t.tvIndex ? t.tvIndex.pid : '');
applyQuality();
}
function watchdog() {
var v = bigVideo();
if (armed || !v) return;
if (v.paused) { var p = v.play(); if (p && p.catch) p.catch(function () {}); }
if (v.currentTime !== lastTime) { lastTime = v.currentTime; lastMove = Date.now(); }
else if (Date.now() - lastMove > STALL_LIMIT) { lastMove = Date.now(); bridge.onStall(); }
}
function reportHeight() {
var v = bigVideo();
if (!v || !v.videoHeight || v.videoHeight === lastHeight) return;
lastHeight = v.videoHeight;
bridge.onHeight(lastHeight);
}
function tick() {
checkPlaying();
watchdog();
reportHeight();
if (isYsp) hookPlayer();
if (isYsp && !channels.length) readChannels();
}
function setHeart(ms) {
clearInterval(heart);
heart = setInterval(tick, ms);
}
function findVue(test) {
var root = document.querySelector('#app');
root = root && root.__vue__;
function walk(c) {
if (test(c)) return c;
for (var i = 0; i < c.$children.length; i++) {
var r = walk(c.$children[i]);
if (r) return r;
}
return null;
}
return root ? walk(root) : null;
}
function tva() {
return findVue(function (c) { return c.changeTV && c.tabA; });
}
function player() {
return findVue(function (c) { return c.getLiveUrlsByVid; });
}
function hookPlayer() {
var p = player();
if (!p || p.__liveHooked) return;
var raw = p.getLiveUrlsByVid;
p.__liveHooked = true;
p.getLiveUrlsByVid = function (pid, vid, defn, adjust) {
return raw.call(this, pid, vid, quality || defn || 'fhd', adjust === undefined ? 1 : adjust);
};
}
function applyQuality() {
var p = isYsp ? player() : null;
if (!p || !quality || p.currDef === quality) return;
hookPlayer();
p.onChangeQuality({ fn: quality });
}
function setQuality(fn) {
quality = fn;
if (!armed) applyQuality();
}
function readChannels() {
var t = tva();
if (!t || !t.tabA || !t.tabA.length || !t.tabB || !t.tabB.length) return;
var pick = function (src, group) {
for (var i = 0; i < src.length; i++) {
var c = src[i], paid = c.viewRights && c.viewRights.length;
if (paid || /CGTN|4K|8K/i.test(c.channelName)) continue;
channels.push({ pid: c.pid, name: c.channelName, group: group });
}
};
pick(t.tabA, 0);
pick(t.tabB, 1);
bridge.onChannels(JSON.stringify(channels));
loadEpg();
setInterval(loadEpg, EPG_EVERY);
}
function protobuf(b, start, end, cb) {
var i = start;
function varint() {
var v = 0, m = 1, x;
do { x = b[i++]; v += (x & 127) * m; m *= 128; } while (x > 127);
return v;
}
while (i < end) {
var key = varint(), field = Math.floor(key / 8), wire = key & 7;
if (wire === 0) cb(field, varint());
else if (wire === 2) { var len = varint(); cb(field, null, i, i + len); i += len; }
else if (wire === 1) i += 8;
else if (wire === 5) i += 4;
else return;
}
}
function currentTitle(b) {
var now = Date.now() / 1000, found = '', text = new TextDecoder();
protobuf(b, 0, b.length, function (f, v, s, e) {
if (f !== 2 || s === undefined) return;
var title = '', st = 0, et = 0;
protobuf(b, s, e, function (g, w, s2, e2) {
if (g === 2) title = text.decode(b.subarray(s2, e2));
else if (g === 3) st = w;
else if (g === 4) et = w;
});
if (st <= now && now < et) found = title;
});
return found;
}
function beijingDate() {
var d = new Date(Date.now() + 8 * 3600 * 1000);
var two = function (n) { return (n < 10 ? '0' : '') + n; };
return '' + d.getUTCFullYear() + two(d.getUTCMonth() + 1) + two(d.getUTCDate());
}
function loadEpg() {
var i = 0, done = 0, out = {}, date = beijingDate();
var total = channels.length;
function next() {
if (i >= total) return;
var c = channels[i++];
fetch(EPG_URL + c.pid + '/' + date).then(function (r) {
return r.arrayBuffer();
}).then(function (buf) {
var t = currentTitle(new Uint8Array(buf));
if (t) out[c.pid] = t;
}).catch(function () {}).then(function () {
if (++done === total) bridge.onEpg(JSON.stringify(out));
next();
});
}
for (var n = 0; n < 4; n++) next();
}
function arm() {
armed = true;
oldVideo = bigVideo();
oldSrc = oldVideo ? oldVideo.currentSrc : '';
if (oldVideo) oldVideo.muted = true;
setHeart(HEART_FAST);
}
function tune(pid) {
var t = tva(), item = null, tab = 0;
if (t) {
var a = t.tabA.concat(t.tabB);
for (var i = 0; i < a.length; i++) {
if (a[i].pid === pid) { item = a[i]; tab = i < t.tabA.length ? 0 : 1; }
}
}
if (!item) { location.replace('/tv/home?pid=' + pid); return; }
hookPlayer();
if (t.tvIndex && t.tvIndex.pid === pid) { armed = true; oldVideo = null; setHeart(HEART_FAST); return; }
arm();
t.selectIndex = tab;
t.changeTV(item);
}
function pause() {
var list = document.querySelectorAll('video');
for (var i = 0; i < list.length; i++) list[i].pause();
}
function resume() {
lastMove = Date.now();
var v = bigVideo();
if (v && v.paused) { var p = v.play(); if (p && p.catch) p.catch(function () {}); }
}
window.__live = { tune: tune, pause: pause, resume: resume, quality: setQuality };
document.addEventListener('playing', checkPlaying, true);
addStyle();
setHeart(HEART_FAST);
})();