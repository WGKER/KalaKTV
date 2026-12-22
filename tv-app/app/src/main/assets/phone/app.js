/* KalaKTV 手机点歌页。原生 JS，无构建步骤。
   协议：docs/m2-protocol.md（队列、控制 WebSocket）、docs/m1-server.md（网盘、在线找歌、任务）。
   界面：docs/design/ui-mockups-v5.html 手机画板（v4 的类名与结构，v5 的入口磁贴、遥控栏 dock、设置页、网盘弹层）。
   约定：所有来自服务端或别人输入的文本一律走 textContent（h() 自动处理），不拼 innerHTML。 */
'use strict';

const ROOM = 'default';
const MIC_ONLY = !!document.querySelector('meta[name=kala-mic-only]');
const app = document.getElementById('app');

/* ============================================================ 小工具 */
const LS = {
  get(k, d) { try { const v = localStorage.getItem('ktv.' + k); return v == null ? d : JSON.parse(v); } catch (e) { return d; } },
  set(k, v) { try { localStorage.setItem('ktv.' + k, JSON.stringify(v)); } catch (e) { /* 隐私模式 */ } },
};

/** h('div.a.b', {onclick, ...}, ...子节点)：字符串子节点一律作为文本插入（自动转义）。props 可省。 */
function h(tag, props, ...kids) {
  const [t, ...cls] = tag.split('.');
  const el = document.createElement(t || 'div');
  if (cls.length) el.className = cls.join(' ');
  if (props == null || typeof props !== 'object' || props instanceof Node || Array.isArray(props)) {
    kids.unshift(props); props = null;
  }
  if (props) {
    for (const [k, v] of Object.entries(props)) {
      if (v == null || v === false) continue;
      if (k === 'class') el.className += (el.className ? ' ' : '') + v;
      else if (k === 'style') el.style.cssText = v;
      else if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2), v);
      else if (k === 'value' || k === 'checked') el[k] = v;
      else el.setAttribute(k, v === true ? '' : String(v));
    }
  }
  append(el, kids);
  return el;
}
function append(el, ...kids) {
  for (const c of kids.flat(9)) {
    if (c == null || c === false || c === '') continue;
    el.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return el;
}
function fill(el, ...kids) { el.textContent = ''; return append(el, kids); }

/** 24×24 线条图标（描边色由 CSS 决定）。paths 是 path 的 d 字符串数组；fillIt：实心。 */
const SVGNS = 'http://www.w3.org/2000/svg';
function svg(paths, cls, fillIt) {
  const s = document.createElementNS(SVGNS, 'svg');
  s.setAttribute('viewBox', '0 0 24 24'); s.setAttribute('aria-hidden', 'true');
  if (cls) s.setAttribute('class', cls);
  for (const d of [].concat(paths)) {
    const e = document.createElementNS(SVGNS, 'path');
    e.setAttribute('d', d);
    if (fillIt) e.setAttribute('fill', 'currentColor');
    s.append(e);
  }
  return s;
}
const circ = (cx, cy, r) => `M${cx - r} ${cy}a${r} ${r} 0 1 0 ${2 * r} 0a${r} ${r} 0 1 0 ${-2 * r} 0`;
const ICO = {
  mic: ['M12 3a3 3 0 0 0-3 3v5a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3zM6 11a6 6 0 0 0 12 0M12 17v4M9 21h6'],
  note: ['M9 18V5l10-2v13', circ(6.5, 18, 2.5), circ(16.5, 16, 2.5)],
  chart: ['M5 20v-9M12 20V4M19 20v-6'],
  fresh: ['M12 3l2.2 6.8L21 12l-6.8 2.2L12 21l-2.2-6.8L3 12l6.8-2.2z'],
  lib: ['M4 6h16M4 12h16M4 18h16'],
  find: [circ(11, 11, 6), 'M20 20l-4.5-4.5'],
  pause: ['M8 5v14M16 5v14'],
  play: ['M8 5l11 7-11 7z'],
  next: ['M6 5l9 7-9 7z', 'M18 5v14'],
  redo: ['M4 12a8 8 0 1 0 2.6-5.9', 'M4 4v4.5h4.5'],
  vol: ['M4 9v6h4l5 4V5L8 9z', 'M16.5 8.5a5 5 0 0 1 0 7'],
};

/** 画板里按钮是 span；保留标签和类名，补上可点与键盘。 */
function btn(cls, text, fn, extra) {
  // 'b' / 'span' 直接当标签名（提示条里的链接是 <b>，画板 .snack b、.warnbar b 靠它）；其余是 span 加类名
  const el = h(cls === 'b' || cls === 'span' ? cls : 'span.' + cls, { role: 'button', tabindex: 0, ...(extra || {}) }, text);
  if (fn) tap(el, fn);
  return el;
}
function tap(el, fn) {
  el.setAttribute('role', 'button');
  if (!el.hasAttribute('tabindex')) el.tabIndex = 0;
  el.addEventListener('click', (e) => { if (!el.classList.contains('dis')) fn(e); });
  el.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); el.click(); } });
  return el;
}

function mmss(ms) {
  if (ms == null || !isFinite(ms) || ms < 0) return '--:--';
  const s = Math.floor(ms / 1000);
  return String(Math.floor(s / 60)).padStart(2, '0') + ':' + String(s % 60).padStart(2, '0');
}
function pct(x) { return Math.max(0, Math.min(100, Math.round(x))); }
function songLine(t, a) { return a ? `${t} · ${a}` : t; }
function sizeText(n) {
  if (!n) return '';
  if (n >= 1073741824) return (n / 1073741824).toFixed(1) + ' GB';
  if (n >= 1048576) return Math.round(n / 1048576) + ' MB';
  return Math.max(1, Math.round(n / 1024)) + ' KB';
}
function ago(ms) {
  if (!ms) return '';
  const d = new Date(ms), now = new Date();
  const hm = String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
  if (d.toDateString() === now.toDateString()) return '今天 ' + hm;
  const y = new Date(now); y.setDate(now.getDate() - 1);
  if (d.toDateString() === y.toDateString()) return '昨天 ' + hm;
  return `${d.getMonth() + 1} 月 ${d.getDate()} 日 ${hm}`;
}
const STAGE_NAME = { download: '下载', probe: '探测', separate: '分离', lyrics: '歌词', package: '封装' };
const STAGES = ['download', 'probe', 'separate', 'lyrics', 'package'];
const IS_IOS = /iPhone|iPad|iPod/.test(navigator.userAgent) || (/Macintosh/.test(navigator.userAgent) && navigator.maxTouchPoints > 1);
const IS_ANDROID = /Android/i.test(navigator.userAgent);

/* ============================================================ 身份：客户端 id 与昵称（存本地） */
function newId() {
  const a = new Uint8Array(9);
  (window.crypto || {}).getRandomValues ? crypto.getRandomValues(a) : a.forEach((_, i) => { a[i] = Math.random() * 256; });
  return 'p_' + Array.from(a, (b) => 'abcdefghijklmnopqrstuvwxyz0123456789'[b % 36]).join('');
}
const ID_RE = /^[A-Za-z0-9_-]{1,64}$/;
function initId() {
  // ?id= 只给调试用（同一浏览器开两个标签模拟两部手机），写进 sessionStorage，不影响本机长期 id
  const q = new URLSearchParams(location.search).get('id');
  if (q && ID_RE.test(q)) { try { sessionStorage.setItem('ktv.cid', q); } catch (e) { /* */ } return q; }
  try { const s = sessionStorage.getItem('ktv.cid'); if (s && ID_RE.test(s)) return s; } catch (e) { /* */ }
  let id = LS.get('cid', '');
  if (!ID_RE.test(id)) { id = newId(); LS.set('cid', id); }
  return id;
}
function guessName() {
  const ua = navigator.userAgent;
  if (/iPhone/.test(ua)) return 'iPhone';
  if (/iPad/.test(ua) || (/Macintosh/.test(ua) && navigator.maxTouchPoints > 1)) return 'iPad';
  const m = ua.match(/Android[^;)]*;\s*([^;)]+?)(?:\s+Build\/[^;)]*)?\)/);
  if (m && m[1] && m[1].trim() !== 'K' && !/^wv$|^Linux/i.test(m[1].trim())) return m[1].trim().slice(0, 32);
  if (IS_ANDROID) return '安卓手机';
  return '这台设备';
}
// 按码点截（不切开 emoji 的代理对，否则 encodeURIComponent 抛错、永远连不上）
function cleanName(s) {
  // 按码点截 32 个；只去掉落单的半个代理字符（会让 URL 编码出错），完整的 emoji 保留
  const lone = (c) => c.length === 1 && c.charCodeAt(0) >= 0xD800 && c.charCodeAt(0) <= 0xDFFF;
  return Array.from(String(s || '').replace(/\s+/g, ' ').trim()).filter((c) => !lone(c)).slice(0, 32).join('').trim();
}

/* ============================================================ 全局状态 */
/* WEBMIC_PURE_BEGIN —— 网页麦克风的纯逻辑（无 DOM / 网络），scripts/test_webmic.js 单测 */
/** iOS 上的浏览器种类：'safari' | 'other'（Chrome/Firefox/Edge/微信等 WebView）| null（不是 iOS）。
 *  iOS 上只有 Safari 能放行自签证书页面里的 getUserMedia（M0 实测）。 */
function iosBrowserKind(ua, isIos) {
  if (!isIos) return null;
  return /CriOS|FxiOS|EdgiOS|OPiOS|OPT\/|GSA\/|DuckDuckGo|YaBrowser|UCBrowser|MQQBrowser|MicroMessenger|\bQQ\/|Instagram|FBAN|FBAV|\bLine\/|baiduboxapp|Quark|Brave/i.test(ua || '') ? 'other' : 'safari';
}
/** HTTP 页跳到安全连接的地址（docs/m3-protocol.md 6.3 身份迁移）。 */
function secureMicUrl(httpsUrl, cid, name) {
  const e = encodeURIComponent;
  return String(httpsUrl).replace(/\/+$/, '') + '/phone/#/mic?cid=' + e(cid) + '&name=' + e(name || '');
}
/** 从 HTTPS 页的 hash 取迁移来的身份；不合法返回 null。 */
function parseIdentityHash(hash, idRe) {
  const m = /^#\/?mic\?(.*)$/.exec(hash || '');
  if (!m) return null;
  const p = new URLSearchParams(m[1]);
  const cid = p.get('cid');
  if (!cid || !idRe.test(cid)) return null;
  return { cid, name: p.get('name') || '' };
}
/** 采样率不是 48000 就不发（协议第 3 节）。返回错误文案或 null。 */
function sampleRateError(rate) {
  return rate === 48000 ? null : `这台手机的音频采样率是 ${rate} Hz，不是 48000，没法当麦克风。`;
}
/** 发送背压：bufferedAmount 超过 max(4096 字节, 4 个包) 就丢这一包。 */
function dropForBackpressure(buffered, packetBytes) { return buffered > Math.max(4096, 4 * packetBytes); }
function backoffMs(n) { return Math.min(10000, 500 * 2 ** n); }
/** 采集被打断的原因（'' = 正常）。ctxState 里 iOS 会给非标准的 'interrupted'。 */
function interruptReason(o) {
  if (o.trackEnded) return '麦克风被系统收回';
  if (o.trackMuted) return '麦克风被占用（来电或别的 App）';
  if (o.ctxState && o.ctxState !== 'running') return '音频被系统暂停';
  if (o.hidden) return '页面在后台';
  return '';
}
/** 页面该显示哪种。wm 是引擎状态（phase: idle|starting|running|error）。 */
function webMicMode(o) {
  if (o.uaKind === 'other') return 'ios_other';
  if (!o.secure) return !o.cfgLoaded ? 'loading' : o.httpsUrl ? 'to_https' : 'no_https';
  const w = o.wm;
  if (w.phase === 'starting') return 'starting';
  if (w.phase === 'running') return w.interrupted ? 'interrupted' : 'running';
  if (w.phase === 'error') return 'error';
  return o.occupied ? 'occupied' : 'start';
}
/** 收音中圆圈里的字 + 副提示。 */
function micStatusText(w) {
  if (w.phase === 'starting') return '正在打开麦克风…';
  if (w.sig !== 'open') return '正在连接…';
  if (w.peer !== 'open') {
    if (w.timedOut) return '手机和电视可能不在同一个网络';
    return w.tvOnline === false ? '电视没连上' : '正在连接电视…';
  }
  const st = w.stats && w.stats.state;
  if (!st) return '已连上电视';
  if (st === 'live') return '正在收音';
  if (st === 'silent') return '电视没收到声音';
  if (st === 'bad_rate') return '采样率不对，电视不收';
  if (st === 'interrupted') return '采集已中断';
  return '正在收音';
}
/** 网页麦“代际”流程：start / stop / resume 每个 await 之后核对代际，stop 或出错会递增，
 *  过期的流程立刻释放自己刚拿到的资源并退出，所以只可能有一路采集，stop 之后不会再进入 running。
 *  d：{ getPhase, setPhase(p), openAudio(), openMic(ctx), disposeAudio(ctx), disposeMic(mic), adopt(ctx, mic),
 *       needReopen(), swap(ctx, mic), resumeCtx(), afterReopen(), release(), onStarted(), onFail(e), check() } */
function makeMicFlow(d) {
  let gen = 0, resuming = false;
  const drop = (ctx, mic) => { if (mic) d.disposeMic(mic); if (ctx) d.disposeAudio(ctx); };
  const flow = {
    gen: () => gen,
    async start() {
      const ph = d.getPhase();
      if (ph === 'starting' || ph === 'running') return;
      const my = ++gen;
      resuming = false;
      d.release();
      d.setPhase('starting');
      let ctx = null, mic = null;
      try {
        ctx = await d.openAudio();
        if (my !== gen) { drop(ctx, null); return; }
        mic = await d.openMic(ctx);
        if (my !== gen) { drop(ctx, mic); return; }
        d.adopt(ctx, mic); ctx = mic = null;
        d.setPhase('running');
        d.onStarted();
      } catch (e) {
        drop(ctx, mic);
        if (my === gen) flow.fail(e);
      }
    },
    stop() { gen++; resuming = false; d.release(); d.setPhase('idle'); },
    fail(e) { gen++; resuming = false; d.release(); d.onFail(e); d.setPhase('error'); },
    async resume() {
      if (d.getPhase() !== 'running' || resuming) return;
      resuming = true;
      const my = gen;
      let ctx = null, mic = null;
      try {
        if (d.needReopen()) {
          ctx = await d.openAudio();
          if (my !== gen) { drop(ctx, null); return; }
          mic = await d.openMic(ctx);
          if (my !== gen) { drop(ctx, mic); return; }
          d.swap(ctx, mic); ctx = mic = null;
          await d.afterReopen();
        } else await d.resumeCtx();
      } catch (e) {
        drop(ctx, mic);
        if (my === gen) { flow.fail(e); return; }
      } finally { if (my === gen) resuming = false; }
      if (my === gen) d.check();
    },
  };
  return flow;
}
/** presence.mics 里有自己的 id 才算“麦克风应用正在用”；本页刚停止的 5 秒内不算（服务端摘除有延迟）。 */
function micOccupied(mics, cid, stoppedAt, now) {
  if (stoppedAt && now - stoppedAt < 5000) return false;
  return (mics || []).some((x) => x && x.id === cid);
}
/* WEBMIC_PURE_END */
// §6.3：从 HTTP 页跳来的 HTTPS 页，地址里带 cid / name：采用并存进本地存储（两个来源的存储不共享）
(function migrateIdentity() {
  if (location.protocol !== 'https:') return;
  const id = parseIdentityHash(location.hash, ID_RE);
  if (!id) return;
  LS.set('cid', id.cid);
  try { sessionStorage.removeItem('ktv.cid'); } catch (e) { /* */ }
  const nm = cleanName(id.name);
  if (nm) LS.set('name', nm);
  try { history.replaceState(history.state, '', location.pathname + location.search + '#/mic'); } catch (e) { /* */ }
})();
const S = {
  cid: initId(),
  name: cleanName(LS.get('name', '')) || guessName(),
  nameSet: !!LS.get('name', ''),
  snap: null,            // 最近一次 snapshot（被 queue/settings/presence 增量覆盖）
  rev: -1,
  progress: null, progressAt: 0,
  conn: 'connecting',    // connecting | open | retrying | replaced | bad
  connReason: '',
  fails: 0, everOpen: false,
  stats: null,
  netdisk: null,         // /api/netdisk/status
  pickQ: '',
  nd: { sel: new Map() },   // 网盘选中项：path -> {name,title,artist}
  online: null,          // 最近一次在线搜索 {key, items}
  downloaded: new Set(), // 本次已提交下载的候选链接
  busy: new Set(),       // 在途请求的 key（见 once）
  myShuffle: 0,          // 自己发起打乱的时间（区分别人打乱）
  curChangedAt: 0,       // 本机最近一次看到“正在唱”换歌的时间
};

// 安卓 Chrome 在安全上下文里能拿到机型名；只在用户没改过昵称时用
if (!S.nameSet && navigator.userAgentData && navigator.userAgentData.getHighEntropyValues) {
  navigator.userAgentData.getHighEntropyValues(['model']).then((v) => {
    const m = cleanName(v && v.model);
    if (m && !S.nameSet) { S.name = m; changed(); }
  }).catch(() => {});
}

/* 渲染订阅：live(fn) 在当前页面存活期间，每次状态变化都重跑；切页面时整体清掉 */
let lives = [], leaves = [];
function live(fn, kind) { const e = { fn, kind: kind || 'state' }; lives.push(e); fn(); return fn; }
function onLeave(fn) { leaves.push(fn); }
function changed(kind) {
  kind = kind || 'state';
  for (const e of lives.slice()) {
    if (kind === 'state' || e.kind === kind) {
      try { e.fn(); } catch (err) { console.error(err); }
    }
  }
}
/** 在途保护：同一个 key 的请求没回来之前，再点不发。状态记在 S.busy 里，重绘后按钮照样置灰 */
function isBusy(key) { return S.busy.has(key); }
async function once(key, fn) {
  if (S.busy.has(key)) return null;
  S.busy.add(key); changed();
  try { return await fn(); } finally { S.busy.delete(key); changed(); }
}
function every(ms, fn) { const t = setInterval(fn, ms); onLeave(() => clearInterval(t)); }

function snap() {
  return S.snap || { current: null, queue: [], reserved: [], settings: {}, presence: { tv: false, phones: 0, mics: [] }, queue_rev: 0, shuffle_undo: false };
}
/** 已点（排队、预约、正在唱）的 song_id -> 队列项 */
function queuedMap() {
  const m = new Map(), s = snap();
  for (const it of [s.current, ...s.queue, ...s.reserved]) if (it && !m.has(it.song_id)) m.set(it.song_id, it);
  return m;
}

/* ============================================================ HTTP */
class ApiError extends Error {
  constructor(status, code, message, extra) { super(message); this.status = status; this.code = code; this.extra = extra || {}; }
}
async function api(method, path, body, opt) {
  const timeout = (opt && opt.timeout) || 15000;
  const ctl = typeof AbortController === 'function' ? new AbortController() : null;
  const timer = setTimeout(() => ctl && ctl.abort(), timeout);
  let r, txt = '';
  try {
    r = await fetch(path, {
      method, cache: 'no-store', signal: ctl && ctl.signal,
      headers: body !== undefined ? { 'Content-Type': 'application/json' } : {},
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    txt = await r.text();
  } catch (e) {
    const to = ctl && ctl.signal.aborted;
    throw new ApiError(0, to ? 'timeout' : 'network', to ? '服务器太久没回应，稍后再试' : '网络不通，连不上服务器');
  } finally { clearTimeout(timer); }
  let data = null;
  try { data = txt ? JSON.parse(txt) : null; } catch (e) { data = null; }
  if (!r.ok) {
    // 错误体统一是 {detail:{code,message,...}}；只有参数类型不对时是 FastAPI 默认的 422（detail 是数组）
    const d = data && data.detail;
    let code = 'http_' + r.status, msg = `出错了（${r.status}）`, extra = {};
    if (d && typeof d === 'object' && !Array.isArray(d)) { code = d.code || code; msg = d.message || msg; extra = d; }
    else if (Array.isArray(d)) { code = 'bad_request'; msg = '请求参数不对'; }
    throw new ApiError(r.status, code, msg, extra);
  }
  if (data === null && txt) throw new ApiError(r.status, 'bad_json', '服务器返回的内容看不懂');
  return data == null ? {} : data;
}
/** 服务端错误码 → 给人看的话；没有特别说法就用服务端的 message */
const ERR_TEXT = {
  song_playing: '这首正在唱，切歌后再改',
  search_failed: '搜索暂时出错了，过一会儿再试',
};
function errText(e) {
  if (e && ERR_TEXT[e.code]) return ERR_TEXT[e.code];
  return e ? e.message : '出错了';
}
const qs = (o) => Object.entries(o).filter(([, v]) => v != null && v !== '').map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(v)}`).join('&');

let statsBusy = false;
async function refreshStats() {
  if (statsBusy) return;
  statsBusy = true;
  try { S.stats = await api('GET', '/api/library/stats'); changed(); } catch (e) { /* 角标拿不到就不显示 */ } finally { statsBusy = false; }
}
async function netdiskStatus() {
  if (!S.netdisk || Date.now() - (S.netdiskAt || 0) > 60000) {   // 超过一分钟重读：用户在 OpenList 里重新登录后，提示条要能消掉
    try { S.netdisk = await api('GET', '/api/netdisk/status'); } catch (e) { S.netdisk = { enabled: false, error: e.message }; }
    S.netdiskAt = Date.now();
  }
  return S.netdisk;
}

/* ============================================================ 控制 WebSocket（协议第 3 节） */
const WS = {
  ws: null, pingT: null, watchT: null, retryT: null, lastPong: 0, seq: 0, waits: new Map(),
  url() {
    const p = location.protocol === 'https:' ? 'wss:' : 'ws:';
    return `${p}//${location.host}/ws/room?` + qs({ room: ROOM, role: 'phone', id: S.cid, name: S.name });
  },
  connect() {
    if (MIC_ONLY) return;
    clearTimeout(this.retryT); this.retryT = null;
    if (this.ws) return;
    if (S.conn !== 'retrying') S.conn = 'connecting';
    let ws;
    let url;
    try { url = this.url(); } catch (e) { S.name = guessName(); url = this.url(); }   // 昵称里有坏字符：退回默认名
    try { ws = new WebSocket(url); } catch (e) { this.closed(1006, ''); return; }
    this.ws = ws;
    // 握手超时：WebKit 有时连接已失败（readyState=3）却不触发 onclose，10 秒没连上就判死重试
    clearTimeout(this.openT);
    this.openT = setTimeout(() => { if (this.ws === ws && ws.readyState !== 1) this.drop(); }, 10000);
    ws.onopen = () => {
      clearTimeout(this.openT);
      S.conn = 'open'; S.fails = 0; S.everOpen = true; S.connReason = '';
      this.lastPong = Date.now();
      this.ping();
      this.pingT = setInterval(() => this.ping(), 15000);
      this.watchT = setInterval(() => {   // 收不到 pong 超过 40 秒：当断线
        if (Date.now() - this.lastPong > 40000) this.drop();
      }, 5000);
      changed();
    };
    ws.onmessage = (ev) => { if (ws === this.ws) this.onMessage(ev.data); };
    ws.onclose = (ev) => { if (ws === this.ws) this.closed(ev.code, ev.reason); };
    ws.onerror = () => { /* 随后会有 onclose */ };
    changed();
  },
  /** 主动判死：不等浏览器的 onclose（断网时可能很久才来） */
  drop() {
    const ws = this.ws;
    if (!ws) return;
    ws.onclose = ws.onmessage = ws.onopen = null;
    try { ws.close(); } catch (e) { /* */ }
    this.closed(1006, 'no pong');
  },
  closed(code, reason) {
    clearInterval(this.pingT); clearInterval(this.watchT); clearTimeout(this.openT);
    this.ws = null;
    for (const [, w] of this.waits) { clearTimeout(w.t); w.reject(new ApiError(0, 'disconnected', '连接断了，没送到')); }
    this.waits.clear();
    if (code === 4000) { S.conn = 'replaced'; changed(); return; }       // 同一 id 在别处连上了：不自动重连
    if (code === 4400) { S.conn = 'bad'; S.connReason = reason || ''; changed(); return; }
    S.fails += 1;
    S.conn = 'retrying';
    const delay = Math.min(10000, 500 * Math.pow(2, Math.min(S.fails - 1, 5)) * (0.8 + Math.random() * 0.4));
    this.retryT = setTimeout(() => this.connect(), delay);
    changed();
  },
  now() {   // 立刻重连（“再试一次”、回到前台、网络恢复）
    if (this.ws && S.conn === 'open') return;
    if (this.ws) { this.ws.onclose = this.ws.onmessage = this.ws.onopen = null; try { this.ws.close(); } catch (e) { /* */ } this.ws = null; }
    clearTimeout(this.retryT);
    this.connect();
  },
  ping() { this.raw({ type: 'ping', t: Date.now() }); },
  raw(msg) {
    if (!this.ws || this.ws.readyState !== 1) return false;
    try { this.ws.send(JSON.stringify(msg)); return true; } catch (e) { return false; }
  },
  /** 发带 id 的消息，等 ack / error（8 秒超时） */
  send(msg) {
    return new Promise((resolve, reject) => {
      if (S.conn !== 'open') { reject(new ApiError(0, 'offline', '还没连上电视服务器，稍等一下再试')); return; }
      const id = 'm' + (++this.seq);
      const t = setTimeout(() => { this.waits.delete(id); reject(new ApiError(0, 'timeout', '服务器没回应')); }, 8000);
      this.waits.set(id, { resolve, reject, t });
      if (!this.raw({ ...msg, id })) { clearTimeout(t); this.waits.delete(id); reject(new ApiError(0, 'offline', '没送出去')); }
    });
  },
  onMessage(text) {
    let m;
    try { m = JSON.parse(text); } catch (e) { return; }
    if (!m || typeof m !== 'object') return;
    switch (m.type) {
      case 'pong': this.lastPong = Date.now(); return;
      case 'hb': return;
      case 'welcome':
        if (m.name) S.serverName = m.name;
        return;
      case 'snapshot': {   // 全量：总是整体覆盖（服务重启后 rev 会变小）
        const { type, ...body } = m;
        S.snap = body; S.rev = m.rev;
        S.progress = m.progress || null; S.progressAt = Date.now();
        changed(); changed('progress'); refreshStats();
        return;
      }
      case 'queue': case 'settings': case 'presence': {
        if (typeof m.rev !== 'number' || !S.snap) { this.raw({ type: 'sync' }); return; }
        if (m.rev <= S.rev) return;
        if (m.rev > S.rev + 1) this.raw({ type: 'sync' });   // 漏了消息：要全量，这条照常先用上
        S.rev = m.rev;
        if (m.type === 'queue') {
          const prevCur = S.snap.current && S.snap.current.qid;
          for (const k of ['queue_rev', 'shuffle_undo', 'current', 'queue', 'reserved']) S.snap[k] = m[k];
          if ((m.current && m.current.qid) !== prevCur) { S.progress = null; S.curChangedAt = Date.now(); changed('progress'); }
          onQueueCause(m);
          if (m.cause && m.cause.kind === 'song_updated') window.dispatchEvent(new CustomEvent('ktv:songupd', { detail: m.cause.song_id }));
          refreshStats();
        } else if (m.type === 'settings') S.snap.settings = m.settings;
        else S.snap.presence = m.presence;
        changed();
        return;
      }
      case 'progress':
        S.progress = m.progress || null; S.progressAt = Date.now();
        changed('progress');
        return;
      case 'notice':
        toast(String(m.text || ''), { err: m.level === 'error' });
        return;
      case 'ack': case 'error': {
        const w = this.waits.get(m.id);
        if (w) {
          this.waits.delete(m.id); clearTimeout(w.t);
          if (m.type === 'ack') w.resolve(m); else w.reject(new ApiError(0, m.code || 'error', m.message || '出错了'));
        } else if (m.type === 'error' && m.code && m.code !== 'bad_message') {
          console.warn('服务端错误', m);
        }
        return;
      }
      default: return;   // command(restart) 等：手机忽略
    }
  },
};

document.addEventListener('visibilitychange', () => {
  if (document.visibilityState !== 'visible') return;
  if (S.conn === 'open') { WS.ping(); WS.raw({ type: 'sync' }); }   // iOS 后台冻结后回来：校一遍全量
  else if (S.conn === 'retrying' || S.conn === 'connecting') WS.now();
});
window.addEventListener('online', () => { if (S.conn === 'retrying') WS.now(); });
window.addEventListener('pageshow', (e) => { if (e.persisted && S.conn !== 'open') WS.now(); });

function setName(v) {
  v = cleanName(v);
  if (!v || v === S.name) { changed(); return; }
  S.name = v; S.nameSet = true; LS.set('name', v);
  if (S.conn === 'open') WS.send({ type: 'set_name', name: v }).catch(() => {});
  changed();
}

/* ============================================================ 播放控制 */
let nextBusy = false;
async function cmdNext() {
  const cur = snap().current;
  // 连点保护：上一次切歌还没回，或歌刚换过不到 1.5 秒（第二下多半是连点，不是想再切一首）
  if (nextBusy || Date.now() - S.curChangedAt < 1500) { toast('刚换过歌了'); return; }
  nextBusy = true;
  try {
    const r = await WS.send({ type: 'cmd', cmd: 'next', qid: cur ? cur.qid : null });   // 总是带上自己看到的当前 qid
    if (r.result === 'finished') toast('唱完了，队列空了');
  } catch (e) {
    toast(e.code === 'stale_qid' ? '刚刚已经换过歌了，没再切' : e.code === 'queue_empty' ? '队列是空的，先点歌' : e.message, { err: e.code !== 'stale_qid' });
  } finally { nextBusy = false; }
}
/** 暂停 / 继续：协议里的房间设置 paused（电视端已按它暂停播放，菜单键也是写它） */
function cmdPause() {
  const st = snap().settings || {};
  return setSetting('paused', !st.paused);
}
async function cmdRestart() {
  try { await WS.send({ type: 'cmd', cmd: 'restart' }); toast('从头再唱'); }
  catch (e) { toast(e.code === 'no_current' ? '现在没有在唱的歌' : e.message, { err: true }); }
}
const LYRIC_MODE = { lrc: '有逐行歌词', burned: '歌词烧在画面里', none: '没有歌词' };
/** 改一首歌叠不叠歌词（null = 恢复按片源默认）。队列里有这首的房间会广播 song_updated，界面跟着变 */
function setOverlay(id, val) {
  return once('ov:' + id, async () => {
    try {
      const r = await api('PUT', `/api/songs/${id}/lyrics-overlay`, { overlay: val });
      const eff = r && r.effective;
      toast(val == null ? `已恢复按片源默认（现在${eff ? '叠' : '不叠'}歌词）` : val && !eff ? '这首没有逐行歌词，叠不出来' : val ? '这首改成叠歌词了' : '这首改成不叠歌词了', { err: !!val && !eff });
      window.dispatchEvent(new CustomEvent('ktv:songupd', { detail: id }));
      return r;
    } catch (e) { toast(errText(e), { err: true }); return null; }
  });
}
async function setSetting(key, value) {
  try { await WS.send({ type: 'set', key, value }); }
  catch (e) { toast(e.message, { err: true }); }
}

/* ============================================================ 点歌 */
function remember(song) {
  const hist = LS.get('hist', []).filter((x) => x && x.id !== song.id);
  const old = LS.get('hist', []).find((x) => x && x.id === song.id);
  hist.unshift({ id: song.id, title: song.title, artist: song.artist || '', n: ((old && old.n) || 0) + 1, at: Date.now() });
  LS.set('hist', hist.slice(0, 200));
}
/** 只知道 song_id 时点歌：先读歌名（提示里要用），读不到就用 fallback */
async function songById(id, fallback) {
  try { const d = await api('GET', `/api/songs/${id}`); return { id, title: d.title, artist: d.artist || '' }; }
  catch (e) { return { id, title: fallback || '这首歌', artist: '' }; }
}
/** 批量场景用：不弹确认、不弹提示。返回 'ok' | 'reserved' | 'queued'（已在队列里）| 错误说明 */
async function enqueueQuiet(id) {
  try {
    const r = await api('POST', `/api/rooms/${ROOM}/queue`, { song_id: id, name: S.name, client_id: S.cid, allow_duplicate: false });
    return r && r.reserved ? 'reserved' : 'ok';
  } catch (e) { return e.code === 'already_queued' ? 'queued' : errText(e); }
}
async function enqueueById(id, fallback) { return enqueue(await songById(id, fallback)); }
function enqueue(song) { return once('enq:' + song.id, () => enqueueRaw(song, false)); }
async function enqueueRaw(song, dup) {
  try {
    const r = await api('POST', `/api/rooms/${ROOM}/queue`, { song_id: song.id, name: S.name, client_id: S.cid, allow_duplicate: !!dup });
    remember(song);
    toast(r && r.reserved ? `已预约《${song.title}》，好了就唱` : `已点《${song.title}》`, { action: r && r.reserved ? null : ['看队列', () => go('#/queue')] });
    return r;
  } catch (e) {
    if (e.code === 'already_queued') {
      const it = e.extra && e.extra.item;
      const where = it ? (it.state === 'current' ? '正在唱' : it.state === 'reserved' ? '在预约里' : '已在队列里') : '已经点过了';
      const ok = await confirmSheet(`《${song.title}》${where}`, '还要再点一次吗？同一首会排两次。', '再点一次');
      if (ok) return enqueueRaw(song, true);
      return null;
    }
    toast(e.code === 'song_failed' ? '这首处理失败了，不能点；可以去“找歌”重新找来' : e.code === 'song_not_found' ? '这首已经从曲库删掉了' : e.message, { err: true });
    return null;
  }
}

/* ============================================================ 提示条与弹层 */
let snackEl = null, snackT = null, undoEl = null;
/** 底部深色提示条（画板 .snack）。action: [文字, 回调] */
function toast(text, opt) {
  opt = opt || {};
  clearTimeout(snackT);
  if (snackEl) snackEl.remove();
  const el = h('div.snack' + (opt.err ? '.err' : ''), { role: 'status' }, h('span', text));
  if (opt.action) el.append(btn('b', opt.action[0], () => { hideToast(); opt.action[1](); }, { style: 'flex:none' }));
  snackEl = el;
  app.append(el);
  snackT = setTimeout(hideToast, opt.ms || (opt.action ? 6000 : 3200));
}
function hideToast() { clearTimeout(snackT); if (snackEl) snackEl.remove(); snackEl = null; }

let maskEl = null;
function sheet(build) {
  closeSheet();
  const box = h('div.sh', { role: 'dialog', 'aria-modal': 'true' });
  const mask = h('div.mask', box);
  mask.addEventListener('click', (e) => { if (e.target === mask) closeSheet(); });
  maskEl = mask;
  app.append(mask);
  build(box);
  return box;
}
function closeSheet() {
  if (maskEl) { const m = maskEl; maskEl = null; m.remove(); if (m._onclose) m._onclose(); }
}
function confirmSheet(title, text, okText, danger) {
  return new Promise((resolve) => {
    let done = false;
    const fin = (v) => { if (!done) { done = true; closeSheet(); resolve(v); } };
    sheet((box) => {
      append(box, [
        h('h3', title), text ? h('p.tip2', { style: 'margin:0 20px 16px' }, text) : null,
        btn('bigb', okText || '确定', () => fin(true), danger ? { style: 'background:#B3261E' } : null),
        btn('bigb.gh', '算了', () => fin(false), { style: 'margin-top:10px' }),
      ]);
      maskEl._onclose = () => fin(false);
    });
  });
}

/* ============================================================ 路由与页面骨架 */
let curKey = '';
// 页内跳转记深度在 history.state 里；“‹ 返回”只在确有页内历史时后退，否则（书签直达、iOS 回收后重载）替换成上一级
function go(hash) {
  if (location.hash === hash) { render(); return; }
  const d = (history.state && history.state.ktv) || 0;
  history.pushState({ ktv: d + 1 }, '', hash);
  render();
}
function back(fallback) { if (history.state && history.state.ktv > 0) history.back(); else location.replace(fallback); }
function parseHash() {
  const raw = location.hash.replace(/^#\/?/, '');
  const i = raw.indexOf('?');
  const path = i < 0 ? raw : raw.slice(0, i);
  const params = new URLSearchParams(i < 0 ? '' : raw.slice(i + 1));
  const parts = path.split('/').filter(Boolean).map((x) => { try { return decodeURIComponent(x); } catch (e) { return x; } });
  return { parts, params };
}
const VIEWS = {};
function render() {
  const { parts, params } = parseHash();
  let name = parts[0] || '';
  if (MIC_ONLY && name !== 'calib') name = 'mic';
  if (!name) name = LS.get('onboarded', false) ? 'pick' : 'welcome';
  if (!VIEWS[name]) name = 'pick';
  const key = location.hash;
  for (const f of leaves) { try { f(); } catch (e) { console.error(e); } }
  lives = []; leaves = [];
  closeSheet();
  const v = VIEWS[name];
  const cfg = v.cfg || {};
  app.className = 'p' + (cfg.hb ? ' hb' : '') + (cfg.dark ? ' micp dk' : '');
  document.querySelector('meta[name=theme-color]').setAttribute('content', cfg.dark ? '#0B1220' : '#EEF2F6');
  document.documentElement.style.background = document.body.style.background = cfg.dark ? '#0B1220' : '';   // 回弹、宽屏两侧不露浅色
  app.textContent = '';
  app.style.removeProperty('--dockh');
  const scrollKey = 'scroll:' + key;
  v.build(app, parts.slice(1), params);
  if (cfg.dark) {
    const toggle = document.createElement('button');
    toggle.id = 'micTheme';
    let light = LS.get('lightTheme', false);
    function paint() {
      app.classList.toggle('light', light);
      toggle.textContent = light ? '深色' : '浅色';
      toggle.setAttribute('aria-label', '切换到' + toggle.textContent + '主题');
      const bg = light ? '#dde5ee' : '#0b1220';
      document.documentElement.style.background = document.body.style.background = bg;
      document.querySelector('meta[name=theme-color]').content = bg;
    }
    toggle.onclick = () => { light = !light; LS.set('lightTheme', light); paint(); };
    app.querySelector('.hd').append(toggle);
    paint();
  }
  app.append(h('div.pad'));
  if (cfg.dock) app.append(cfg.dock === 'mic' ? micDock() : songDock());
  if (cfg.tab) app.append(tabBar(cfg.tab));
  if (snackEl) app.append(snackEl);
  if (curKey !== key) window.scrollTo(0, 0);
  curKey = key;
  void scrollKey;
}
window.addEventListener('hashchange', render);

/** 页头：左标题（可带返回），右边默认是电视在线状态；下面挂连接状态条 */
function header(title, opt) {
  opt = opt || {};
  const b = h('b', opt.back ? '‹ ' + title : title);
  if (opt.back) tap(b, () => back(opt.back));
  const right = opt.right || tvStatus();
  return [h('div.hd', b, right), connBar()];
}
function tvStatus() {
  const el = h('span');
  live(() => {
    el.className = '';
    if (S.conn !== 'open') { el.textContent = S.conn === 'replaced' ? '已在别处打开' : '正在连接…'; return; }
    const tv = snap().presence.tv;
    el.textContent = tv ? '客厅电视 · 已连接' : '客厅电视 · 没开';
    if (!tv) el.className = 'offt';
  });
  return el;
}
function procLink() {
  const el = btn('span', '', () => go('#/jobs'));
  live(() => {
    const st = S.stats;
    const n = st ? (st.processing || 0) + (st.pending || 0) : 0;
    el.textContent = st && st.failed && !n ? `失败 ${st.failed} ›` : `处理中 ${n} ›`;
  });
  return el;
}
function connBar() {
  const el = h('div.warnbar', { style: 'display:none' });
  live(() => {
    if (S.conn === 'open' || (S.conn === 'connecting' && S.fails === 0)) { el.style.display = 'none'; return; }
    el.style.display = '';
    if (S.conn === 'replaced') fill(el, h('span', '这台手机在别的标签页里打开了点歌页，这页先停下'), btn('b', '在这里继续', () => WS.now()));
    else if (S.conn === 'bad') fill(el, h('span', '连接参数不对' + (S.connReason ? '：' + S.connReason : '')), btn('b', '重试', () => WS.now()));
    else fill(el, h('span', S.fails > 2 ? `连不上服务器，已试 ${S.fails} 次，还在重试…` : '连接断了，正在重连…'), btn('b', '再试一次', () => WS.now()));
  });
  return el;
}
function tabBar(on) {
  const it = (key, icon, label, hash) => {
    const el = btn(key === on ? 'on' : '', '', () => { if (location.hash !== hash) go(hash); });
    el.className = key === on ? 'on' : '';
    append(el, [h('b', icon), label]);
    return el;
  };
  return h('div.tbar', { role: 'navigation' }, it('pick', '♪', '点歌', '#/pick'), it('queue', '≡', '已点', '#/queue'), it('settings', '⚙', '设置', '#/settings'));
}
/** dock 的实际高度写进 --dockh：列表底部留白、提示条位置都跟着它走 */
function trackDock(el) {
  const set = () => { if (el.isConnected) app.style.setProperty('--dockh', el.offsetHeight + 'px'); };
  const hasRO = typeof ResizeObserver === 'function';
  if (hasRO) {
    const ro = new ResizeObserver(set); ro.observe(el);
    onLeave(() => ro.disconnect());
  }
  setTimeout(set, 0);
  // 没有 ResizeObserver（旧 iOS）：dock 每次重新渲染、音量面板开合后都要自己重新量
  return hasRO ? () => {} : () => setTimeout(set, 0);
}
/** 点歌页底部的遥控栏（设计稿 v5）：第一行 正在唱 / 已点 N / 当麦；第二行 暂停、切歌、重唱、伴唱/原唱、音量。
    全部走协议里已有的消息：set paused / cmd next / cmd restart / set vocal / set music_volume（电视端早已处理，见 docs/m2-protocol.md 3.5）。 */
function songDock() {
  const sm = h('small'), b = h('b');
  const txt = tap(h('div', sm, b), () => go('#/queue'));
  const cnt = btn('k', '', () => go('#/queue'));
  const start = btn('k.mic', '开始唱', () => cmdNext());
  const key = (fn, label) => {
    const ic = h('i'), lab = h('em', label);
    return { ic, lab, el: tap(h('span', { 'aria-label': label }, ic, lab), fn) };
  };
  const kPause = key(cmdPause, '暂停'), kNext = key(cmdNext, '切歌'), kRedo = key(cmdRestart, '重唱');
  const kVocal = key(() => setSetting('vocal', (snap().settings || {}).vocal === 'original' ? 'accomp' : 'original'), '伴唱');
  const kVol = key(() => { S.volOpen = !S.volOpen; changed(); }, '音量');
  fill(kNext.ic, svg(ICO.next, null, true)); fill(kRedo.ic, svg(ICO.redo)); fill(kVol.ic, svg(ICO.vol));
  const vol = h('div');
  const el = h('div.dock', vol,
    h('div.r1', txt, cnt, start, btn('k.mic', '当麦', () => go('#/mic'))),
    h('div.r2', kPause.el, kNext.el, kRedo.el, kVocal.el, kVol.el));
  const remeasure = trackDock(el);
  live(() => {
    const s = snap(), st = s.settings || {}, cur = s.current, off = S.conn !== 'open';
    if (cur) {
      sm.textContent = '正在唱'; b.textContent = songLine(cur.title, cur.artist);
      cnt.textContent = `已点 ${1 + s.queue.length + s.reserved.length}`; cnt.style.display = ''; start.style.display = 'none';
    } else {
      sm.textContent = '待机中';
      b.textContent = s.queue.length ? `接下来 ${s.queue.length} 首` : (s.reserved.length ? `${s.reserved.length} 首在等处理好` : '还没点歌');
      cnt.style.display = 'none'; start.style.display = s.queue.length ? '' : 'none';
    }
    start.classList.toggle('dis', off);
    const paused = !!st.paused;
    fill(kPause.ic, svg(paused ? ICO.play : ICO.pause, null, paused)); kPause.lab.textContent = paused ? '继续' : '暂停';
    kPause.el.classList.toggle('on', paused);
    const orig = st.vocal === 'original';
    kVocal.ic.textContent = orig ? '原' : '伴'; kVocal.lab.textContent = orig ? '原唱' : '伴唱'; kVocal.el.classList.add('on');
    kVol.el.classList.toggle('on', !!S.volOpen);
    for (const k of [kPause, kNext, kRedo]) k.el.classList.toggle('dis', !cur || off);   // 没歌在放：暂停、切歌、重唱置灰
    for (const k of [kVocal, kVol]) k.el.classList.toggle('dis', off);
    if (S.volOpen && !vol.firstChild) vol.append(sliderCard('伴奏音量', 'music_volume', (v) => String(v), 0, 100));
    if (!S.volOpen && vol.firstChild) vol.textContent = '';
    remeasure();
  });
  return el;
}
/** 队列页底部的“麦克风”条（画板 P2） */
function micDock() {
  const b = h('b');
  live(() => { b.textContent = (snap().presence.mics || []).some((m) => m && m.id === S.cid) ? '已开启' : '未开启'; });
  const el = h('div.dock', h('div.r1', { style: 'grid-template-columns:1fr auto' }, h('div', h('small', '麦克风'), b), btn('k.mic', '当麦', () => go('#/mic'))));
  trackDock(el);
  return el;
}

/* ============================================================ 歌曲行（画板 .it） */
/** 来源标：网盘写盘名；在线链接分不出 B站 / YouTube 时写“在线”（Song 里没有站点信息） */
const SITE_NAME = { bilibili: 'B站', youtube: 'YouTube' };
/** 链接的域名（去掉 www.）；/api/songs 的原始行没有 source_site，处理中页靠它 */
function hostOf(u) { try { return u ? new URL(u).hostname.replace(/^www\./, '') : ''; } catch (e) { return ''; } }
function srcName(s) {
  // 在线来源看服务端给的 source_site（bilibili / youtube / 其它域名）；旧数据没有这个字段时再从链接猜
  const u = String(s.source_url || '');
  const site = s.source_site ? (Object.prototype.hasOwnProperty.call(SITE_NAME, s.source_site) ? SITE_NAME[s.source_site] : String(s.source_site))
    : /bilibili|b23\.tv|bili2233/.test(u) ? 'B站' : /youtu/.test(u) ? 'YouTube' : hostOf(u) || '在线';
  switch (s.source_kind) {
    case 'netdisk': return s.source_disk || '网盘';
    case 'inbox': return '收件箱';
    case 'maidong': return '官方曲库';
    case 'url': return site;
    case 'chart': return s.source_site || u ? '榜单·' + site : '榜单';
    default: return '';
  }
}
function lyricTag(s) {
  return s.has_lyrics ? h('span.tg.lrc', '有歌词') : s.has_video ? h('span.tg.mv', 'MV字幕') : h('span.tg.none', '无歌词');
}
function songTags(s) {
  const src = srcName(s);
  const out = src ? [h('span.tg.src', src)] : [];
  if (s.status === 'ready' || s.ready) {
    out.push(lyricTag(s));
    if (s.needs_review) out.push(h('span.tg.rv', '待校对'));
  } else if (s.status === 'failed') out.push(h('span.tg.bad', '处理失败'));
  else out.push(h('span.tg.none', busyText(s)));
  return out;
}
function busyText(s) {
  if (!s.stage && !s.progress) return '排队处理中';
  const st = STAGE_NAME[s.stage] ? STAGE_NAME[s.stage] + '中' : '处理中';
  return s.progress != null ? `${st} ${pct(s.progress * 100)}%` : st;
}
function bar(frac) { return h('div.bar', h('i', { style: `width:${pct((frac || 0) * 100)}%` })); }
/** 点歌按钮：已点 / 点歌 / 好了就唱 / 失败 */
function pickBtn(song, qm) {
  const it = qm.get(song.id);
  if (it) return btn('btn.off', it.state === 'reserved' ? '已预约' : '已点', () => enqueue(song));
  if (song.status === 'failed') return btn('btn.off.dis', '失败');
  if (song.status && song.status !== 'ready') return btn('btn.gh', '好了就唱', () => enqueue(song));
  return btn('btn', '点歌', () => enqueue(song));
}
/* ============================================================ 麦动官方曲库（maidong） */
/** 歌名后面的括号标注里，这些只是版本/画质噪声，不显示；HD / 高清类单独变成小标签。
 *  (DJ版)(对唱版)(广场舞)(Remix) 这类是真的不同版本，保留。
 *  规则和电视端 TitleFormat.kt 一致，两端用例相同（scripts/test_title_format.js、TitleFormatTest）。 */
/* MD_TITLE_BEGIN */
const MD_NOISE = new Set(['HD', 'B', '高质版', '专业版', '授权版', '高清', '高清版', '标清', '超清']);
const MD_HD = new Set(['HD', '高清', '高清版', '超清']);
function mdSplit(name) {
  const raw = String(name || '').trim();
  let t = raw, hd = false;
  for (;;) {
    const m = /\s*[（(]([^()（）]*)[)）]\s*$/.exec(t);
    const tag = m ? m[1].trim().toUpperCase() : '';
    if (!m || !MD_NOISE.has(tag)) break;
    if (MD_HD.has(tag)) hd = true;
    t = t.slice(0, m.index);
  }
  t = t.trim();
  return t ? { title: t, hd } : { title: raw, hd: false };   // 去完是空的（歌名只有 "(HD)"）：保留原文，不画标签
}
/* MD_TITLE_END */
const hdTag = () => h('span.tg.hd', 'HD');
let mdCache = null;
/** 曲库就绪才用；status 读不到、available=false 都当没有（退回旧数据）。结果缓存 60 秒 */
function mdAvailable() {
  if (!mdCache || Date.now() - mdCache.at > 60000) {
    mdCache = { at: Date.now(), p: api('GET', '/api/maidong/status').then((d) => !!(d && d.available)).catch(() => false) };
  }
  return mdCache.p;
}
/** 异步分支：页面切走后不再往里面登记 live / every */
function whenAlive(promise, fn) { const mine = lives; promise.then((v) => { if (lives === mine) fn(v); }); }
S.mdOrder = new Map();   // musicno -> 本地 song_id（这次打开页面期间点过的）
S.mdLocal = new Map();   // 本地 song_id -> 状态（'ready' | 'processing' | …；null = 歌已不存在）；最后一次读到的
const mdPoll = new Map(); // 本地 song_id -> 上次去读的时间，避免重绘一次读一次
/* MD_BTN_BEGIN */
/** 曲库歌按钮状态，只看当前队列和本地歌状态，不记“点过”：
 *  order 没点过 / 歌被删 / 处理失败；reserved 预约中；preparing 本地还在准备；queued 已排进队列；ready 本地已备好（不在队列）。 */
function mdBtnState(sid, qm, st) {
  if (sid == null) return 'order';
  const q = qm.get(sid);
  if (q) return q.state === 'reserved' ? 'reserved' : (q.status && q.status !== 'ready' ? 'preparing' : 'queued');
  if (st === null || st === 'failed') return 'order';
  return st === 'ready' ? 'ready' : 'preparing';
}
/* MD_BTN_END */
/** 读一下本地歌现在的状态（不在队列里的才需要）；5 秒内不重复读 */
function mdRefreshLocal(sid) {
  const last = mdPoll.get(sid) || 0;
  if (Date.now() - last < 5000) return;
  mdPoll.set(sid, Date.now());
  api('GET', '/api/songs/' + sid).then((d) => { S.mdLocal.set(sid, d.status || 'processing'); changed(); })
    .catch((e) => { if (e.status === 404) { S.mdLocal.set(sid, null); changed(); } });
}
/** 点曲库里的歌：服务端建歌并在后台取片，再用现成的“预约”把它放进队列，好了自动唱 */
function mdOrder(m) {
  return once('md:' + m.musicno, async () => {
    const { title } = mdSplit(m.name);
    try {
      const r = await api('POST', '/api/maidong/order/' + encodeURIComponent(m.musicno), undefined, { timeout: 30000 });
      S.mdOrder.set(m.musicno, r.song_id); S.mdLocal.delete(r.song_id); mdPoll.delete(r.song_id); changed();
      await enqueueRaw({ id: r.song_id, title, artist: m.singer || '' }, false);
    } catch (e) { toast(errText(e), { err: true }); }
  });
}
function mdRow(m, qm, opt) {
  opt = opt || {};
  const { title, hd } = mdSplit(m.name), sid = S.mdOrder.get(m.musicno);
  const info = h('div', h('b', title, hd ? hdTag() : null), h('small', m.singer || '未知歌手'));
  const st = sid != null ? S.mdLocal.get(sid) : undefined, kind = mdBtnState(sid, qm, st);
  if (sid != null && !qm.has(sid) && st !== null && st !== 'ready' && st !== 'failed') mdRefreshLocal(sid);   // 不在队列：读本地歌状态，好了/删了/失败了按钮跟着变
  if (kind === 'order' && sid != null) S.mdOrder.delete(m.musicno);   // 歌已不在了，忘掉这次点歌
  let b;
  if (kind === 'reserved') b = btn('btn.off', '已预约', () => toast(`《${title}》已预约，好了就唱`));
  else if (kind === 'queued') b = btn('btn.off', '已点', () => toast(`《${title}》已经在队列里`));
  else if (kind === 'preparing') b = btn('btn.off', '准备中', () => toast(`《${title}》正在准备，好了就唱`));
  else if (kind === 'ready') b = btn('btn', '已备好', () => enqueue({ id: sid, title, artist: m.singer || '' }));
  else b = btn('btn', '点歌', () => mdOrder(m));
  if (isBusy('md:' + m.musicno) || (kind === 'ready' && isBusy('enq:' + sid))) b.classList.add('dis');
  return h('div.it' + (opt.rank ? '.rk' : ''), opt.rank ? h('span.rn' + (opt.rank <= 3 ? '.t3' : ''), String(opt.rank)) : null, info, b);
}
/** 一页一页往下列的曲库歌曲列表。url(offset) 给出请求地址；返回 {set, draw}，draw 挂到 live 上 */
function mdList(list, more, url, opt) {
  const size = 50;
  let items = null, err = '', loading = false, seq = 0, u = url, done = false;
  const load = (reset) => {
    if (loading && !reset) return;
    const my = ++seq; loading = true;
    api('GET', u + (u.includes('?') ? '&' : '?') + qs({ offset: reset ? 0 : items.length, limit: size })).then((d) => {
      if (my !== seq) return;
      items = reset ? d : items.concat(d); done = d.length < size; err = ''; loading = false; changed();
    }).catch((e) => { if (my === seq) { err = e.message; loading = false; if (!items) items = []; changed(); } });
  };
  const draw = () => {
    if (items == null) { fill(list, h('p.empty', '正在读…')); fill(more); return; }
    if (err && !items.length) { fill(list, h('p.empty', err)); fill(more); return; }
    if (!items.length) { fill(list, h('p.empty', opt.empty || '没有歌')); fill(more); return; }
    const qm = queuedMap();
    fill(list, items.map((m, i) => mdRow(m, qm, opt.rank ? { rank: i + 1 } : null)));
    fill(more, done ? null : btn('bigb.gh', loading ? '正在读…' : `再列 ${size} 首`, () => load(false), { style: 'margin-top:12px' }));
  };
  return { draw, set(nu) { u = nu; items = null; err = ''; done = false; load(true); changed(); }, start() { load(true); } };
}
function songRow(song, qm, opt) {
  opt = opt || {};
  const busy = song.status && song.status !== 'ready' && song.status !== 'failed';
  const sp = mdSplit(song.title);
  const info = h('div', h('b', sp.title, sp.hd ? hdTag() : null), h('small', opt.sub || song.artist || '未知歌手'), h('div', songTags(song)), busy ? bar(song.progress) : null);
  tap(info, () => songSheet(song.id));
  return h('div.it' + (opt.rank ? '.rk' : ''), opt.rank ? h('span.rn' + (opt.rank <= 3 ? '.t3' : ''), String(opt.rank)) : null, info, pickBtn(song, qm));
}
function listInto(el, songs, opt) {
  const qm = queuedMap();
  fill(el, songs.map((s) => songRow(s, qm, opt && opt(s))));
}

/* ============================================================ P1 点歌首页 */
VIEWS.pick = {
  cfg: { tab: 'pick', dock: 'song', hb: true },
  build(root) {
    const input = h('input.srch', { type: 'search', placeholder: '搜歌名、歌手，或拼音首字母 zjl', value: S.pickQ, enterkeyhint: 'search', autocomplete: 'off', autocapitalize: 'off', spellcheck: 'false', 'aria-label': '搜歌' });
    const home = h('div'), found = h('div');
    const recentList = h('div.list');
    // 六个入口磁贴（设计稿 v5）：3×2。“歌名”进全部曲库并把焦点放进搜索框（拼音首字母也能搜）
    const tile = (icon, name, fn) => tap(h('div.ent', svg(ICO[icon], 'ic'), h('span', name)), fn);
    const ents = h('div.ents',
      tile('mic', '歌星', () => go('#/artists')), tile('note', '歌名', () => go('#/lib?focus=1')), tile('chart', '排行榜', () => go('#/chart')),
      tile('fresh', '新歌', () => go('#/new')), tile('lib', '全部曲库', () => go('#/lib')), tile('find', '找歌', () => go('#/find')));
    append(root, header('点歌'), input, found, home);
    append(home, ents, h('h5', { style: 'margin-top:12px' }, '最近入库'), recentList);

    let recent = null;
    live(() => {
      if (!recent) fill(recentList, h('p.empty', '正在读曲库…'));
      else if (!recent.length) fill(recentList, h('p.empty', '曲库里还没有备好的歌。去“找歌”从网盘或 B站 找几首。'));
      else listInto(recentList, recent);
    });
    const loadRecent = () => api('GET', '/api/library/search?' + qs({ status: 'ready', limit: 10 })).then((d) => { recent = d.items; changed(); }).catch((e) => { if (!recent) fill(recentList, h('p.empty', '读不到曲库：' + e.message)); });
    loadRecent(); refreshStats();
    every(20000, loadRecent);

    // 搜索：停顿 250ms 再查；只认最后一次请求的结果
    // 搜索结果分两段：先是本地已备好的，再是麦动官方曲库（曲库不可用时只有第一段，和以前一样）
    let seq = 0, timer = null, results = null, total = 0, err = '';
    let mdOn = null, md = null, mdErr = '', mdDone = true, mdLoading = false;   // mdOn：null 还不知道，true/false 曲库可不可用
    const MDN = 30;
    const mdLoad = (q, my, more) => api('GET', '/api/maidong/songs?' + qs({ q, offset: more ? md.length : 0, limit: MDN })).then((d) => {
      if (my !== seq) return;
      md = more ? md.concat(d) : d; mdDone = d.length < MDN; mdErr = ''; mdLoading = false; changed();
    }).catch((e) => { if (my === seq) { mdErr = e.message; mdLoading = false; if (!md) md = []; changed(); } });
    const run = () => {
      const q = input.value.trim();
      S.pickQ = input.value;
      home.style.display = q ? 'none' : '';
      if (!q) { ++seq; results = null; md = null; fill(found); return; }   // 清空也作废在途请求，免得旧结果回来写进 results
      const my = ++seq; md = null; mdErr = ''; mdDone = true;
      api('GET', '/api/library/search?' + qs({ q, status: 'all', limit: 50 })).then((d) => {
        if (my !== seq) return;
        results = d.items; total = d.total; err = ''; changed();
      }).catch((e) => { if (my === seq) { err = e.message; results = []; changed(); } });
      mdAvailable().then((ok) => { if (my !== seq) return; mdOn = ok; if (ok) mdLoad(q, my, false); else changed(); });
    };
    live(() => {
      if (!input.value.trim()) return;
      if (results == null) { fill(found, h('p.empty', '正在搜…')); return; }
      const list = h('div.list');
      if (!mdOn) {   // 没有曲库（或还不知道）：原来的样子
        fill(found, h('h5', err ? '搜索出错' : `找到 ${total} 首` + (total > results.length ? `，先列出前 ${results.length} 首` : '')), list);
        if (err) fill(list, h('p.empty', err));
        else if (!results.length) fill(list, h('p.empty', '曲库里没有。'), btn('bigb.gh', '去 B站 / YouTube 找', () => go('#/find/online?' + qs({ q: input.value.trim() }))));
        else listInto(list, results);
        return;
      }
      const parts = [];
      if (err) parts.push(h('h5', '搜索出错'), h('div.list', h('p.empty', err)));
      else if (results.length) { listInto(list, results); parts.push(h('h5', `已备好 ${total} 首` + (total > results.length ? `，先列出前 ${results.length} 首` : '')), list); }
      if (md == null) parts.push(h('h5', '官方曲库'), h('p.empty', '正在搜曲库…'));
      else if (mdErr && !md.length) parts.push(h('h5', '官方曲库'), h('p.empty', '曲库搜索出错：' + mdErr));
      else if (md.length) {
        const qm = queuedMap();
        parts.push(h('h5', '官方曲库' + (mdDone ? ` · ${md.length} 首` : '')), h('div.list', md.map((m) => mdRow(m, qm))));
        if (!mdDone) parts.push(btn('bigb.gh', mdLoading ? '正在读…' : '再列 30 首', () => { if (mdLoading) return; mdLoading = true; changed(); mdLoad(input.value.trim(), seq, true); }, { style: 'margin-top:12px' }));
      } else if (!results.length && !err) {
        parts.push(h('p.empty', '本地和官方曲库里都没有。'), btn('bigb.gh', '去 B站 / YouTube 找', () => go('#/find/online?' + qs({ q: input.value.trim() }))));
      }
      fill(found, parts);
    });
    input.addEventListener('input', () => { clearTimeout(timer); timer = setTimeout(run, 250); });
    input.addEventListener('keydown', (e) => { if (e.key === 'Enter') { clearTimeout(timer); run(); input.blur(); } });
    if (S.pickQ.trim()) run(); else home.style.display = '';
  },
};

/* ============================================================ 全部曲库 / 新歌 / 某位歌手：分页列表 */
/** spec(params) → { title, back, status, days, artist, note, search } */
function libraryView(spec) {
  return {
    cfg: { tab: 'pick', dock: 'song', hb: true },
    build(root, args, params) {
      const o = spec(params);
      const input = o.search ? h('input.srch', { type: 'search', placeholder: '在曲库里搜（歌名、歌手、拼音首字母）', enterkeyhint: 'search', autocomplete: 'off', 'aria-label': '搜歌' }) : null;
      const head = h('h5'), list = h('div.list'), more = h('div');
      append(root, header(o.title, { back: o.back || '#/pick' }), input, head, list, more);
      let items = [], total = 0, q = '', seq = 0, loading = false, err = '';
      const load = (reset) => {
        if (loading && !reset) return;
        const my = ++seq; loading = true;
        // artist 为 null 时不带参数；为空串（“未知歌手”）时必须显式带 artist=，服务端据此只给歌手为空的歌
        const aq = o.artist == null ? '' : '&artist=' + encodeURIComponent(o.artist);
        api('GET', '/api/library/search?' + qs({ q, status: o.status, days: o.days, limit: 50, offset: reset ? 0 : items.length }) + aq).then((d) => {
          if (my !== seq) return;
          items = reset ? d.items : items.concat(d.items); total = d.total; err = ''; loading = false; changed();
        }).catch((e) => { if (my === seq) { err = e.message; loading = false; changed(); } });
      };
      live(() => {
        head.textContent = err ? '出错了' : (o.note ? o.note + ' · ' : '') + `共 ${total} 首`;
        if (err && !items.length) fill(list, h('p.empty', err));
        else if (!items.length) fill(list, h('p.empty', loading ? '正在读…' : (o.empty || '没有歌')));
        else listInto(list, items);
        fill(more, items.length < total ? btn('bigb.gh', loading ? '正在读…' : `再列 ${Math.min(50, total - items.length)} 首`, () => load(false), { style: 'margin-top:12px' }) : null);
      });
      if (input) {
        let t = null;
        input.addEventListener('input', () => { clearTimeout(t); t = setTimeout(() => { q = input.value.trim(); load(true); }, 250); });
      }
      load(true);
      if (input && params.get('focus')) input.focus();   // 从“歌名”磁贴进来：直接弹出键盘
    },
  };
}
VIEWS.lib = libraryView(() => ({ title: '全部曲库', status: 'ready', note: '已备好', search: true }));
VIEWS.new = libraryView(() => {
  const days = (S.stats && S.stats.new && S.stats.new.days) || 7;
  return { title: '新歌', status: 'ready', days, note: `近 ${days} 天入库、已备好，新的在前`, empty: `近 ${days} 天没有新入库的歌。` };
});
VIEWS.artist = libraryView((params) => ({ title: params.get('name') || '歌手', back: '#/artists', status: 'ready',
  artist: params.has('a') ? params.get('a') : (params.get('name') || null), note: '这位歌手的歌' }));

/* ============================================================ 歌星：按歌手找 */
VIEWS.artists = {
  cfg: { tab: 'pick', dock: 'song', hb: true },
  build(root) {
    const input = h('input.srch', { type: 'search', placeholder: '搜歌手名，或拼音首字母 zjl', enterkeyhint: 'search', autocomplete: 'off', autocapitalize: 'off', spellcheck: 'false', 'aria-label': '搜歌手' });
    const head = h('h5'), list = h('div.list.g8'), more = h('div');
    append(root, header('歌星', { back: '#/pick' }), input, head, list, more);
    // 麦动曲库可用就列曲库里的歌星（带头像），否则是原来“已备好的歌里有哪些歌手”
    fill(list, h('p.empty', '正在读…'));
    whenAlive(mdAvailable(), (ok) => (ok ? mdSingersBody : oldArtistsBody)(input, head, list, more));
  },
};
/** 头像：有图用图，没图（或图加载失败）显示名字首字 */
function avatar(name, image) {
  const el = h('div.av', Array.from(String(name || '?'))[0] || '?');
  if (image) el.append(h('img', { src: image, alt: '', loading: 'lazy', onerror: (e) => e.target.remove() }));
  return el;
}
function mdSingersBody(input, head, list, more) {
  const SIZE = 50;
  let items = null, q = '', seq = 0, loading = false, err = '', done = false;
  const load = (reset) => {
    if (loading && !reset) return;
    const my = ++seq; loading = true; if (reset) { items = null; done = false; changed(); }
    api('GET', '/api/maidong/singers?' + qs({ q, img: 100, limit: SIZE, offset: reset ? 0 : (items || []).length })).then((d) => {
      if (my !== seq) return;
      items = reset ? d : (items || []).concat(d); done = d.length < SIZE; err = ''; loading = false; changed();
    }).catch((e) => { if (my === seq) { err = e.message; loading = false; if (!items) items = []; changed(); } });
  };
  live(() => {
    head.textContent = err ? '出错了' : items ? (q ? `找到 ${items.length}${done ? '' : '+'} 位歌手` : '官方曲库的歌星') : '';
    if (items == null) { fill(list, h('p.empty', '正在读…')); fill(more); return; }
    if (err && !items.length) { fill(list, h('p.empty', err)); fill(more); return; }
    if (!items.length) { fill(list, h('p.empty', '没有这位歌手。')); fill(more); return; }
    fill(list, items.map((a) => tap(h('div.it.sg', avatar(a.name, a.image), h('div', h('b', a.name), h('small', [a.area, a.type].filter(Boolean).join(' · ') + (a.song_count != null ? ` · ${a.song_count} 首` : ''))), h('span.btn.gh', '看歌 ›')),
      () => go('#/mdsinger?' + qs({ id: a.id, name: a.name })))));
    fill(more, done ? null : btn('bigb.gh', loading ? '正在读…' : `再列 ${SIZE} 位`, () => load(false), { style: 'margin-top:12px' }));
  });
  let t = null;
  input.addEventListener('input', () => { clearTimeout(t); t = setTimeout(() => { q = input.value.trim(); load(true); }, 250); });
  load(true);
}
VIEWS.mdsinger = {
  cfg: { tab: 'pick', dock: 'song', hb: true },
  build(root, args, params) {
    const list = h('div.list'), more = h('div'), id = params.get('id') || '';
    append(root, header(params.get('name') || '歌手', { back: '#/artists' }), h('h5', '官方曲库里这位歌手的歌'), list, more);
    const L = mdList(list, more, `/api/maidong/singers/${encodeURIComponent(id)}/songs`, { empty: '曲库里没有这位歌手的歌。' });
    live(L.draw); L.start();
  },
};
function oldArtistsBody(input, head, list, more) {
  {
    let items = null, total = 0, q = '', seq = 0, loading = false, err = '';
    const load = (reset) => {
      if (loading && !reset) return;
      const my = ++seq; loading = true; if (reset) changed();
      api('GET', '/api/library/artists?' + qs({ q, limit: 200, offset: reset ? 0 : (items || []).length })).then((d) => {
        if (my !== seq) return;
        items = reset ? d.items : (items || []).concat(d.items); total = d.total; err = ''; loading = false; changed();
      }).catch((e) => { if (my === seq) { err = e.message; loading = false; if (!items) items = []; changed(); } });
    };
    live(() => {
      head.textContent = err ? '出错了' : items ? `${q ? '找到' : '已备好的歌里有'} ${total} 位歌手` : '';
      if (items == null) { fill(list, h('p.empty', '正在读…')); return; }
      if (err && !items.length) { fill(list, h('p.empty', err)); return; }
      if (!items.length) { fill(list, h('p.empty', q ? '没有这位歌手。' : '曲库里还没有备好的歌。')); return; }
      // 进歌手页用服务端给的 artist_param（“未知歌手”是空串，要原样带上 a=）
      const hrefOf = (a) => '#/artist?' + qs({ name: a.unknown ? '未知歌手' : a.name }) + '&a=' + encodeURIComponent(a.artist_param != null ? a.artist_param : a.name);
      fill(list, items.map((a) => tap(h('div.it', h('div', h('b', a.unknown ? '未知歌手' : a.name), h('small', `${a.count} 首`)), h('span.btn.gh', '看歌 ›')),
        () => go(hrefOf(a)))));
      fill(more, items.length < total ? btn('bigb.gh', loading ? '正在读…' : `再列 ${Math.min(200, total - items.length)} 位`, () => load(false), { style: 'margin-top:12px' }) : null);
    });
    let t = null;
    input.addEventListener('input', () => { clearTimeout(t); t = setTimeout(() => { q = input.value.trim(); load(true); }, 250); });
    load(true);
  }
}

/* ============================================================ 已唱 / 常唱（这台手机点过的，存本地） */
VIEWS.history = {
  cfg: { tab: 'pick', dock: 'song', hb: true },
  build(root) {
    let mode = 'recent';
    const tabs = h('div.tabs', { style: 'padding-top:0' }), list = h('div.list');
    append(root, header('已唱 / 常唱', { back: '#/pick' }), tabs, h('p.srcl', '只记这台手机点过的歌，存在手机里；换手机或清浏览器数据就没了。'), list);
    live(() => {
      fill(tabs, btn(mode === 'recent' ? 'on' : '', '最近点的', () => { mode = 'recent'; changed(); }),
        btn(mode === 'count' ? 'on' : '', '点得最多', () => { mode = 'count'; changed(); }));
      let hist = LS.get('hist', []).filter((x) => x && typeof x.id === 'number');
      if (mode === 'count') hist = hist.slice().sort((a, b) => (b.n - a.n) || (b.at - a.at));
      if (!hist.length) { fill(list, h('p.empty', '这台手机还没点过歌。')); return; }
      const qm = queuedMap();
      fill(list, hist.slice(0, 100).map((x) => songRow({ id: x.id, title: String(x.title || ''), artist: String(x.artist || ''), status: 'ready', ready: true, has_lyrics: true }, qm,
        { sub: `${x.artist ? x.artist + ' · ' : ''}点过 ${x.n} 次 · ${ago(x.at)}` })));
      for (const t of list.querySelectorAll('.tg')) t.remove();   // 本地记录没有歌词信息，不显示标签
    });
  },
};

/* ============================================================ P7 排行榜 */
VIEWS.chart = {
  cfg: { tab: 'pick', dock: 'song', hb: true },
  build(root, args) {
    const body = h('div'), wait = h('p.empty', '正在读榜单…');
    append(root, header('排行榜', { back: '#/pick', right: procLink() }), body, wait);
    // 麦动曲库可用就用它的榜，否则还是原来的网易云榜单
    whenAlive(mdAvailable(), (ok) => { wait.remove(); (ok ? mdChartBody : oldChartBody)(body, args); });
  },
};
function mdChartBody(root, args) {
  const tabs = h('div.tabs', { style: 'padding-top:0' }), src = h('p.srcl'), note = h('div'), list = h('div.list.g8'), more = h('div');
  append(root, tabs, src, note, list, more);
  let ranks = null, pid = args[0] || LS.get('mdchart', '');
  const urlOf = (id) => `/api/maidong/rank/${encodeURIComponent(id)}/songs`;
  const L = mdList(list, more, '', { rank: true, empty: '这张榜里没有歌。' });
  live(L.draw);
  api('GET', '/api/maidong/rank').then((d) => {
    ranks = d || [];
    if (!ranks.some((r) => r.id === pid)) pid = (ranks[0] || {}).id || '';
    if (pid) L.set(urlOf(pid)); else changed();
  }).catch((e) => { ranks = []; list.remove(); fill(note, h('p.empty', '读不到榜单：' + e.message)); changed(); });
  live(() => {
    fill(tabs, (ranks || []).map((r) => btn(r.id === pid ? 'on' : '', [r.image ? h('img', { src: r.image, alt: '', loading: 'lazy', onerror: (e) => e.target.remove() }) : null, r.name], () => {
      if (r.id === pid) return;
      pid = r.id; LS.set('mdchart', pid); L.set(urlOf(pid));
    })));
    const r = (ranks || []).find((x) => x.id === pid);
    src.textContent = r ? `数据来源：麦动官方曲库 · ${r.name}` : '';
  });
  refreshStats();
}
function oldChartBody(root, args) {
  {
    const tabs = h('div.tabs', { style: 'padding-top:0' }), src = h('p.srcl'), list = h('div.list.g8');
    append(root, tabs, src, list);
    let charts = null, cid = args[0] || LS.get('chart', ''), detail = null, err = '';
    const loadDetail = () => {
      if (!cid) return;
      const my = cid;
      api('GET', '/api/charts/' + encodeURIComponent(cid)).then((d) => { if (my === cid) { detail = d; err = ''; changed(); } })
        .catch((e) => { if (my === cid) { err = e.message; changed(); } });
    };
    api('GET', '/api/charts').then((d) => {
      charts = (d.charts || []).filter((c) => c.count > 0 || c.configured);
      if (!charts.some((c) => c.id === cid)) cid = (charts.find((c) => c.count > 0) || charts[0] || {}).id || '';
      changed(); loadDetail();
    }).catch((e) => { err = e.message; charts = []; changed(); });
    every(8000, loadDetail);   // 处理中的进度
    refreshStats(); every(8000, refreshStats);
    live(() => {
      fill(tabs, (charts || []).map((c) => btn(c.id === cid ? 'on' : '', c.name || `榜单 ${c.id}`, () => {
        if (c.id === cid) return;
        cid = c.id; LS.set('chart', cid); detail = null; changed(); loadDetail();
      })));
      const c = detail && detail.chart;
      if (c) {
        const parts = ['数据来源：网易云音乐公开榜单'];
        if (c.updated_at) parts.push(ago(c.updated_at) + ' 更新');
        parts.push(`共 ${detail.items.length} 首`);
        src.textContent = parts.join(' · ') + (c.error && detail.items.length ? '（最近一次刷新失败，显示的是上一份）' : '');
      } else src.textContent = '';
      if (charts == null || (cid && !detail && !err)) { fill(list, h('p.empty', '正在读榜单…')); return; }
      if (err && !detail) { fill(list, h('p.empty', '读不到榜单：' + err)); return; }
      if (!charts.length || !detail) { fill(list, h('p.empty', '服务端还没抓到任何榜单。')); return; }
      if (!detail.items.length) { fill(list, h('p.empty', c && c.error ? '这张榜还没抓成功：' + c.error : '这张榜还没抓过，等服务端下次刷新。')); return; }
      const qm = queuedMap();
      fill(list, detail.items.map((it) => chartRow(it, qm)));
    });
  }
}
function chartRow(it, qm) {
  const L = it.local || {}, title = it.title, artist = it.artist || '';
  const song = { id: L.song_id, title, artist };
  let tags = [], extra = null, b;
  if (L.state === 'ready') {
    if (it.song) tags = songTags(it.song);   // 榜单项带完整 Song：来源、有歌词 / MV字幕、待校对
    b = qm.has(L.song_id) ? btn('btn.off', '已点', () => enqueue(song)) : btn('btn', '点歌', () => enqueue(song));
  } else if (L.state === 'processing') {
    tags = it.song ? songTags({ ...it.song, status: 'processing', stage: L.stage, progress: L.progress }) : [h('span.tg.none', busyText({ status: 'processing', stage: L.stage, progress: L.progress }))];
    extra = bar(L.progress);
    b = qm.has(L.song_id) ? btn('btn.off', '已预约', () => enqueue(song)) : btn('btn.gh', '好了就唱', () => enqueue(song));
  } else {
    const f = it.find || { title, artist, query: `${title} ${artist}`.trim() };
    if (f.pending_id && f.pending_status === 'ready') {
      tags = [h('span.tg.rv', '有候选 · 待选版本')];
      b = btn('btn.gh', '选版本', () => pendingSheet(f.pending_id, f));
    } else {
      tags = [L.state === 'failed' ? h('span.tg.bad', '处理失败') : h('span.tg.out', '未入库')];
      b = btn('btn.gh', '找来', () => go('#/find/online?' + qs({ title: f.title, artist: f.artist })));
    }
  }
  const info = h('div', h('b', title), h('small', artist || '未知歌手'), h('div', tags), extra);
  if (L.song_id && L.state !== 'missing') tap(info, () => songSheet(L.song_id));
  return h('div.it.rk', h('span.rn' + (it.rank <= 3 ? '.t3' : ''), String(it.rank)), info, b);
}

/* 榜单“待确认”的候选：选一个下载，好了自动进队列 */
async function pendingSheet(pid, f) {
  const box = sheet((b) => append(b, h('h3', `选版本：${songLine(f.title, f.artist)}`), h('p.empty', '正在读候选…')));
  let item;
  try { item = ((await api('GET', '/api/pending?limit=1000')) || []).find((x) => x.id === pid); }
  catch (e) { fill(box, h('h3', '读不到候选'), h('p.empty', e.message)); return; }
  if (!item || !(item.candidates || []).length) {
    fill(box, h('h3', '没有候选了'), h('p.empty', '可能已经被别人选过。去在线搜索自己挑一个。'),
      btn('bigb', '去 B站 / YouTube 找', () => { closeSheet(); go('#/find/online?' + qs({ title: f.title, artist: f.artist })); }));
    return;
  }
  const list = h('div.list.g8');
  fill(box, h('h3', `选版本：${songLine(item.title, item.artist)}`),
    h('p.tip2', { style: 'margin:0 20px 10px' }, '榜单的歌名配视频容易配错（翻唱、现场版），挑一个对的。下载、处理好后自动进队列。'), list,
    btn('bigb.gh', '都不对，自己搜', () => { closeSheet(); go('#/find/online?' + qs({ title: item.title, artist: item.artist })); }, { style: 'margin-top:14px' }));
  item.candidates.forEach((c, i) => {
    // 一份候选单同一时间只提交一个：在途时所有“下载”都置灰（状态在 S.busy，弹层重绘也保持）
    const card = () => candCard(c, () => once('pend:' + pid, async () => {
      try {
        const r = await api('POST', `/api/pending/${pid}/confirm`, { candidate: i }, { timeout: 60000 });
        closeSheet();
        await enqueue({ id: r.song_id, title: item.title, artist: item.artist });
      } catch (e) { toast(e.message, { err: true }); }
    }), false, isBusy('pend:' + pid));
    const slot = h('div', card());
    list.append(slot);
    live(() => { if (maskEl && maskEl.contains(slot)) fill(slot, card()); });
  });
}
/** 候选卡。c.song_id 有值 = 这个链接已入库：标“已在库”，按钮直接点歌 / 预约，不再下载 */
function candCard(c, onDl, done, busy, qm) {
  const dur = c.duration ? mmss(c.duration * 1000) : '';
  const site = c.source === 'bilibili' ? 'B站' : c.source === 'youtube' ? 'YouTube' : (c.source || '在线');
  let b, lib = null;
  if (c.song_id) {
    const it = qm && qm.get(c.song_id);
    lib = h('span.tg.lrc', { style: 'margin:0 6px 0 0' }, c.song_status === 'failed' ? '已在库 · 处理失败' : '已在库');
    b = busy ? btn('btn.dis', '提交中', null) : it ? btn('btn.off', it.state === 'reserved' ? '已预约' : '已点', () => onDl(b))
      : c.song_status === 'failed' ? btn('btn.off.dis', '失败', null)
      : btn(c.song_status === 'ready' ? 'btn' : 'btn.gh', c.song_status === 'ready' ? '点歌' : '好了就唱', () => onDl(b));
  } else b = done ? btn('btn.off', '已提交', null) : busy ? btn('btn.dis', '提交中', null) : btn('btn', '下载', () => onDl(b));
  return h('div.cand', h('div.th', dur ? h('em', dur) : null), h('div', h('b', c.title || '（没有标题）'), h('div.mt', c.uploader || '')),
    h('div.go', h('span', h('span.tg.src', { style: 'margin:0 6px 0 0' }, site), lib, dur), b));
}

/* ============================================================ P2 队列 */
let undoT = null;
function showUndo(text) {
  toast(text, { action: ['撤销', undoShuffle], ms: 10000 });
  undoEl = snackEl;
  clearTimeout(undoT);
  undoT = setTimeout(() => { undoT = null; }, 10000);
}
function onQueueCause(m) {
  const c = m.cause || {};
  if (c.kind === 'shuffle' && Date.now() - S.myShuffle > 5000 && m.shuffle_undo) {
    showUndo(`${c.by || '有人'} 打乱了接下来的歌`);
  } else if (!m.shuffle_undo && undoEl && snackEl === undoEl) {
    hideToast(); clearTimeout(undoT); undoT = null;   // 撤销已失效（队列又变了），撤销条收起
  }
}
function shuffleQueue() { return once('shuffle', shuffleRaw); }
function undoValid() { return !!(undoEl && snackEl === undoEl && snap().shuffle_undo); }
async function shuffleRaw() {
  const s = snap();
  S.myShuffle = Date.now();
  try {
    const r = await api('POST', `/api/rooms/${ROOM}/queue/shuffle`, { queue_rev: s.queue_rev, name: S.name });
    showUndo(r.queue ? `已打乱接下来 ${r.queue.length} 首` : '已打乱');
  } catch (e) {
    S.myShuffle = 0;
    if (undoValid()) { WS.raw({ type: 'sync' }); return; }   // 撤销条还有效：不拿错误提示盖掉它
    if (e.code === 'stale_queue') {
      const sent = WS.raw({ type: 'sync' });
      toast(sent ? '队列刚被别人改过，已刷新。要打乱就再点一次' : '队列刚被别人改过；现在没连上，连上后会自动刷新', { err: true });
    }
    else if (e.code === 'nothing_to_shuffle') toast('接下来不到 2 首，不用打乱');
    else toast(e.message, { err: true });
  }
}
function undoShuffle() { return once('undo', undoRaw); }
async function undoRaw() {
  try { await api('POST', `/api/rooms/${ROOM}/queue/shuffle/undo`, { name: S.name }); toast('已恢复打乱前的顺序'); }
  catch (e) { toast(e.code === 'undo_unavailable' ? '撤销不了：打乱之后队列又变过了' : e.message, { err: true }); }
}

VIEWS.queue = {
  cfg: { tab: 'queue', dock: 'mic', hb: true },
  build(root) {
    const card = h('div.nowc'), h5r = h('div.h5r'), list = h('div.list');
    append(root, header('已点'), tap(h('div.crumb', { style: 'text-align:right;margin-bottom:0' }, h('b', '已唱 / 常唱 ›')), () => go('#/history')), card, h5r, list);
    const sm = h('small');
    // 进度：电视每秒报一次；两次之间本地按播放状态推算
    const tick = () => {
      const s = snap(), cur = s.current, p = S.progress;
      if (!cur) return;
      let t = '正在唱';
      if (p && p.qid === cur.qid) {
        let pos = p.position_ms;
        if (p.status === 'playing' && !s.settings.paused) pos += Date.now() - S.progressAt;
        if (p.duration_ms) pos = Math.min(pos, p.duration_ms);
        const st = { loading: '加载中', buffering: '缓冲中', error: '播放出错', paused: '已暂停' }[p.status];
        t += (st ? ` · ${st}` : '') + ` · ${mmss(pos)} / ${mmss(p.duration_ms || (cur.duration ? cur.duration * 1000 : null))}`;
      } else if (s.settings.paused) t += ' · 已暂停';
      sm.textContent = t + ' · 不参与打乱';
    };
    live(tick, 'progress');
    every(1000, tick);
    live(() => {
      const s = snap(), cur = s.current, st = s.settings || {};
      const off = S.conn !== 'open' ? '.dis' : '';
      const tvNote = S.conn === 'open' && !s.presence.tv ? h('div', { style: 'font-size:12px;color:#C3CAD6;margin-top:10px' }, '电视没连上：切歌照样会推进队列，电视开了以后从当前这首放起。') : null;
      if (!cur) {
        fill(card, h('small', '待机中'), h('b', s.queue.length ? `接下来 ${s.queue.length} 首，按“开始唱”开唱` : '还没有在唱的歌'),
          h('div.seg', { style: 'grid-template-columns:1fr' }, btn('on' + (s.queue.length ? '' : '.dis') + off, '开始唱', cmdNext)), tvNote);
        return;
      }
      const title = tap(h('b', songLine(cur.title, cur.artist)), () => songSheet(cur.song_id));
      // 歌词开关只有每首歌这一层：读 lyrics_overlay_effective，改的是这首歌的 lyrics_overlay（电视改了会随 song_updated 广播刷新）
      const eff = cur.lyrics_overlay_effective, mode = cur.lyrics_mode;
      const cantOn = !eff && cur.has_lyrics === false;   // 没有逐行歌词：服务端叠不出来（effective 恒为 false），开关只能关
      const noLrc = mode === 'none' || eff == null || cantOn;
      const lyr = tap(h('i' + (eff ? '' : '.off'), eff ? '开' : '关'), () => setOverlay(cur.song_id, !eff));   // 画板 .swr 里开关是 <i>
      const why = mode === 'none' ? '这首没有可叠的歌词' : cantOn && mode != null ? (LYRIC_MODE[mode] || '歌词') + '，没有逐行歌词可叠' : mode == null || eff == null ? (cur.ready === false ? '这首还没处理完' : '读不到这首的歌词信息') : (LYRIC_MODE[mode] || '歌词') + (cur.lyrics_overlay == null ? ' · 默认' : '');
      fill(card, sm, title,
        h('div.seg.s4', btn((st.vocal !== 'original' ? 'on' : '') + off, '伴唱', () => setSetting('vocal', 'accomp')),
          btn((st.vocal === 'original' ? 'on' : '') + off, '原唱', () => setSetting('vocal', 'original')),
          btn(off.slice(1), '重唱', cmdRestart), btn(off.slice(1), '切歌', cmdNext)),
        h('div.swr', h('span', `歌词（${why}）`), lyr), tvNote);
      if (off || noLrc || isBusy('ov:' + cur.song_id)) lyr.classList.add('dis');
      tick();
    });
    let confirmDel = 0, delT = null;
    const busy = new Set();   // 请求进行中的 qid：重绘后仍保持禁用
    live(() => {
      const s = snap(), n = s.queue.length + s.reserved.length;
      const offline = S.conn !== 'open';   // 断线或被顶掉时看到的队列可能已过时：改队列的按钮一律置灰
      fill(h5r, h('h5', n ? `接下来 ${n} 首` : '接下来'), s.queue.length >= 2 ? btn('shuf' + (offline ? '.dis' : ''), '⤮ 随机打乱', shuffleQueue) : null);
      if (!n) { fill(list, h('p.empty', '接下来还没有歌。去“点歌”点几首，或在“找歌”里找来。')); return; }
      const row = (it, i) => {
        const reserved = it.state === 'reserved';
        const src = srcName(it);
        const tags = src ? [h('span.tg.src', src)] : [];
        if (reserved) tags.push(h('span.tg.none', it.status === 'failed' ? '处理失败' : busyText({ status: 'processing', stage: it.stage, progress: it.progress })), h('span.tg.rv', '好了就唱'));
        else { tags.push(lyricTag(it)); if (it.needs_review) tags.push(h('span.tg.rv', '待校对')); }
        const info = tap(h('div', h('b', it.title), h('small', `${it.artist || '未知歌手'} · ${it.requested_by || '匿名'} 点的`), h('div', tags), reserved ? bar(it.progress) : null), () => songSheet(it.song_id));
        const del = btn('btn.off', confirmDel === it.qid ? '确认删' : '删', async () => {
          if (confirmDel !== it.qid) {
            confirmDel = it.qid; changed(); clearTimeout(delT);
            delT = setTimeout(() => { confirmDel = 0; changed(); }, 3000);
            return;
          }
          confirmDel = 0; busy.add(it.qid); changed();
          try { await api('DELETE', `/api/rooms/${ROOM}/queue/${it.qid}`); toast(`已删掉《${it.title}》`); }
          catch (e) { toast(e.code === 'item_not_found' ? '这首已经不在队列里了' : e.code === 'is_current' ? '正在唱的不能删，用“切歌”' : e.message, { err: true }); }
          finally { busy.delete(it.qid); changed(); }
        }, confirmDel === it.qid ? { style: 'background:#FCE4E2;color:#B3261E' } : null);
        if (offline || busy.has(it.qid)) del.classList.add('dis');
        const pin = !reserved && i > 0 ? btn('btn.gh', '置顶', async () => {
          try { await api('POST', `/api/rooms/${ROOM}/queue/${it.qid}/pin`); toast(`《${it.title}》排到下一首了`); }
          catch (e) { toast(e.code === 'item_not_found' ? '这首已经不在队列里了' : e.code === 'not_ready' ? '还没处理好的歌不能置顶' : e.message, { err: true }); }
        }) : null;
        if (pin && offline) pin.classList.add('dis');
        return h('div.it', info, h('div.ops', pin, del));
      };
      fill(list, s.queue.map(row), s.reserved.map((it) => row(it, -1)));
    });
    onLeave(() => clearTimeout(delT));
  },
};

/* ============================================================ 单曲设置：歌词叠加、双音轨待校对 */
async function songSheet(id) {
  if (!id) return;
  const box = sheet((b) => append(b, h('h3', '歌曲'), h('p.empty', '正在读…')));
  let song;
  const open = () => maskEl && maskEl.contains(box);
  try { song = await api('GET', `/api/songs/${id}`); }
  catch (e) { if (open()) fill(box, h('h3', '读不到这首歌'), h('p.empty', e.message)); return; }
  if (!open()) return;
  // 歌词开关和正在唱卡片上的是同一个值（这首歌的 lyrics_overlay）；别处改了（含电视）就重读
  const reload = async (ev) => {
    if (ev && ev.detail !== id) return;
    if (!open()) { window.removeEventListener('ktv:songupd', reload); return; }
    try { song = await api('GET', `/api/songs/${id}`); if (open()) draw(); } catch (e) { /* 下次再说 */ }
  };
  window.addEventListener('ktv:songupd', reload);
  const metaOf = () => (song.meta && typeof song.meta === 'object') ? song.meta : {};
  const meta = metaOf();
  const lrSplit = meta.track_layout === 'lr_split' || (meta.audio && meta.audio.track_layout === 'lr_split');
  const qm = queuedMap();
  const busyJob = (song.jobs || []).some((j) => j.status === 'pending' || j.status === 'running');
  function draw() {
    const ov = song.lyrics_overlay == null ? null : !!song.lyrics_overlay;
    const eff = song.lyrics_overlay_effective;   // 详情顶层字段，备好的歌一定是 true/false
    const mode = song.lyrics_mode;
    const noLrc = mode === 'none';
    const seg = h('div.seg2', { style: 'padding:6px 0 4px' });
    const opt = (label, val, dis) => {
      const b = btn((ov === val ? 'on' : '') + (dis || noLrc || isBusy('ov:' + id) ? '.dis' : ''), label, async () => {
        if (await setOverlay(id, val)) await reload();
      });
      return b;
    };
    append(seg, opt('按片源', null), opt('叠歌词', true, !song.has_lyrics), opt('不叠', false));
    const effText = eff == null ? '' : eff ? '现在：电视上叠歌词' : '现在：不叠歌词';
    const modeText = { lrc: '有逐行歌词', burned: '歌词烧在画面里', none: '没有可叠的歌词' }[mode] || (song.status === 'ready' ? '读不到歌词信息' : '还没处理完');
    const tip = noLrc ? '这首没有逐行歌词，也没有烧在画面里的歌词，开关用不了。'
      : '“按片源”：有逐行歌词就叠，歌词烧在画面里的不叠。' + (song.has_lyrics ? '' : '这首没有逐行歌词，叠不出来。');
    const src = srcName(song);
    const parts = [
      h('h3', song.title), h('p.tip2', { style: 'margin:0 20px 12px' }, [song.artist || '未知歌手', src, { ready: '已备好', processing: '处理中', pending: '排队处理', failed: '处理失败' }[song.status] || song.status].filter(Boolean).join(' · ')),
      h('h5', { style: 'margin-top:4px' }, '这首的歌词'),
      h('div.sec', h('div.row2', { style: 'display:block' }, h('div', h('b', modeText), h('small', (effText ? effText + '。' : '') + tip)), seg)),
    ];
    if (song.dual_track || song.needs_review || lrSplit) {
      const why = lrSplit ? '这首被判成“左右声道分轨”（一边原唱、一边伴奏），左右是猜的。' : '这首是双音轨片源，哪条是原唱是猜的。';
      parts.push(h('h5', '原唱 / 伴唱'), h('div.sec', h('div.row2', h('div', h('b', song.needs_review ? '待校对' : '已确认'),
        h('small', song.needs_review ? why + '在队列里切到“原唱”听一下，再选：' : '原唱、伴唱已确认过。听着反了还可以对调。')))));
      if (busyJob) parts.push(h('p.tip2', { style: 'color:#8A4B00' }, '这首正在处理，处理完才能改。'));
      else {
        // 对调 / 重新分离 / 确认：一首歌同一时间只发一个，在途时这几个按钮一起置灰。
        // 对调多数立即生效、正在唱也能做；老产物要重新封装时服务端仍会对正在唱的歌回 409 song_playing（errText 给提示）
        const acts = [];
        const act = (cls, label, path, done) => {
          const b = btn(cls, label, () => once('song:' + id, async () => {
            acts.forEach((x) => x.classList.add('dis'));
            try {
              const r = await api('POST', `/api/songs/${id}/${path}`);
              closeSheet(); toast(typeof done === 'function' ? done(r || {}) : done); refreshStats(); window.dispatchEvent(new Event('ktv:song'));
            }
            catch (e) { acts.forEach((x) => x.classList.remove('dis')); toast(errText(e), { err: true }); }
          }), { style: 'margin-top:10px' });
          if (isBusy('song:' + id)) b.classList.add('dis');
          acts.push(b); return b;
        };
        if (song.needs_review) parts.push(act('bigb', '没反，确认', 'confirm-tracks', '已确认，不再提示'));
        if (song.dual_track) parts.push(act('bigb.gh', '反了，对调', 'swap-tracks',
          (r) => r.applied === 'reprocess' ? '已开始对调，要重新处理一会儿，好了自动换' : '已对调，电视马上换'));
        if (lrSplit) parts.push(act('bigb.gh', '这不是分轨，重新分离', 'not-split', '已退回普通立体声，重新分离要等一会儿'));
      }
    }
    if (song.status === 'ready' || song.status === 'pending' || song.status === 'processing') {
      const it = qm.get(id);
      parts.push(h('div', { style: 'height:16px' }), btn(it ? 'bigb.gh' : 'bigb', it ? '已点，再点一次' : song.status === 'ready' ? '点这首' : '好了就唱', () => { closeSheet(); enqueue(song); }));
    }
    parts.push(btn('bigb.gh', '关闭', closeSheet, { style: 'margin-top:10px' }));
    fill(box, parts);
  }
  draw();
}

/* ============================================================ 找歌：网盘（P4A） */
function findSeg(on) {
  return h('div.seg2', btn(on === 'nd' ? 'on' : '', '网盘', () => { if (on !== 'nd') go('#/find'); }),
    btn(on === 'online' ? 'on' : '', 'B站 / YouTube', () => { if (on !== 'online') go('#/find/online'); }));
}
VIEWS.find = {
  cfg: { tab: 'pick', hb: true },
  build(root, args, params) {
    if (args[0] === 'online') return onlineView(root, params);
    const body = h('div');
    append(root, header('找歌', { back: '#/pick', right: procLink() }), findSeg('nd'), body);
    refreshStats();
    netdiskStatus().then((st) => {
      if (!st.enabled) {
        fill(body, h('p.empty', st.error ? '读不到网盘状态：' + st.error : '服务端还没接 OpenList，网盘找歌用不了。先在服务端配置 OPENLIST_URL。'),
          btn('bigb.gh', '网盘设置', () => go('#/netdisk')), h('div', { style: 'height:10px' }),
          btn('bigb', '去 B站 / YouTube 找', () => go('#/find/online')));
        return;
      }
      netdiskBrowser(body, params);
    });
  },
};
const MOUNT_BAD = { login_expired: '登录失效', unreachable: '打不开', disabled: '在 OpenList 里停用了' };
async function netdiskSettings() {
  if (!S.ndSettings) {
    try { S.ndSettings = await api('GET', '/api/netdisk/settings'); } catch (e) { return { search_dirs: {}, failed: e.message }; }   // 读失败不缓存，下次再读
  }
  return S.ndSettings;
}
function netdiskBrowser(body, params) {
  const path = params.get('path') || '';
  const q = params.get('q') || '';
  const warn = h('div'), tabs = h('div.tabs', { style: 'padding-top:6px' });
  const input = h('input.srch', { type: 'search', placeholder: '在网盘里搜文件名', value: q, enterkeyhint: 'search', style: 'padding:9px 14px', autocomplete: 'off', 'aria-label': '在网盘里搜' });
  const crumb = h('div.crumb'), list = h('div.list.g8'), more = h('div');
  const cta = btn('cta', '', doImport);
  fill(body, warn, tabs, input, crumb, list, more, cta);
  let mounts = null, items = null, total = 0, page = 1, err = '', badMounts = new Map(), dirs = {};
  const mountOf = (p) => '/' + (p.split('/').filter(Boolean)[0] || '');
  const defDir = (m) => dirs[m.replace(/^\//, '')] || m;   // 每个盘的默认搜索目录（P8 里设），没设就是盘的根
  const okMount = () => mounts.find((m) => !badMounts.has('/' + m)) || mounts[0];
  const here = () => path || (mounts && mounts.length ? defDir('/' + okMount()) : '/');
  const st = S.netdisk || {};
  // 网盘列表：优先用状态接口的挂载（带登录失效等状态），收件箱那个不列
  const fromStatus = (st.mounts || []).filter((m) => m.kind !== 'inbox');
  for (const m of fromStatus) if (MOUNT_BAD[m.status]) badMounts.set('/' + m.name, `${m.name}${MOUNT_BAD[m.status]}，暂时搜不到里面的歌`);
  Promise.all([netdiskSettings(), fromStatus.length ? Promise.resolve(fromStatus.map((m) => m.name))
    : api('GET', '/api/netdisk/list?' + qs({ path: '/', per_page: 200 }), undefined, { timeout: 30000 }).then((d) => d.items.filter((x) => x.is_dir).map((x) => x.name))])
    .then(([set, ms]) => {
      dirs = (set && set.search_dirs) || {}; mounts = ms;
      if (set && set.failed) badMounts.set('#dirs', '读不到默认搜索目录，先从各盘的根目录开始');
      changed();
      if (q) return;
      if (path) loadDir(path);
      else if (mounts.length) loadDir(here());
      else { items = []; changed(); }
    }).catch((e) => { err = e.message; mounts = []; items = []; changed(); });
  function loadDir(p, pg) {
    pg = pg || 1;
    api('GET', '/api/netdisk/list?' + qs({ path: p, page: pg, per_page: 200 }), undefined, { timeout: 30000 }).then((d) => {
      items = pg > 1 ? items.concat(d.items) : d.items; total = d.total; page = pg; err = '';
      if (!fromStatus.length) badMounts.delete(mountOf(p));
      changed();
    }).catch((e) => {
      err = e.message; if (pg === 1) items = [];
      if (e.status === 502 && !badMounts.has(mountOf(p))) badMounts.set(mountOf(p), `${mountOf(p).slice(1)} 打不开，暂时搜不到里面的歌（${e.message}）`);
      changed();
    });
  }
  if (q) {
    api('GET', '/api/netdisk/search?' + qs({ q, parent: path || '/', per_page: 200 }), undefined, { timeout: 30000 }).then((d) => {
      items = d.items; total = d.total; changed();
    }).catch((e) => { err = e.message; items = []; changed(); });
  }
  input.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter') return;
    const v = input.value.trim();
    input.blur();
    go('#/find?' + qs({ path: here(), q: v }));
  });
  live(() => {
    fill(warn, [...badMounts].map(([, msg]) => h('div.warnbar', h('span', msg), btn('b', '去修 ›', () => go('#/netdisk')))));
    const curMount = mountOf(here());
    fill(tabs, (mounts || []).map((m) => btn('/' + m === curMount ? 'on' : '', m + (badMounts.has('/' + m) ? ' !' : ''), () => go('#/find?' + qs({ path: defDir('/' + m) })))),
      btn('', '⚙ 网盘设置', () => go('#/netdisk'), { style: 'margin-left:auto;border:0;background:none;color:#0A5BD3;font-weight:600' }));
    // 面包屑：每一段都能点回去
    const segs = here().split('/').filter(Boolean);
    const cr = [];
    segs.forEach((sg, i) => {
      if (i) cr.push(' › ');
      const p = '/' + segs.slice(0, i + 1).join('/');
      cr.push(i === segs.length - 1 && !q ? h('b', sg) : btn('span', sg, () => go('#/find?' + qs({ path: p })), { style: 'color:#0A5BD3' }));
    });
    if (!q && segs.length > 1 && here() === defDir(curMount)) cr.push(h('span', { style: 'color:#56607A' }, '　（默认目录）'));
    if (q) cr.push(`　搜“${q}”的结果`);
    fill(crumb, cr);
    if (items == null) fill(list, h('p.empty', '正在读网盘…'));
    else if (err && !items.length) fill(list, h('p.empty', '出错了：' + err));
    else {
      const shown = items.filter((x) => x.is_dir || x.media);
      const hidden = items.length - shown.length;
      fill(list, shown.length ? shown.map(fileRow) : h('p.empty', q ? '没搜到。网盘搜索要先在 OpenList 后台建索引。' : '这里没有音视频文件'),
        hidden ? h('p.srcl', { style: 'margin:4px 0 0' }, `另有 ${hidden} 个不是音视频的文件没列出`) : null);
    }
    fill(more, !q && items && items.length < total ? btn('bigb.gh', `再列 ${Math.min(200, total - items.length)} 项`, () => loadDir(here(), page + 1), { style: 'margin-top:10px' }) : null);
    const n = S.nd.sel.size, busy = isBusy('ndimport');
    cta.textContent = busy ? '正在提交…' : n ? `导入 ${n} 首（下好自动排上）` : '勾选要导入的歌';
    cta.classList.toggle('dis', !n || busy);   // 提交中重绘也保持禁用，防重复提交
  });
  function fileRow(x) {
    if (x.is_dir) {
      return tap(h('div.fi', h('span.fd', '▸'), h('div', h('b', x.name), h('small', '文件夹')), h('span')), () => go('#/find?' + qs({ path: x.path })));
    }
    const sel = S.nd.sel.get(x.path);
    const ck = btn('ck' + (sel ? '.on' : ''), sel ? '✓' : '　', () => {
      if (S.nd.sel.has(x.path)) S.nd.sel.delete(x.path); else S.nd.sel.set(x.path, { name: x.name, title: '', artist: '' });
      changed();
    }, { 'aria-label': '选中' });
    const pz = x.parsed;
    const selT = sel && (sel.title || (sel.artistSet ? (pz && pz.title) || x.name.replace(/\.[^.]+$/, '') : ''));
    const selA = sel && (sel.artistSet ? sel.artist : sel.title ? sel.artist : '');
    const named = selT ? `将导入为：${selA ? selA + ' · ' : ''}${selT}${sel.artistSet && !sel.artist ? '（不填歌手）' : ''}（点这里改）`
      : pz && pz.title ? `识别为：${pz.artist ? `${pz.artist} · ${pz.title}` : pz.title}${pz.artist ? '' : '，没认出歌手'}（点这里改）`
      : '认不出歌名歌手，点这里填';
    const info = tap(h('div', h('b', x.name), h('small', q ? `${x.path.replace(/\/[^/]*$/, '') || '/'} · ${named}` : named)), () => nameSheet(x));
    return h('div.fi', ck, info, h('small', sizeText(x.size)));
  }
  function nameSheet(x) {
    const pz = x.parsed || {};
    const cur0 = S.nd.sel.get(x.path) || { name: x.name, title: '', artist: '' };
    const t = h('input', { value: cur0.title || pz.title || '', maxlength: 100, placeholder: '歌名' }), a = h('input', { value: cur0.title ? cur0.artist : (pz.artist || ''), maxlength: 100, placeholder: '歌手（可不填）' });
    sheet((box) => append(box, h('h3', x.name), h('p.tip2', { style: 'margin:0 20px 12px' }, '按这里的歌名歌手导入，并自动勾选。'),
      h('div.field', { style: 'margin-bottom:10px' }, h('div', h('small', '歌名'), t)), h('div.field', { style: 'margin-bottom:16px' }, h('div', h('small', '歌手'), a)),
      btn('bigb', '好', () => {
        const av = a.value.trim(), guess = pz.artist || '';
        // 和识别结果一样就当没改（不传 artist，让服务端用识别的）；改了或清空了才明确传
        S.nd.sel.set(x.path, { name: x.name, title: t.value.trim(), artist: av, artistSet: av !== guess });
        closeSheet(); changed();
      }),
      btn('bigb.gh', '算了', closeSheet, { style: 'margin-top:10px' })));
  }
  function doImport() { return once('ndimport', importRaw); }
  async function importRaw() {
    const todo = [...S.nd.sel];
    if (!todo.length) return;
    // 导入并预约：带房间、昵称、client_id，入库后由服务端按预约排进队列，不用开着页面
    let copying = 0, joined = 0, picked = 0, already = 0; const busyNote = [], bad = [];
    for (const [p, v] of todo) {
      try {
        // artist：没改过（用识别结果）就不传；用户在弹层里明确清空才传 ""（入库后歌手为空）
        const body = { path: p, title: v.title, room: ROOM, name: S.name, client_id: S.cid };
        if (v.artistSet) body.artist = v.artist;
        const r = await api('POST', '/api/netdisk/import', body, { timeout: 60000 });
        S.nd.sel.delete(p); if (r && r.attached) joined++; else copying++;
      } catch (e) {
        if ((e.code === 'already_in_library' || e.code === 'already_exists') && e.extra && e.extra.song_id) {
          S.nd.sel.delete(p);
          const r = await enqueueQuiet(e.extra.song_id);   // 曲库里已有：直接点那首（已在队列里就不重复点）
          if (r === 'ok' || r === 'reserved') picked++; else if (r === 'queued') already++; else bad.push(`${v.name}：${r}`);
        } else if (e.code === 'transfer_in_progress') { S.nd.sel.delete(p); busyNote.push(v.name); }
        else bad.push(`${v.name}：${e.message}`);
      }
    }
    changed(); refreshStats();
    const parts = [];
    if (copying) parts.push(`${copying} 首开始复制，下好自动排上`);
    if (joined) parts.push(`${joined} 首已经有人在复制，已预约，下好自动排上`);
    if (picked) parts.push(`${picked} 首曲库里已有，直接点了`);
    if (already) parts.push(`${already} 首曲库里已有，而且已经在队列里`);
    if (busyNote.length) parts.push(`${busyNote.length} 首已经在复制（别人点的），好了会排进他的预约`);
    if (bad.length) parts.push(`${bad.length} 首没成：${bad.join('；')}`);
    toast(parts.join('；'), { err: !!bad.length, ms: bad.length ? 8000 : 5000, action: copying || joined ? ['看进度', () => go('#/jobs')] : null });
  }
}

/* ============================================================ 找歌：B站 / YouTube 候选（P4B） */
function onlineView(root, params) {
  const title = params.get('title') || '', artist = params.get('artist') || '', q0 = params.get('q') || '';
  const preset = q0 || `${title} ${artist}`.trim();
  const input = h('input.srch', { type: 'search', placeholder: '歌名 歌手，比如：小幸运 田馥甄 KTV', value: preset, enterkeyhint: 'search', style: 'padding:9px 14px;color:#14213D', autocomplete: 'off', 'aria-label': '在线搜索' });
  const tabs = h('div.tabs', { style: 'padding-top:10px' }), list = h('div.list.g8');
  append(root, header('找歌', { back: '#/pick', right: procLink() }), findSeg('online'), input, tabs, list);
  refreshStats();
  let filter = 'all', state = 'idle', items = [], err = '', seq = 0;
  const key = () => `${input.value.trim()}|${title}|${artist}`;
  if (S.online && S.online.key === key()) { items = S.online.items; state = 'done'; }
  const run = () => {
    const v = input.value.trim();
    if (!v) return;
    const my = ++seq; state = 'busy'; changed();
    // 从榜单进来且没改搜索词：带歌名歌手，让服务端按它的规则拼（会加 KTV 后缀）
    const p = v === `${title} ${artist}`.trim() && title ? { title, artist } : { q: v };
    api('GET', '/api/search?' + qs(p), undefined, { timeout: 90000 }).then((d) => {
      if (my !== seq) return;
      items = d.candidates || []; state = 'done'; err = ''; S.online = { key: key(), items }; changed();
    }).catch((e) => { if (my === seq) { state = 'err'; err = errText(e); changed(); } });
  };
  input.addEventListener('keydown', (e) => { if (e.key === 'Enter') { input.blur(); run(); } });
  live(() => {
    const t = (k, label) => btn(filter === k ? 'on' : '', label, () => { filter = k; changed(); });
    fill(tabs, t('all', '全部'), t('bilibili', 'B站'), t('youtube', 'YouTube'));
    if (state === 'idle') { fill(list, h('p.empty', '输入歌名和歌手，按键盘上的“搜索”。在 B站 和 YouTube 上找，要十来秒。')); return; }
    if (state === 'busy') { fill(list, h('p.empty', '正在 B站 / YouTube 上搜，要十来秒…')); return; }
    if (state === 'err') { fill(list, h('p.empty', '搜索失败：' + err), btn('bigb.gh', '再搜一次', run)); return; }
    const shown = items.filter((c) => filter === 'all' || c.source === filter);
    if (!shown.length) { fill(list, h('p.empty', '没有候选。换个说法再搜，比如加上“伴奏”“KTV”。')); return; }
    const qm = queuedMap();
    fill(list, shown.map((c) => candCard(c, () => download(c), S.downloaded.has(c.url), isBusy('dl:' + c.url), qm)));
  });
  function download(c) { return once('dl:' + c.url, () => (c.song_id ? enqueueById(c.song_id, c.title) : downloadRaw(c))); }
  async function downloadRaw(c, given) {
    try {
      const fromChart = title && input.value.trim() === `${title} ${artist}`.trim();
      const nm = given || (fromChart ? { title, artist } : { title: '', artist: '' });
      const r = await api('POST', '/api/ingest/url', { url: c.url, title: nm.title, artist: nm.artist }, { timeout: 60000 });
      S.downloaded.add(c.url); changed(); refreshStats();
      // 下载、处理好后自动进队列：直接预约（服务端会在歌备好时把它移进队列）
      // 不是从榜单来时入库名由服务端按视频信息解析，前端不知道，提示里不写歌名
      await enqueue({ id: r.song_id, title: nm.title || '刚下载的歌', artist: nm.artist || '' });
    } catch (e) {
      // 同一链接或同名同歌手已在库：服务端给 song_id，直接点那首
      if (e.code === 'already_exists' && e.extra && e.extra.song_id) { S.downloaded.add(c.url); await enqueueById(e.extra.song_id); return; }
      // 服务端取不到这个链接的标题：让用户填歌名后重试
      if (e.code === 'url_info_failed') { askName(c); return; }
      toast(errText(e), { err: true, ms: 6000 });
    }
  }
  function askName(c) {
    const t = h('input', { maxlength: 100, placeholder: '歌名（必填）' }), a = h('input', { maxlength: 100, placeholder: '歌手（可不填）' });
    sheet((box) => append(box, h('h3', '取不到这个视频的歌名'), h('p.tip2', { style: 'margin:0 20px 12px' }, '填一下歌名（和歌手），再下载。'),
      h('div.field', { style: 'margin-bottom:10px' }, h('div', h('small', '歌名'), t)), h('div.field', { style: 'margin-bottom:16px' }, h('div', h('small', '歌手'), a)),
      btn('bigb', '下载', () => {
        const v = t.value.trim();
        if (!v) { toast('歌名要填', { err: true }); return; }
        closeSheet(); once('dl:' + c.url, () => downloadRaw(c, { title: v, artist: a.value.trim() }));
      }),
      btn('bigb.gh', '算了', closeSheet, { style: 'margin-top:10px' })));
  }
  if (preset && state !== 'done') run();
}

/* ============================================================ P5 下载与处理 */
VIEWS.jobs = {
  cfg: { tab: 'settings', hb: true },
  build(root) {
    const right = h('span'), body = h('div');
    append(root, header('处理中', { back: '#/settings', right }), body);
    let data = null, err = '', review = [], loading = false, seq = 0;
    const retrying = new Set();
    const srcOf = srcName;
    const load = async () => {
      if (loading) return;   // 慢网：上一轮没回来就不再发
      loading = true; const my = ++seq;
      try {
        const nd = await netdiskStatus();
        const [proc, pend, failed, fjobs, trs] = await Promise.all([
          api('GET', '/api/songs?status=processing&limit=100'), api('GET', '/api/songs?status=pending&limit=200'),
          api('GET', '/api/songs?status=failed&limit=100'), api('GET', '/api/jobs?status=failed&limit=200'),
          nd.enabled ? api('GET', '/api/netdisk/transfers?' + qs({ limit: 30, room: ROOM })).catch(() => []) : Promise.resolve([]),
        ]);
        const jobOf = new Map();
        for (const j of fjobs) if (!jobOf.has(j.song_id)) jobOf.set(j.song_id, j);
        if (my === seq) { data = { proc, pend: pend.slice().sort((a, b) => a.id - b.id), failed, jobOf, trs }; err = ''; }
      } catch (e) { err = e.message; } finally { loading = false; }
      changed();
    };
    const loadReview = () => api('GET', '/api/songs?status=ready&limit=1000').then((all) => { review = all.filter((s) => s.needs_review); changed(); }).catch(() => {});
    load(); loadReview(); refreshStats();
    const onSong = () => { loadReview(); load(); };
    window.addEventListener('ktv:song', onSong); onLeave(() => window.removeEventListener('ktv:song', onSong));
    every(3000, load);
    every(20000, loadReview);
    live(() => {
      if (!data) { fill(body, h('p.empty', err ? '读不到：' + err : '正在读…')); return; }
      const qm = queuedMap();
      const note = (s) => { const it = qm.get(s.id); return it ? (it.state === 'reserved' ? '好了自动进队列' : '已点歌') : ''; };
      const recent = (t) => Date.now() / 1000 - (t.updated_at || 0) < 86400;
      const copying = data.trs.filter((t) => t.status === 'copying' || t.status === 'copied');
      const trFail = data.trs.filter((t) => t.status === 'failed' && recent(t));
      const mine = (t) => (Array.isArray(t.reserves) ? t.reserves.find((r) => r.room === ROOM) : t.reserve && t.reserve.room === ROOM ? t.reserve : null) || null;
      const rsv0 = (t) => { const r = mine(t); return r ? { ...t, reserve: r } : { ...t, reserve: null }; };
      const rsv = (t0) => { const t = rsv0(t0); return t.reserve ? (t.reserve.state === 'skipped' ? `没排上：${t.reserve.error || '没能预约'}` : t.reserve.state === 'waiting' ? '下好自动排上' : '') : ''; };
      const nRun = data.proc.length + copying.length, nFail = data.failed.length + trFail.length;
      right.textContent = `${nRun} 进行 · ${data.pend.length} 排队 · ${nFail} 失败`;
      const out = [];
      if (err) out.push(h('div.warnbar', h('span', '刷新失败：' + err)));
      if (nRun) {
        out.push(h('h5', { style: 'margin-top:4px' }, '进行中'));
        out.push(h('div.list.g8',
          copying.map((t) => h('div.jb', h('div.t1', h('b', t.title ? songLine(t.title, t.artist) : t.name), h('span', t.status === 'copied' ? '等待入库' : `复制中 ${pct(t.progress || 0)}%`)),
            h('small', [`${t.disk || '网盘'} → 本地收件箱`, rsv(t)].filter(Boolean).join(' · ')), bar((t.progress || 0) / 100))),
          data.proc.map((s) => {
            const si = STAGES.indexOf(s.job_stage);
            return h('div.jb', h('div.t1', h('b', songLine(s.title, s.artist)), h('span', `${STAGE_NAME[s.job_stage] || '处理'}中 ${pct(s.progress || 0)}%`)),
              h('small', [srcOf(s), note(s)].filter(Boolean).join(' · ')), bar((s.progress || 0) / 100),
              h('div.stg', STAGES.map((k, i) => h('span' + (i < si ? '.d' : i === si ? '.n' : ''), STAGE_NAME[k]))));
          })));
      }
      if (data.pend.length) {
        out.push(h('h5', '排队'));
        out.push(h('div.list.g8', data.pend.map((s, i) => h('div.jb', h('div.t1', h('b', songLine(s.title, s.artist)), h('span', `排队中 · 第 ${i + 1} 位`)),
          h('small', [srcOf(s), note(s)].filter(Boolean).join(' · '))))));
      }
      if (nFail) {
        out.push(h('h5', '失败'));
        out.push(h('div.list.g8',
          data.failed.map((s) => {
            const j = data.jobOf.get(s.id);
            const stg = j && STAGE_NAME[j.stage] ? STAGE_NAME[j.stage] : '';
            return h('div.jb', h('div.t1', h('b', songLine(s.title, s.artist)), h('span.bad', stg ? `失败 · ${stg}` : '失败')),
              h('small', [srcOf(s), j && j.error ? String(j.error).slice(0, 140) : '', stg ? `重试会从${stg}这一步重来` : ''].filter(Boolean).join(' · ')),
              h('div.acts2', j ? btn('btn' + (retrying.has(j.id) ? '.dis' : ''), '重试', async () => {
                if (retrying.has(j.id)) return;
                retrying.add(j.id); changed();
                try { await api('POST', `/api/jobs/${j.id}/retry`); toast('已重新排队'); refreshStats(); }
                catch (er) { toast(errText(er), { err: true }); }
                finally { retrying.delete(j.id); load(); }
              }) : null, btn('btn.off', '删除', async () => {
                if (!(await confirmSheet(`删掉《${s.title}》？`, '会从曲库里删掉这首和它的文件，不能撤销。', '删除', true))) return;
                try { await api('DELETE', `/api/songs/${s.id}`); toast('已删除'); load(); refreshStats(); }
                catch (er) { toast(errText(er), { err: true }); }
              })));
          }),
          trFail.map((t) => h('div.jb', h('div.t1', h('b', t.name), h('span.bad', '失败 · 复制')),
            h('small', [`${t.disk || '网盘'} · ${String(t.error || '复制失败').slice(0, 140)}`, rsv(t), '可以回网盘里重新选'].filter(Boolean).join(' · '))))));
      }
      const skipped = data.trs.map(rsv0).filter((t) => t.status === 'ingested' && t.reserve && t.reserve.state === 'skipped' && recent(t));
      if (skipped.length) {
        out.push(h('h5', '没排上的预约'));
        out.push(h('div.list.g8', skipped.map((t) => h('div.jb', h('div.t1', h('b', t.title ? songLine(t.title, t.artist) : t.name), h('span.bad', '没排上')),
          h('small', `${t.reserve.error || '没能预约'} · 歌已经入库，可以去曲库里点`)))));
      }
      if (review.length) {
        out.push(h('h5', '待校对'));
        out.push(h('div.list.g8', review.map((s) => tap(h('div.jb', h('div.t1', h('b', songLine(s.title, s.artist)), h('span', { style: 'color:#8A4B00' }, '待校对 ›')),
          h('small', '原唱 / 伴唱是猜的，点开确认或对调')), () => songSheet(s.id)))));
      }
      if (!out.length || (out.length === 1 && err)) out.push(h('p.empty', '没有在处理的歌。'));
      fill(body, out);
    });
  },
};

/* ============================================================ P8 网盘设置 */
/** 只放行 http/https 的后台地址（页面里唯一的外链） */
function safeHttpUrl(u) {
  try { const x = new URL(String(u || '')); return x.protocol === 'http:' || x.protocol === 'https:' ? x.href : null; } catch (e) { return null; }
}
/* 网盘页（设计稿 v5 四）：每个盘一行，底部“＋ 添加网盘”。夸克的登录信息（cookie）在手机上粘贴，服务端只转交给 OpenList，
   页面这边也不留：不进 localStorage、不进 URL、提交完就清空输入框。 */
const MANAGED_DRIVER = 'Quark';
VIEWS.netdisk = {
  cfg: { tab: 'settings' },
  build(root) {
    const right = h('span'), list = h('div.list'), foot = h('div'), admin = h('div');
    const testBtn = btn('bigb.gh', '测试连接', () => once('ndtest', test), { style: 'margin-top:10px' });
    append(root, header('网盘', { back: '#/settings', right }), list, foot,
      h('p.srcl', { style: 'margin-top:12px' }, '登录信息由服务端交给内置的 OpenList 保管，只存在你家 NAS 上。'),
      h('div', { style: 'height:6px' }), admin, testBtn);
    let st = null, set = null, err = '';
    const dirOf = (m) => ((set && set.search_dirs) || {})[m.name] || '';
    const STATUS = {
      ok: ['okt', '已连接'], login_expired: ['badt', '登录失效'], unreachable: ['badt', '打不开'], disabled: ['nat', '已停用'],
    };
    const managed = (m) => m.driver === MANAGED_DRIVER;
    live(() => {
      // 页头右侧：OpenList 服务本身的状态
      const busy = isBusy('ndtest');
      right.className = !st ? 'nat' : busy || st.checking ? 'nat' : !st.configured ? 'nat' : st.reachable ? 'okt' : 'badt';
      right.textContent = !st ? (err ? '● 读不到状态' : '正在读…') : busy || st.checking ? '检查中…' : !st.configured ? '○ 未接入 OpenList' : st.reachable ? '● 服务正常' : '● 连不上';
      const ms = st ? (st.mounts || []).filter((m) => m.kind !== 'inbox') : [];
      const rows = [];
      if (!st) rows.push(h('p.empty', err || '正在读…'));
      else if (!st.configured) rows.push(h('p.empty', '服务端还没接 OpenList（OPENLIST_URL），网盘用不了。'));
      else {
        if (st.error) rows.push(h('div.warnbar', h('span', st.error)));
        if (!ms.length && !st.checking) rows.push(h('p.empty', st.reachable ? '还没有网盘。点下面“添加网盘”，把夸克网盘接进来。' : '连不上 OpenList，读不到网盘列表。'));
        for (const m of ms) {
          const [c, t] = STATUS[m.status] || ['nat', '状态不明'];
          const dir = dirOf(m);
          const note = m.status === 'ok' ? null
            : m.status === 'login_expired' ? (managed(m) ? '登录过期了，点“重新登录”换一个 Cookie' : '需要去 OpenList 后台重新登录这个盘')
            : m.status === 'disabled' ? '在 OpenList 里停用了，要用的话去后台启用' : (m.error || null);
          const btnEl = managed(m) && m.status === 'login_expired' ? btn('btn', '重新登录', () => manageSheet(m))
            : managed(m) ? btn('btn.gh', '改', () => manageSheet(m))
            : btn('btn.gh', '改', () => dirSheet(m, dir));
          rows.push(h('div.it', h('div', h('b', m.name), h('small.' + c, t), h('small', dir ? ` · 搜索目录 ${dir}` : ' · 搜索整个网盘'), note ? h('small', { style: 'display:block' }, note) : null), btnEl));
        }
        const can = st.can_manage !== false;
        rows.push(h('div.it', { style: 'grid-template-columns:1fr' }, btn('btn.gh' + (can ? '' : '.dis'), '＋ 添加网盘', () => addSheet(), { style: 'padding:10px;text-align:center' })));
        if (!can) rows.push(h('p.srcl', { style: 'margin:0' }, '还不能在手机上加网盘：服务端没有 OpenList 管理员密码。在 .env 里设 OPENLIST_ADMIN_PASSWORD，重启后再来。'));
      }
      fill(list, rows);
      fill(foot, st && st.checked_at ? h('p.srcl', { style: 'margin-top:4px' }, `上次检查 ${ago(st.checked_at)}${st.checking ? '，正在重新检查' : ''}`) : null);
      const href = st && safeHttpUrl(st.admin_url);
      fill(admin, href ? h('a.bigb.gh', { href, target: '_blank', rel: 'noopener noreferrer', style: 'display:block;text-decoration:none' }, '打开 OpenList 后台 ↗') : null);
      testBtn.classList.toggle('dis', busy || !st || !st.configured);
      testBtn.textContent = busy ? '正在测试…' : '测试连接';
    });
    async function test() {
      try {
        st = await api('POST', '/api/netdisk/test', {}, { timeout: 30000 }); S.netdisk = st; S.netdiskAt = Date.now(); err = '';
        if (st.checking) { toast('还在检查，好了自动刷新'); poll(); } else toast(st.reachable ? '检查完了' : '连不上 OpenList', { err: !st.reachable });
      }
      catch (e) { toast(e.message, { err: true }); }
    }
    /** 默认搜索目录：PUT 是整表替换，先重读再改一项，别覆盖别的手机刚改的 */
    async function putDir(name, val) {
      let base = (set && set.search_dirs) || {};
      try { base = (await api('GET', '/api/netdisk/settings')).search_dirs || base; } catch (e) { /* 读不到就用手上的 */ }
      const next = { ...base };
      if (val) next[name] = val; else delete next[name];
      set = await api('PUT', '/api/netdisk/settings', { search_dirs: next }); S.ndSettings = set;
      return set;
    }
    async function reload() {
      S.netdisk = null; S.ndSettings = null;
      try { st = await netdiskStatus(); } catch (e) { /* 保持旧的 */ }
      set = await netdiskSettings(); changed();
    }
    function dirSheet(m, curDir) {
      const inp = h('input', { value: curDir || m.path + '/', maxlength: 300, placeholder: m.path + '/音乐', autocapitalize: 'off', spellcheck: 'false' });
      const save = (val) => once('nddir', async () => {
        try {
          const r = await putDir(m.name, val); closeSheet();
          const unk = (r.unknown_disks || []).filter(Boolean);
          toast((val ? `${m.name} 的默认目录改成了 ${val}` : `${m.name} 恢复成从根目录找`) + (unk.length ? `（OpenList 里没找到：${unk.join('、')}，已照样保存）` : ''), { ms: unk.length ? 6000 : 3200 });
        } catch (e) { toast(e.message, { err: true }); }
      });
      sheet((box) => append(box, h('h3', `${m.name}：默认搜索目录`),
        h('p.tip2', { style: 'margin:0 20px 12px' }, `找歌页打开这个盘时先进这个目录。必须在 ${m.path} 下面，比如 ${m.path}/音乐。`),
        h('div.field', { style: 'margin-bottom:16px' }, h('div', h('small', '目录'), inp)),
        btn('bigb', '保存', () => {
          const v = inp.value.trim().replace(/\/+$/, '');
          if (!(v === m.path || v.startsWith(m.path + '/'))) { toast(`要以 ${m.path} 开头`, { err: true }); return; }
          save(v === m.path ? '' : v);
        }),
        curDir ? btn('bigb.gh', '恢复成根目录', () => save(''), { style: 'margin-top:10px' }) : null,
        btn('bigb.gh', '算了', closeSheet, { style: 'margin-top:10px' })));
    }
    /** 共用的表单块：Cookie 多行框 + 搜索目录 + 弹层内错误条。返回各元素和取值函数 */
    function cookieForm(opt) {
      const ta = h('textarea', { rows: 4, placeholder: opt.placeholder, autocomplete: 'off', autocapitalize: 'off', autocorrect: 'off', spellcheck: 'false', 'aria-label': 'Cookie' });
      const dir = h('input', { value: opt.dir || '', maxlength: 300, placeholder: opt.dirPlaceholder, autocapitalize: 'off', spellcheck: 'false', 'aria-label': '搜索目录' });
      const errEl = h('div.errbar', { style: 'display:none', role: 'alert' });
      const how = h('div.tip2', { style: 'display:none;margin:8px 20px 0' },
        h('div', '1. 在电脑浏览器打开 pan.quark.cn 并登录'), h('div', '2. 按 F12 打开开发者工具，切到“网络（Network）”，刷新页面'),
        h('div', '3. 点任意一个 drive.quark.cn 的请求，在“请求标头”里找到 Cookie，整行复制'), h('div', '4. 回到手机，粘贴到上面的框里（电脑上复制后可以用微信“文件传输助手”传到手机）'));
      const hint = h('p.tip2', { style: 'margin:4px 20px 0' }, opt.hint, ' ', btn('span', '怎么复制？', () => { how.style.display = how.style.display === 'none' ? '' : 'none'; }, { style: 'color:#0A5BD3;font-weight:600' }));
      return {
        ta, dir, errEl, how, hint,
        fields: [hint, how, h('div.field', { style: 'margin-top:10px' }, h('div', h('small', opt.cookieLabel), ta)),
          h('div.field', { style: 'margin-top:10px' }, h('div', h('small', '搜索目录（可不填，默认整个网盘）'), dir)), errEl],
        fail(e) { errEl.textContent = (e && e.message) || String(e); errEl.style.display = ''; },
        clear() { errEl.style.display = 'none'; },
      };
    }
    function addSheet() {
      const f = cookieForm({ placeholder: '粘贴 Cookie', cookieLabel: 'Cookie', dirPlaceholder: '/夸克网盘/KTV', dir: '', hint: '在电脑浏览器登录夸克网盘，复制 Cookie 粘贴到这里。' });
      let working = false;
      const go1 = btn('btn', '保存并测试', async () => {
        if (working) return;
        const cookie = f.ta.value.trim();
        if (!cookie) { f.fail(new Error('请先粘贴 Cookie')); return; }
        working = true; f.clear(); go1.textContent = '正在验证…'; go1.classList.add('dis');
        try {
          const body = { kind: 'quark', cookie }; const d = f.dir.value.trim(); if (d) body.search_dir = d;
          await api('POST', '/api/netdisk/storages', body, { timeout: 90000 });
          f.ta.value = ''; closeSheet(); toast('夸克网盘已添加，能打开了'); reload();
        } catch (e) { f.fail(e); }   // 失败留在弹层里，输入不清空
        finally { working = false; go1.textContent = '保存并测试'; go1.classList.remove('dis'); }
      }, { style: 'padding:10px;text-align:center' });
      sheet((box) => append(box, h('h3', '添加网盘'),
        h('div.seg2', btn('on', '夸克', null), h('span.dis', '百度 · 稍后支持')),
        f.fields,
        h('div', { style: 'display:grid;grid-template-columns:1fr 2fr;gap:8px;margin:14px 20px 0' }, btn('btn.off', '算了', closeSheet, { style: 'padding:10px;text-align:center' }), go1)));
    }
    function manageSheet(m) {
      const expired = m.status === 'login_expired';
      const cur = dirOf(m);
      const f = cookieForm({ placeholder: expired ? '粘贴新的 Cookie' : '要换登录时才粘贴新的 Cookie，不换就留空', cookieLabel: expired ? '新的 Cookie' : '换登录（可不填）',
        dirPlaceholder: m.path + '/KTV', dir: cur, hint: expired ? '登录过期了。在电脑浏览器重新登录夸克网盘，复制 Cookie 粘贴到这里。' : '搜索目录在找歌页打开这个盘时先进。' });
      let working = false;
      const save = btn('btn', expired ? '重新登录并测试' : '保存', async () => {
        if (working) return;
        const cookie = f.ta.value.trim();
        if (expired && !cookie) { f.fail(new Error('请先粘贴新的 Cookie')); return; }
        let dirVal = f.dir.value.trim().replace(/\/+$/, '');
        if (dirVal && !dirVal.startsWith('/')) dirVal = `${m.path}/${dirVal}`;
        if (dirVal && !(dirVal === m.path || dirVal.startsWith(m.path + '/'))) { f.fail(new Error(`搜索目录要在 ${m.path} 下面`)); return; }
        working = true; f.clear(); save.textContent = '正在验证…'; save.classList.add('dis');
        try {
          if (cookie) await api('PUT', '/api/netdisk/storages/' + encodeURIComponent(m.name), { cookie }, { timeout: 90000 });
          const want = dirVal === m.path ? '' : dirVal;
          if (want !== cur) await putDir(m.name, want);
          f.ta.value = ''; closeSheet(); toast(cookie ? '重新登录好了' : '已保存'); reload();
        } catch (e) { f.fail(e); }
        finally { working = false; save.textContent = expired ? '重新登录并测试' : '保存'; save.classList.remove('dis'); }
      }, { style: 'padding:10px;text-align:center' });
      const del = btn('bigb.gh', '移除这个网盘', async () => {
        const ok = await confirmSheet(`移除“${m.name}”？`, '只是从这个系统里去掉它，网盘里的文件不受影响。已经入库的歌不会删。以后想用要重新添加并粘贴 Cookie。', '移除', true);
        if (!ok) return;
        try { await api('DELETE', '/api/netdisk/storages/' + encodeURIComponent(m.name), undefined, { timeout: 30000 }); toast(`已移除${m.name}`); reload(); }
        catch (e) { toast(e.message, { err: true }); }
      }, { style: 'margin-top:12px;color:#B3261E' });
      sheet((box) => append(box, h('h3', expired ? `${m.name}：重新登录` : m.name), f.fields,
        h('div', { style: 'display:grid;grid-template-columns:1fr 2fr;gap:8px;margin:14px 20px 0' }, btn('btn.off', '算了', closeSheet, { style: 'padding:10px;text-align:center' }), save),
        del));
    }
    // 服务端有检查在跑时立刻回上次结果并标 checking：每 2.5 秒重读，直到检查完或离开本页
    let pollT = null;
    function poll() {
      clearTimeout(pollT);
      pollT = setTimeout(async () => {
        if (!root.isConnected) return;
        try { const x = await api('GET', '/api/netdisk/status'); st = x; S.netdisk = x; S.netdiskAt = Date.now(); changed(); if (x.checking) poll(); }
        catch (e) { poll(); }
      }, 2500);
    }
    onLeave(() => clearTimeout(pollT));
    S.netdisk = null;
    netdiskStatus().then((x) => { if (x.error && x.enabled === false && !('configured' in x)) err = x.error; else { st = x; if (x.checking) poll(); } changed(); });
    netdiskSettings().then((x) => { set = x; changed(); });
  },
};

/* ============================================================ 设置页（设计稿 v5：昵称、网盘、处理中、麦克风、已唱） */
function nameSheet() {
  const inp = h('input', { value: S.name, maxlength: 32, 'aria-label': '你的名字', autocomplete: 'nickname', enterkeyhint: 'done', autocapitalize: 'off' });
  const save = () => { setName(inp.value); closeSheet(); };
  inp.addEventListener('keydown', (e) => { if (e.key === 'Enter') save(); });
  sheet((box) => append(box, h('h3', '你的名字'),
    h('p.tip2', { style: 'margin:0 20px 12px' }, '已点队列里显示“谁点的”用它。只存在这台手机上。'),
    h('div.field', { style: 'margin-bottom:16px' }, h('div', h('small', '名字'), inp)),
    btn('bigb', '保存', save), btn('bigb.gh', '算了', closeSheet, { style: 'margin-top:10px' })));
  setTimeout(() => inp.focus(), 0);
}
/* TV_PKG_BEGIN */
/** 设置页“下载电视安装包”行的状态。r: {pending} | {ok, versionName} | {ok:false, status} */
function tvPkgState(r) {
  if (r.pending) return { text: '检查中', clickable: false };
  if (r.ok) return { text: (r.versionName ? r.versionName + ' ' : '') + '›', clickable: true };
  if (r.status === 404) return { text: '还没有安装包', clickable: false };
  return { text: '检查失败', clickable: true };   // 409 / 网络错误：不知道有没有包，让用户自己点
}
/* TV_PKG_END */
VIEWS.settings = {
  cfg: { tab: 'settings' },
  build(root) {
    const row = (title, sub, right, fn) => tap(h('div.row2', h('div', h('b', title), sub ? h('small', sub) : null), right), fn);
    const chev = () => h('span.nat', '›');
    const nameVal = h('span.nat'), jobsVal = h('span.nat'), ndVal = h('span.nat'), tvVal = h('span.nat', '…');
    // 电视安装包：/api/update/tv 返回前显示“检查中”不可点；404（没放包）不可点；其他失败（409 / 网络）仍可点下载
    const tvRow = h('a.row2.lk.dis', h('div', h('b', '下载电视安装包'), h('small', '给新电视装，或手动升级旧版')), tvVal);
    append(root, header('设置'),
      h('h5', '我'),
      h('div.sec', row('我的名字', '已点队列里显示谁点的', nameVal, nameSheet),
        row('已唱 / 常唱', '这台手机点过的歌', chev(), () => go('#/history'))),
      h('h5', '歌从哪来'),
      h('div.sec', row('网盘', '夸克等；在这里添加、重新登录', ndVal, () => go('#/netdisk')),
        row('处理中的任务', '下载、分离人声、做歌词', jobsVal, () => go('#/jobs'))),
      h('h5', '电视'),
      h('div.sec', tvRow),
      h('h5', '唱歌'),
      h('div.sec', row('麦克风', '当麦、麦克风 / 混响音量', chev(), () => go('#/mic')),
        row('校准延迟', '声音对不上伴奏时调', chev(), () => go('#/calib'))));
    live(() => {
      nameVal.textContent = S.name + ' ›';
      const st = S.stats, n = st ? (st.processing || 0) + (st.pending || 0) : 0;
      jobsVal.textContent = (st && st.failed && !n ? `失败 ${st.failed}` : `${n} 个`) + ' ›';
      const nd = S.netdisk;
      ndVal.textContent = (nd && nd.enabled && nd.reachable ? `${(nd.mounts || []).filter((m) => m.kind !== 'inbox').length} 个盘` : nd && nd.enabled === false ? '未接入' : '') + ' ›';
    });
    refreshStats();
    netdiskStatus().then(() => changed());
    const tvApply = (r) => {
      const st = tvPkgState(r);
      tvVal.textContent = st.text;
      tvRow.classList.toggle('dis', !st.clickable);
      if (st.clickable) { tvRow.setAttribute('href', '/dl/kalaktv-tv.apk'); tvRow.setAttribute('download', 'kalaktv-tv.apk'); }
      else { tvRow.removeAttribute('href'); tvRow.removeAttribute('download'); }
    };
    tvApply({ pending: true });
    api('GET', '/api/update/tv').then((u) => tvApply({ ok: true, versionName: u && u.versionName }), (e) => tvApply({ ok: false, status: e && e.status }));
  },
};

/* ============================================================ 麦克风页（P3 / P3A1）：本包只做界面和调音量，不收音 */
function sliderCard(label, key, fmt, min, max) {
  const val = h('span'), fillI = h('i'), knob = h('u');
  const inp = h('input', { type: 'range', min, max, step: 1, 'aria-label': label });
  let dragging = false, lastSent = 0, sendT = null;
  const show = (v) => { const f = (v - min) / (max - min) * 100; fillI.style.width = f + '%'; knob.style.left = f + '%'; val.textContent = fmt(v); };
  const send = (v) => { lastSent = Date.now(); setSetting(key, key === 'reverb' ? REVERB[v] : v); };
  inp.addEventListener('input', () => {
    dragging = true; const v = Number(inp.value); show(v);
    clearTimeout(sendT);
    if (Date.now() - lastSent >= 150) send(v); else sendT = setTimeout(() => send(v), 150);   // 拖动中节流
  });
  inp.addEventListener('change', () => { clearTimeout(sendT); send(Number(inp.value)); dragging = false; });
  inp.addEventListener('pointerup', () => { dragging = false; });
  inp.addEventListener('touchend', () => { dragging = false; });
  live(() => {
    const st = snap().settings || {};
    let v = st[key];
    if (key === 'reverb') v = Math.max(0, REVERB.indexOf(v));
    if (typeof v !== 'number') v = key === 'reverb' ? 2 : 0;
    if (!dragging) { inp.value = v; show(v); }
    inp.disabled = S.conn !== 'open';
  });
  return h('div.card.sm', h('div.rw', h('span', label), val), h('div.sl', fillI, knob, inp));
}
const REVERB = ['off', 'low', 'mid', 'high'];
const REVERB_NAME = ['关', '低', '中', '高'];
/** 安卓麦克风应用的拉起链接（docs/m3-protocol.md §7）。参数值各自 URL 编码；
 *  server：页面是 HTTP 时用页面来源；页面是 HTTPS 时用 lan_url，没有就用页面来源。
 *  apkUrl 有值才带 browser_fallback_url（没装时 Chrome 转去下载）。 */
function micIntentUrl(cfg, apkUrl) {
  const e = encodeURIComponent;
  const server = location.protocol === 'https:' && cfg && cfg.lan_url ? String(cfg.lan_url).replace(/\/+$/, '') : location.origin;
  const q = `v=1&server=${e(server)}&id=${e(S.cid)}&name=${e(S.name)}`;
  return `intent://open?${q}#Intent;scheme=kalaktv-mic;package=com.kalaktv.mic;` + (apkUrl ? `S.browser_fallback_url=${e(apkUrl)};` : '') + 'end';
}
/* ============================================================ 网页麦克风引擎（docs/m3-protocol.md 第 1–3、8 节）
   挂在页面全局：离开 #/mic 不停，只有点“停止当麦”才停。信令 /ws/signal，WebRTC 两个 DataChannel：
   pcm（不可靠）发音频，ctl（可靠）发 hello / interrupted、收 stats。 */
const WM = {
  phase: 'idle',        // idle | starting | running | error
  error: '', sig: 'closed', peer: 'none', ctl: false, tvOnline: null, timedOut: false,
  stats: null, interrupted: '', level: 0, bars: new Array(11).fill(0),
};
const WX = { ws: null, pc: null, pcm: null, ctlCh: null, stream: null, actx: null, src: null, node: null, mute: null,
  wake: null, retry: 0, retryT: null, offerT: null, levelT: null, peak: 0, blocked: false, watching: false };
function wmChanged() { changed('wm'); }
function wmSet(o) { Object.assign(WM, o); wmChanged(); }
function wxSig(obj) { if (WX.ws && WX.ws.readyState === 1) WX.ws.send(JSON.stringify(obj)); }
function wxCtl(obj) { if (WX.ctlCh && WX.ctlCh.readyState === 'open') WX.ctlCh.send(JSON.stringify(obj)); }

async function wxOpenAudio() {
  // AudioContext 必须在用户手势里创建并 resume（iOS）。采样率不是 48000 就不发。返回 ctx，由流程决定要不要采用。
  const ctx = new AudioContext({ sampleRate: 48000, latencyHint: 0 });
  const resumed = ctx.resume().catch(() => {});
  const bad = sampleRateError(ctx.sampleRate);
  if (bad) { ctx.close().catch(() => {}); throw new Error(bad); }
  try { await ctx.audioWorklet.addModule('pcm-worklet.js?v=429645ce8b'); } catch (e) { ctx.close().catch(() => {}); throw e; }
  await Promise.race([resumed, new Promise((r) => setTimeout(r, 3000))]);   // 没有手势时 resume 可能一直不返回：不卡住，后面按“已中断”处理
  return ctx;
}
async function wxOpenMic(ctx) {
  const stream = await navigator.mediaDevices.getUserMedia({
    audio: { channelCount: 1, echoCancellation: false, noiseSuppression: false, autoGainControl: false }, video: false });
  const mic = { stream };
  try {
    if (ctx.state !== 'running') ctx.resume().catch(() => {});     // 权限弹窗可能让 AudioContext 被挂起；不在手势里也无害，失败走“点一下恢复”
    mic.src = ctx.createMediaStreamSource(stream);
    mic.node = new AudioWorkletNode(ctx, 'pcm-sender', {
      numberOfInputs: 1, numberOfOutputs: 1, channelCount: 1, processorOptions: { batch: 256, sampleRate: ctx.sampleRate } });
    mic.mute = ctx.createGain(); mic.mute.gain.value = 0;      // 接到 destination 让 worklet 持续运转，不出声
    mic.src.connect(mic.node); mic.node.connect(mic.mute); mic.mute.connect(ctx.destination);
  } catch (e) { wxDisposeMic(mic); throw e; }
  return mic;
}
function wxDisposeMic(mic) {
  for (const n of [mic.src, mic.node, mic.mute]) { if (n) { try { n.disconnect(); } catch (e) { /* */ } } }
  if (mic.node) { try { mic.node.port.onmessage = null; mic.node.port.close(); } catch (e) { /* */ } }
  if (mic.stream) mic.stream.getTracks().forEach((t) => { t.onmute = t.onunmute = t.onended = null; t.stop(); });
}
function wxDisposeAudio(ctx) { ctx.onstatechange = null; ctx.close().catch(() => {}); }
/** 把流程确认过的 ctx / mic 挂到全局并接上事件。 */
function wxAdopt(ctx, mic) {
  WX.actx = ctx; ctx.onstatechange = wxCheckInterrupt;
  WX.stream = mic.stream; WX.src = mic.src; WX.node = mic.node; WX.mute = mic.mute;
  WX.node.port.onmessage = wxOnPacket;
  const t = mic.stream.getAudioTracks()[0];
  t.onmute = t.onunmute = t.onended = wxCheckInterrupt;
  if (navigator.wakeLock) navigator.wakeLock.request('screen').then((w) => { WX.wake = w; }, () => {});
}
function wxOnPacket(e) {
  const buf = e.data;
  const v = new Int16Array(buf, 8);
  let pk = 0;
  for (let i = 0; i < v.length; i++) { const a = v[i] < 0 ? -v[i] : v[i]; if (a > pk) pk = a; }
  if (pk > WX.peak) WX.peak = pk;
  const dc = WX.pcm;
  if (WM.interrupted || !dc || dc.readyState !== 'open') return;
  if (dropForBackpressure(dc.bufferedAmount, buf.byteLength)) return;
  try { dc.send(buf); } catch (err) { /* 通道正在关 */ }
}
function wxCheckInterrupt() {
  if (WM.phase !== 'running') return;
  const t = WX.stream && WX.stream.getAudioTracks()[0];
  const why = interruptReason({ hidden: document.visibilityState === 'hidden', ctxState: WX.actx && WX.actx.state,
    trackMuted: !!(t && t.muted), trackEnded: !!(t && t.readyState === 'ended') });
  if (why === WM.interrupted) return;
  const was = !!WM.interrupted;
  WM.interrupted = why;
  if (!!why !== was) wxCtl({ t: 'interrupted', on: !!why });
  wmChanged();
}
function wxWatch() {
  if (WX.watching) return;
  WX.watching = true;
  document.addEventListener('visibilitychange', async () => {
    if (WM.phase !== 'running') return;
    if (document.visibilityState === 'visible') {
      try { if (navigator.wakeLock && (!WX.wake || WX.wake.released)) WX.wake = await navigator.wakeLock.request('screen'); } catch (e) { /* */ }
      try { if (WX.actx && WX.actx.state !== 'running' && WX.actx.state !== 'closed') await WX.actx.resume(); } catch (e) { /* 要用户点一下 */ }
    }
    wxCheckInterrupt();
  });
}

function wxConnectSignal() {
  clearTimeout(WX.retryT);
  const proto = location.protocol === 'https:' ? 'wss' : 'ws';
  const ws = new WebSocket(`${proto}://${location.host}/ws/signal?` + qs({ room: ROOM, role: 'phone', id: S.cid, name: S.name }));
  WX.ws = ws;
  ws.onopen = () => {
    WX.retry = 0; wmSet({ sig: 'open', tvOnline: null });
    clearTimeout(WX.tvT);       // 电视在线时服务端马上发 peer join；1.5 秒没有就当电视不在
    WX.tvT = setTimeout(() => { if (WX.ws === ws && WM.tvOnline === null) wmSet({ tvOnline: false }); }, 1500);
  };
  ws.onmessage = async (ev) => {
    let m; try { m = JSON.parse(ev.data); } catch (e) { return; }
    try {
      if (m.type === 'peer' && m.role === 'tv') {
        if (m.state === 'join') { WM.tvOnline = true; WX.blocked = false; wmChanged(); await wxMakeOffer(); }
        else { WM.tvOnline = false; wxTeardownPeer(); wmChanged(); }
      } else if (m.type === 'answer' && WX.pc) {
        if (m.error) {
          WX.blocked = true; wxTeardownPeer();
          wxFail(new Error(m.error === 'full' ? '电视上的麦克风已满（最多 4 部）。' : '电视端的麦克风功能现在用不了。'), true);
        } else if (m.sdp) await WX.pc.setRemoteDescription({ type: 'answer', sdp: m.sdp });
      } else if (m.type === 'ice' && WX.pc && m.candidate) {
        await WX.pc.addIceCandidate({ candidate: m.candidate, sdpMid: m.sdpMid, sdpMLineIndex: m.sdpMLineIndex });
      }
    } catch (e) { console.error('signal', e); }
  };
  ws.onclose = (ev) => {
    if (ws !== WX.ws || (WM.phase !== 'running' && WM.phase !== 'error')) return;
    wmSet({ sig: 'closed' });
    if (ev.code === 4000 || ev.code === 4001) {       // 被同一 id 顶替 / 房间满：不重连，否则互相顶
      wxFail(new Error(ev.code === 4000 ? '同一台手机在别处也开着麦克风（比如麦克风应用），这里已停止。' : '电视上的麦克风已满（最多 4 部）。'));
      return;
    }
    if (WM.phase === 'running') WX.retryT = setTimeout(wxConnectSignal, backoffMs(WX.retry++));
  };
}
function wxTeardownPeer() {
  clearTimeout(WX.offerT);
  const pc = WX.pc; WX.pc = WX.pcm = WX.ctlCh = null;
  if (pc) { pc.onconnectionstatechange = pc.onicecandidate = null; try { pc.close(); } catch (e) { /* */ } }
  WM.peer = 'none'; WM.ctl = false; WM.stats = null; WM.timedOut = false;
}
async function wxMakeOffer() {
  if (WM.phase !== 'running' || WX.blocked) return;
  wxTeardownPeer();
  const pc = new RTCPeerConnection({ iceServers: [] });     // 局域网直连，不配 STUN/TURN
  WX.pc = pc;
  pc.onicecandidate = (e) => { if (e.candidate && WX.pc === pc) wxSig({ type: 'ice', candidate: e.candidate.candidate, sdpMid: e.candidate.sdpMid, sdpMLineIndex: e.candidate.sdpMLineIndex }); };
  pc.onconnectionstatechange = () => {
    if (WX.pc !== pc) return;
    if (pc.connectionState === 'failed' || pc.connectionState === 'closed') { wxTeardownPeer(); wmChanged(); if (WM.tvOnline) setTimeout(wxMakeOffer, 1000); }
  };
  const pcm = pc.createDataChannel('pcm', { ordered: false, maxRetransmits: 0 });
  pcm.binaryType = 'arraybuffer';
  const ctl = pc.createDataChannel('ctl');
  WX.pcm = pcm; WX.ctlCh = ctl;
  ctl.onopen = () => {
    if (WX.pc !== pc) return;
    clearTimeout(WX.offerT);
    wxCtl({ t: 'hello', v: 1, kind: 'web', name: S.name, frames: 256 });
    if (WM.interrupted) wxCtl({ t: 'interrupted', on: true });
    wmSet({ peer: 'open', ctl: true, timedOut: false });
  };
  ctl.onclose = () => { if (WX.pc === pc) { WM.ctl = false; WM.peer = 'none'; WM.stats = null; wmChanged(); } };
  ctl.onmessage = (ev) => {
    let m; try { m = JSON.parse(ev.data); } catch (e) { return; }
    if (m.t === 'stats') { WM.stats = m; wmChanged(); }
    else if (m.t === 'hello' && m.error === 'version') wxFail(new Error('电视应用和麦克风版本对不上，请更新电视应用。'), true);
  };
  if (WX.node) WX.node.port.postMessage({ t: 'reset' });     // 新 offer 序号从 0 起
  wmSet({ peer: 'connecting', timedOut: false });
  WX.offerT = setTimeout(() => { if (WX.pc === pc && WM.peer !== 'open') wmSet({ timedOut: true }); }, 10000);
  const offer = await pc.createOffer();
  await pc.setLocalDescription(offer);
  wxSig({ type: 'offer', sdp: offer.sdp });
}

function wxLevelTick() {
  const lv = Math.min(1, WX.peak / 32768); WX.peak = 0;
  WM.level = lv;
  WM.bars.shift(); WM.bars.push(lv);
  wmChanged();
}
function wxCloseAll() {
  clearTimeout(WX.retryT); clearInterval(WX.levelT); clearTimeout(WX.offerT); clearTimeout(WX.tvT);
  WX.retry = 0;
  wxTeardownPeer();
  if (WX.ws) { const w = WX.ws; WX.ws = null; w.onclose = null; try { w.close(); } catch (e) { /* */ } }
  try { if (WX.wake) WX.wake.release(); } catch (e) { /* */ }
  WX.wake = null;
  wxCloseAudio();
  WM.stoppedAt = Date.now();      // 刚停下的几秒里，presence 里还留着自己，不要当成“麦克风应用正在用”
  setTimeout(wmChanged, 5200);
}
function wxCloseAudio() {
  if (WX.stream || WX.node) wxDisposeMic({ src: WX.src, node: WX.node, mute: WX.mute, stream: WX.stream });
  if (WX.actx) wxDisposeAudio(WX.actx);
  WX.src = WX.node = WX.mute = WX.stream = WX.actx = null;
}
function wxErrText(e) {
  const n = e && e.name;
  return n === 'NotAllowedError' || n === 'SecurityError' ? '没有麦克风权限。到“设置 → Safari → 麦克风”里允许这个网站，再回来重试。'
    : n === 'NotFoundError' ? '没找到麦克风。' : (e && e.message) || '打不开麦克风。';
}
/** 出错：释放采集和连接（麦克风指示灯灭），回到“重新开始”。 */
function wxFail(e) { WM_FLOW.fail(e); }
const WM_FLOW = makeMicFlow({
  getPhase: () => WM.phase,
  setPhase: (p) => wmSet(p === 'starting' ? { phase: p, error: '', interrupted: '', stats: null, tvOnline: null, bars: new Array(11).fill(0) }
    : p === 'idle' ? { phase: p, error: '', sig: 'closed', interrupted: '', stats: null, tvOnline: null, level: 0, bars: new Array(11).fill(0) }
    : { phase: p }),
  openAudio: wxOpenAudio, openMic: wxOpenMic, disposeAudio: wxDisposeAudio, disposeMic: wxDisposeMic, adopt: wxAdopt,
  needReopen: () => { const t = WX.stream && WX.stream.getAudioTracks()[0]; return !WX.actx || WX.actx.state === 'closed' || !t || t.readyState === 'ended'; },
  swap: (ctx, mic) => { wxCloseAudio(); wxAdopt(ctx, mic); },
  resumeCtx: () => WX.actx.resume(),
  afterReopen: async () => { if (WM.tvOnline) await wxMakeOffer(); },
  release: wxCloseAll,
  onStarted: () => {
    wxWatch();
    WX.levelT = setInterval(wxLevelTick, 100);
    wxConnectSignal();
    wxCheckInterrupt();
  },
  onFail: (e) => { console.error('webmic', e); wmSet({ error: wxErrText(e) }); },
  check: wxCheckInterrupt,
});
function startWebMic() {
  if (!window.isSecureContext || !navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) return WM_FLOW.fail(new Error('这个页面不是安全连接（https），浏览器不让用麦克风。'));
  if (!window.RTCPeerConnection || !window.AudioWorkletNode) return WM_FLOW.fail(new Error('这个浏览器不支持网页收音，请用 Safari。'));
  return WM_FLOW.start();
}
function stopWebMic() { WM_FLOW.stop(); }
/** “采集已中断，点一下恢复”：必须在点击手势里调用。 */
function resumeWebMic() { return WM_FLOW.resume(); }

/** 麦克风页底部：电视上的声音三个滑块 + 校准入口（安卓、网页共用） */
function micSliders(root) {
  append(root,
    sliderCard('麦克风音量', 'mic_volume', (v) => String(v), 0, 100),
    sliderCard('伴奏音量', 'music_volume', (v) => String(v), 0, 100),
    sliderCard('混响', 'reverb', (v) => REVERB_NAME[v] || '中', 0, 3),
    tap(h('div.card.sm', h('div.rw', h('span', '声音对不上伴奏？'), h('span', { style: 'color:var(--accent)' }, '校准延迟 ›'))), () => go('#/calib')));
}
VIEWS.mic = {
  cfg: { dark: true },
  build(root) { return IS_ANDROID && !MIC_ONLY ? buildAndroidMic(root) : buildWebMic(root); },
};
function buildAndroidMic(root) {
  append(root, header('麦克风', { back: '#/queue' }));
  const top = h('div'), dl = h('div');
  append(root, top);
  const circle = h('a.big.sm.go', { href: micIntentUrl(null, null), role: 'button' }, '打开', h('br'), '麦克风应用');
  append(top, circle,
    h('p.mut.center', { style: 'margin-top:12px' }, '用麦克风应用唱，声音直接进电视。', h('br'), '没装的话，点了会先带你去下载。'));
  append(top, dl);
  // 版本号和是否有安装包来自 /api/config；旧服务端没有这个接口（404）就当没有
  api('GET', '/api/config').catch(() => null).then((cfg) => {
    const app = cfg && cfg.mic_app;
    const url = app && app.url ? new URL(app.url, location.origin).href : null;
    circle.setAttribute('href', micIntentUrl(cfg, url));
    if (url) {
      fill(dl, h('a.card.sm.lk', { href: url, download: 'kalaktv-mic.apk' }, h('div.rw', h('span', '还没装？下载安装包'), h('span.ac', (app.version ? app.version + ' ' : '') + '›'))));
    } else {
      fill(dl, h('div.card.sm.off', h('div.rw', h('span', '还没装？下载安装包')), h('div.mut', { style: 'margin-top:2px' }, cfg && cfg.mode === 'hybrid' ? '这版电视应用没带安装包' : '安装包还没放到 NAS 上')));
    }
  });
  append(root, h('h5', { style: 'margin:18px 20px 0;color:var(--m)' }, '电视上的声音（所有人共用）'));
  micSliders(root);
  append(root, h('p.tip', { style: 'margin-top:10px' }, '手机别正对电视喇叭，离远些，不然会啸叫。'));
}
/** iPhone（和其它非安卓）：网页当麦克风。界面按 P3 画板，用现有类名。 */
function buildWebMic(root) {
  if (MIC_ONLY) {
    const status = h('span');
    live(() => { status.textContent = WM.phase === 'running' ? (WM.peer === 'open' ? '已连接' : '连接中…') : '网页麦'; }, 'wm');
    append(root, h('div.hd', h('b', '麦克风'), status));
  } else append(root, header('麦克风', { back: '#/queue' }));
  const uaKind = iosBrowserKind(navigator.userAgent, IS_IOS);
  const top = h('div'), rest = h('div');
  const stopBtn = btn('stop', '停止当麦', stopWebMic);
  append(root, top, rest, stopBtn);
  let cfg = null, cfgLoaded = MIC_ONLY, mode = '', restShown = false, dyn = null;
  if (!MIC_ONLY) api('GET', '/api/config').catch(() => null).then((c) => { cfg = c; cfgLoaded = true; update(); });
  const httpsUrl = () => (cfg && cfg.https_url) || '';
  const bars = h('div.lv.sm', ...WM.bars.map(() => h('i')));
  const tipWeb = h('p.tip', { style: 'margin-top:10px;margin-bottom:0' }, '网页收音，延迟约 0.14 秒（实测）。手机别正对电视喇叭，离远些，不然会啸叫。锁屏或切到别的 App 会断开。');

  function renderTop() {
    dyn = null;
    const hint = (...k) => h('p.mut.center', ...k);
    if (mode === 'loading') fill(top, h('div.big.sm.off', '正在检查…'));
    else if (mode === 'ios_other') {
      const url = httpsUrl() ? secureMicUrl(httpsUrl(), S.cid, S.name) : location.href;
      const copy = btn('bigb.gh', '复制地址', () => copyText(url).then((ok) => toast(ok ? '已复制，到 Safari 里粘贴打开' : '没能复制，请长按上面的地址手动复制')), { style: 'display:block;margin-top:14px' });
      fill(top, h('div.big.sm.off', '请用', h('br'), 'Safari 打开'),
        hint('iPhone 上只有 Safari 能当麦克风。', h('br'), '请用 Safari 打开这一页：'),
        h('div.card.sm', { style: 'word-break:break-all;user-select:all;-webkit-user-select:all' }, url), copy);
    } else if (mode === 'to_https') {
      const go2 = secureMicUrl(httpsUrl(), S.cid, S.name);
      fill(top, h('a.big.sm.go', { href: go2, role: 'button' }, '用安全连接', h('br'), '打开'),
        hint(cfg.https_kind === 'self_signed'
          ? ['会提示“此连接非私人连接”，点“显示详细信息”→“访问此网站”。', h('br'), '请用 Safari 打开。']
          : '网页收音需要安全连接（https），点上面打开。'));
    } else if (mode === 'no_https') {
      fill(top, h('div.big.sm.off', '暂不能用'), hint('网页麦克风需要先配置 HTTPS'));
    } else if (mode === 'occupied') {
      fill(top, h('div.big.sm.off', '麦克风应用', h('br'), '正在用'), hint('这台手机已经在用麦克风应用当麦。', h('br'), '先在应用里停止，再回这里开始。'));
    } else if (mode === 'start') {
      fill(top, tap(h('div.big.sm.go', '开始', h('br'), '当麦'), startWebMic),
        hint('点一下开始。第一次会问你允许用麦克风吗，选“允许”。'));
    } else if (mode === 'error') {
      fill(top, h('div.big.sm.off', '没能开始'), h('p.errbar', WM.error),
        btn('bigb.gh', '重新开始', startWebMic, { style: 'display:block;margin-top:12px' }));
    } else {       // starting | running | interrupted
      const circle = mode === 'interrupted' ? tap(h('div.big.sm.go', '采集已中断', h('br'), '点一下恢复'), resumeWebMic) : h('div.big.sm');
      const why = h('p.mut.center');
      fill(top, circle, bars, why);
      dyn = () => {
        const bi = bars.children;
        for (let i = 0; i < bi.length; i++) bi[i].style.height = Math.max(6, Math.round(Math.sqrt(WM.bars[i]) * 100)) + '%';
        if (mode === 'interrupted') { why.textContent = WM.interrupted; return; }
        const t = micStatusText(WM), short = t.length <= 8;       // 圆圈里放不下长句，长的放到下面一行
        circle.textContent = short ? t : '连接中';
        why.textContent = short ? '' : t;
        circle.classList.toggle('off', WM.sig !== 'open' || WM.peer !== 'open' || !!(WM.stats && WM.stats.state !== 'live'));
      };
    }
    if (dyn) dyn();
  }
  function update() {
    const m = webMicMode({ uaKind, secure: window.isSecureContext && location.protocol === 'https:', cfgLoaded, httpsUrl: httpsUrl(), wm: WM,
      occupied: micOccupied(snap().presence.mics, S.cid, WM.stoppedAt, Date.now()) });
    if (m !== mode) { mode = m; renderTop(); }
    else if (dyn) dyn();
    const showRest = ['start', 'starting', 'running', 'interrupted', 'error', 'occupied'].includes(mode);
    if (showRest !== restShown) {
      restShown = showRest;
      if (showRest) { fill(rest); if (!MIC_ONLY) micSliders(rest); append(rest, tipWeb); } else fill(rest);
    }
    stopBtn.style.display = mode === 'running' || mode === 'interrupted' || mode === 'starting' ? '' : 'none';
  }
  live(update, 'wm');
}
async function copyText(t) {
  try { await navigator.clipboard.writeText(t); return true; } catch (e) { /* 退回 execCommand */ }
  try {
    const ta = h('textarea', { style: 'position:fixed;opacity:0' }); ta.value = t; document.body.append(ta);
    ta.select(); ta.setSelectionRange(0, t.length);
    const ok = document.execCommand('copy'); ta.remove(); return ok;
  } catch (e) { return false; }
}

/* ============================================================ P6 延迟校准（只做界面，数值存本机） */
VIEWS.calib = {
  cfg: { dark: true },
  build(root) {
    let v = Number(LS.get('micOffset', 0)) || 0;
    const num = h('div.num'), val = h('span'), fillI = h('i'), knob = h('u');
    const inp = h('input', { type: 'range', min: -100, max: 100, step: 1, value: v, 'aria-label': '麦克风对齐' });
    const show = () => {
      fill(num, (v > 0 ? '+' : '') + v + ' ', h('small', 'ms'));
      val.textContent = v + ' ms';
      const f = (v + 100) / 2; fillI.style.width = f + '%'; knob.style.left = f + '%';
    };
    inp.addEventListener('input', () => { v = Number(inp.value); show(); });
    const backBtn = btn('span', '‹ 返回', () => back('#/mic'));
    append(root, h('div.hd', h('b', '校准延迟'), backBtn),
      h('p.tip2', { style: 'margin-top:0' }, '电视会连续“哒哒哒”。对着手机拍手跟上节拍，听电视里的拍手声是早了还是晚了，再用下面的滑块对齐。'),
      h('div.cal', h('div.ref', '现在的偏移'), num, h('div.ref', '网页收音实测约 140 ms；目标 ≤ 80 ms')),
      h('div.card', { style: 'margin-top:20px' }, h('div.rw', h('span', '麦克风对齐'), val), h('div.sl', fillI, knob, inp), h('div.ticks', h('span', '−100'), h('span', '0'), h('span', '+100'))),
      h('div', { style: 'height:22px' }),
      btn('bigb.gh', '播放节拍（电视出声 + 闪屏）', () => toast('电视端还没有节拍功能，这一版只能先存数值')),
      btn('bigb', '保存', () => { LS.set('micOffset', v); toast('已保存在这台手机上（麦克风功能做好后生效）'); }, { style: 'margin-top:10px' }),
      btn('span', '恢复默认 0 ms', () => { v = 0; inp.value = 0; show(); }, { style: 'display:block;text-align:center;margin-top:14px;font-size:13px;color:var(--m)' }),
      h('p.tip2', '每部手机单独存。换手机或换收音方式后要重校。'));
    show();
  },
};

/* ============================================================ P0A / P0B 扫码落地 */
const LOGO = '<svg viewBox="0 0 100 100" aria-hidden="true"><rect x="31" y="10" width="38" height="54" rx="19" fill="currentColor"/><path d="M45 27v20l17-10z" fill="var(--bg)"/><path d="M20 44a30 30 0 0 0 60 0" fill="none" stroke="var(--accent)" stroke-width="8" stroke-linecap="round"/><path d="M50 74v12M36 88h28" fill="none" stroke="var(--accent)" stroke-width="8" stroke-linecap="round"/></svg>';
function logo(ok) {
  const el = h('div.lg', { style: ok ? 'color:#14213D;--bg:#EEF2F6;--accent:#0A5BD3' : 'color:#8C97AB;--bg:#EEF2F6;--accent:#8C97AB' });
  el.innerHTML = LOGO;   // 固定的本地常量，不含任何外部文本
  return el;
}
VIEWS.welcome = {
  cfg: {},
  build(root) {
    const body = h('div');
    append(root, body);
    const input = h('input', { value: S.name, maxlength: 32, 'aria-label': '你的名字', autocomplete: 'nickname', enterkeyhint: 'done' });
    input.addEventListener('change', () => setName(input.value));
    input.addEventListener('keydown', (e) => { if (e.key === 'Enter') input.blur(); });
    input.addEventListener('blur', () => { setName(input.value); input.value = S.name; });
    const field = h('div.field', { style: 'margin-bottom:14px' }, h('div', h('small', '你的名字（队列里显示谁点的）'), input), btn('span', '改', () => { input.focus(); input.select(); }, { style: 'color:#0A5BD3;font-weight:600;padding-left:10px' }));
    const status = h('p', { style: 'font-size:22px;font-weight:700;margin:2px 0 26px' }), sub = h('p', { style: 'color:#56607A' });
    const ok = h('div', h('div', { style: 'height:calc(64px + env(safe-area-inset-top,0px))' }),
      h('div.center', logo(true), h('h2', { style: 'margin:12px 0 4px;font-size:26px' }, 'Kala', h('span', { style: 'color:#0A5BD3' }, 'KTV')), sub, status),
      connBar(), field,
      btn('bigb', '开始点歌', () => { setName(input.value); LS.set('onboarded', true); go('#/pick'); }),
      h('p.tip2', { style: 'color:#56607A;margin-top:22px;text-align:left' }, '点歌直接用网页，不用装 App。', h('br'), '想用手机当麦克风时：安卓会提示安装麦克风应用，iPhone 直接用网页。', h('br'), '家里自用，不需要登录。'));
    const tries = h('p', { style: 'color:#56607A;margin-bottom:22px' });
    const fail = h('div', h('div', { style: 'height:calc(64px + env(safe-area-inset-top,0px))' }),
      h('div.center', logo(false), h('h2', { style: 'margin:12px 0 4px;font-size:24px' }, '连不上电视'), tries),
      h('div.list', { style: 'padding-top:0' },
        h('div.it', { style: 'grid-template-columns:1fr' }, h('div', h('b', '手机和电视在同一个 Wi‑Fi 吗？'), h('small', '别用流量，也别连访客网络'))),
        h('div.it', { style: 'grid-template-columns:1fr' }, h('div', h('b', '电视上的 KalaKTV 开着吗？'), h('small', '回到待机页，二维码是亮的才行'))),
        h('div.it', { style: 'grid-template-columns:1fr' }, h('div', h('b', 'NAS 开着吗？'), h('small', '电视右上角会显示“曲库 xx 首”，没有就是没连上')))),
      btn('bigb', '再试一次', () => WS.now(), { style: 'margin-top:20px' }),
      btn('bigb.gh', '重新扫码', () => toast('用手机相机重新扫一下电视上的二维码'), { style: 'margin-top:10px' }));
    live(() => {
      const failing = !S.everOpen && S.fails >= 3;
      if (failing) { tries.textContent = `试了 ${S.fails} 次，没有回应，还在后台重试`; if (body.firstChild !== fail) fill(body, fail); return; }
      if (body.firstChild !== ok) fill(body, ok);
      if (S.conn === 'open') {
        sub.textContent = '已连上';
        const tv = snap().presence.tv;
        fill(status, '客厅电视　', h('span', { style: `color:${tv ? '#137333' : '#B3261E'};font-size:15px` }, tv ? '● 在线' : '○ 没开'));
      } else { sub.textContent = '正在连接…'; fill(status, '客厅电视'); }
      if (document.activeElement !== input) input.value = S.name;
    });
  },
};

/* ============================================================ 启动 */
document.addEventListener('touchstart', () => {}, { passive: true });
// 旧版 iOS Safari（14.0 及以下）flex 容器不认 gap：量一下，不支持就让样式表改用外边距（.nofg）
(function () {
  const d = h('div', { style: 'display:flex;flex-direction:column;row-gap:1px;position:absolute;visibility:hidden' }, h('div'), h('div'));
  document.body.append(d);
  if (d.scrollHeight !== 1) document.documentElement.classList.add('nofg');
  d.remove();
})();   // iOS Safari 要有 touchstart 监听 :active 按下效果才生效
render();
WS.connect();
