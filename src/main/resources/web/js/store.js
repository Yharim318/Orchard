// Connection to Orchard speakers, live player state and the Apple Music API proxy.
import { toast, store as persist } from './util.js';
import {
  authorization, target as signedTarget, utf8, b64url, unb64url, hmac, xor, randomBytes, x25519, X25519_BASE, confirmCode,
} from './sig.js';

export const isHostApp = new URLSearchParams(location.search).has('host');

// The Orchard app window runs at https://music.apple.com/orchard/ (so Apple's player inside it is same-site and
// sign-in works). Orchard itself answers every request under /orchard; events are pushed in over DevTools.
// The Android app works the same way (its page can't reach plain-HTTP addresses either): its requests go to Java
// over a private channel and events are pushed in (android/…/ui-bridge.js sets __orchardAndroid), at the root path.
// Phones and other browsers use the plain local address and Server-Sent Events.
const APP_WINDOW = location.hostname === 'music.apple.com';
export const HOST_PROXY = APP_WINDOW || !!window.__orchardAndroid;
export const ROOT = APP_WINDOW ? '/orchard' : '';

export const S = {
  info: null,          // the Orchard instance that served this page
  speaker: null,       // the speaker we are controlling { id, name }
  speakerBase: '',     // '' = the server that served this page, otherwise http://ip:port
  state: { ready: false },
  stateAt: performance.now(),
  speakers: [],
  devices: [],
  connected: false,
};

const listeners = new Set();
export function subscribe(fn) { listeners.add(fn); return () => listeners.delete(fn); }
function notify(kind) {
  for (const fn of listeners) {
    try { fn(kind); } catch (e) { console.error(e); }
  }
}

// Goes into Apple API paths; another speaker supplies it, so only a two-letter country code is accepted.
export const sf = () => (/^[a-z]{2}$/i.test(S.state.storefront || '') ? S.state.storefront.toLowerCase() : 'us');

/** Current playback position, interpolated between server updates. */
export function positionNow() {
  const s = S.state;
  let p = s.position || 0;
  if (s.isPlaying) p += (performance.now() - S.stateAt) / 1000;
  const d = s.duration || (s.item && s.item.duration) || 0;
  return d ? Math.min(p, d) : p;
}

let shown = { item: null, pos: 0 };

/**
 * positionNow() for what's on screen (progress bars, lyrics). Each report from the speaker restarts the estimate
 * and can land a little behind it (delivery takes a moment); stepping back by that fraction of a second made the
 * lyrics flick back to the previous line and forward again. While playing, small backward steps are held until
 * the clock catches up; real jumps (a seek, another song) show at once.
 */
export function displayPosition() {
  const s = S.state;
  const p = positionNow();
  const item = s.item ? s.item.id : null;
  if (s.isPlaying && item === shown.item && p < shown.pos && shown.pos - p < 1.5) return shown.pos;
  shown = { item, pos: p };
  return p;
}

// ------------------------------------------------------------------ device identity

export function deviceId() {
  let id = persist('orchard.deviceId');
  if (!id) {
    id = (crypto.randomUUID ? crypto.randomUUID() : String(Math.random()).slice(2));
    persist('orchard.deviceId', id);
  }
  return id;
}

export function deviceKind() {
  const ua = navigator.userAgent;
  if (isHostApp) return 'app';
  if (/iPad|Tablet/i.test(ua) || (/Macintosh/.test(ua) && navigator.maxTouchPoints > 1)) return 'tablet';
  if (/Mobi|iPhone|Android/i.test(ua)) return 'phone';
  return 'computer';
}

export function deviceName() {
  const custom = persist('orchard.deviceName');
  if (custom) return custom;
  const ua = navigator.userAgent;
  if (isHostApp) return S.info ? S.info.hostname : 'This computer';
  const os = /iPhone/.test(ua) ? 'iPhone' : /iPad/.test(ua) || (/Macintosh/.test(ua) && navigator.maxTouchPoints > 1) ? 'iPad'
    : /Android/.test(ua) ? 'Android' : /Windows/.test(ua) ? 'Windows' : /Mac OS/.test(ua) ? 'Mac'
      : /CrOS/.test(ua) ? 'Chromebook' : /Linux/.test(ua) ? 'Linux' : 'Device';
  const br = /Edg\//.test(ua) ? 'Edge' : /OPR\//.test(ua) ? 'Opera' : /Firefox\//.test(ua) ? 'Firefox'
    : /CriOS|Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Browser';
  return `${os} · ${br}`;
}

// ------------------------------------------------------------------ access (pairing)

// Orchard only answers devices paired by the Apple Music account signed in on that computer (see Access.java).
// The Orchard window on that computer needs no key. Other devices get one by scanning the QR code in the Orchard
// window, or by asking and being allowed there; it works with every computer linked to the same account.
// The key itself is never sent: each request is signed with it (sig.js), so someone else on the network can't
// learn it or reuse a request.
const KEY_STORE = 'orchard.key';

export const deviceKey = () => (HOST_PROXY ? null : persist(KEY_STORE));

export function setDeviceKey(key) {
  persist(KEY_STORE, key || '');
}

// How far each Orchard computer's clock is from ours (ms), learned from a refused request: signatures carry the time.
const skew = new Map();

function bodyBytes(body) {
  if (body == null) return new Uint8Array(0);
  if (typeof body === 'string') return utf8(body);
  throw new Error('Orchard requests send text bodies only');
}

/** Headers for one request: this device's id and a signature of exactly this request (none in the Orchard window). */
function signedHeaders(url, opts) {
  const key = deviceKey();
  if (!key) return opts.headers || {};
  const u = new URL(url, location.href);
  const auth = authorization(key, opts.method || 'GET', signedTarget(u.pathname, u.search.slice(1)),
    bodyBytes(opts.body), Date.now() + (skew.get(u.origin) || 0));
  return { ...(opts.headers || {}), 'X-Orchard-Device': deviceId(), 'X-Orchard-Auth': auth };
}

/** The same in the address, for requests that can't send headers (EventSource): a URL that works once. */
function signedUrl(url) {
  const key = deviceKey();
  if (!key) return url;
  const u = new URL(url, location.href);
  const auth = authorization(key, 'GET', signedTarget(u.pathname, u.search.slice(1)), new Uint8Array(0),
    Date.now() + (skew.get(u.origin) || 0));
  return `${url}${url.includes('?') ? '&' : '?'}od=${encodeURIComponent(deviceId())}&oa=${encodeURIComponent(auth)}`;
}

/** fetch() to an Orchard computer, signed with this device's key. */
export async function orchardFetch(url, opts = {}) {
  const res = await fetch(url, { ...opts, headers: signedHeaders(url, opts) });
  if (res.status !== 401 || !deviceKey()) return res;
  // Refused: maybe this device's clock is off. The answer carries the computer's time; try once more with it.
  const data = await res.clone().json().catch(() => null);
  const origin = new URL(url, location.href).origin;
  if (!data || typeof data.time !== 'number') return res;
  const offset = data.time - Date.now();
  if (Math.abs(offset - (skew.get(origin) || 0)) < 60000) return res;
  skew.set(origin, offset);
  return fetch(url, { ...opts, headers: signedHeaders(url, opts) });
}

// ------------------------------------------------------------------ HTTP

async function http(url, opts = {}) {
  const res = await orchardFetch(url, opts);
  if (res.status === 401 && !HOST_PROXY) {
    // Not (or no longer) paired: e.g. the computer signed out of Apple Music, which forgets every device.
    if (!S.unpaired) { S.unpaired = true; notify('unpaired'); }
  }
  const text = await res.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch (e) { /* not JSON */ }
  if (!res.ok) {
    const apple = data && data.errors && data.errors[0];
    const msg = (data && data.error) || (apple && (apple.detail || apple.title)) || `Request failed (${res.status})`;
    const err = new Error(msg);
    err.status = res.status;
    throw err;
  }
  return data;
}

// ------------------------------------------------------------------ Apple Music API (cached)
// Every successful GET is kept, in memory for this session and in IndexedDB ('orchard-cache') for the next one.
// Pages then draw at once from the last copy: on a slow connection, while Apple Music is still starting, even
// offline. A copy that's more than a moment old is fetched again in the background. If Apple's answer changed,
// a 'data-updated' event makes the page and the sidebar redraw quietly. Reads of your library made after an edit
// (amWrite) ask Apple first, so an edit never shows old data; the old copy is only a fallback then.
// Errors are never kept. Signing out forgets your library's copies (catalog pages are the same for everyone).

const RECHECK_ME_MS = 30 * 1000;             // your library, recently played, ratings…
const RECHECK_CATALOG_MS = 10 * 60 * 1000;   // Apple's catalog (the Orchard server keeps it this long too)
const FORGET_MS = 60 * 24 * 3600 * 1000;     // copies not refreshed for 60 days are dropped
const mem = new Map();       // path -> { at, text }
const inflight = new Map();  // path -> { p: Promise<text>, started }
let lastWriteAt = 0;
// Parts of the library changed elsewhere (another device or computer; 'change' events): path prefix -> when.
// Copies under such a prefix made before that are fetched again before being shown, like after a local edit.
const changedAt = new Map();
function editedSince(path) {
  let t = lastWriteAt;
  for (const [prefix, at] of changedAt) if (at > t && path.startsWith(prefix)) t = at;
  return t;
}
const isMine = (path) => !path.startsWith('/v1/catalog/');

let apiDbp = null;
function apiDb() {
  if (!apiDbp) {
    apiDbp = new Promise((resolve) => {
      try {
        const req = indexedDB.open('orchard-cache', 1);
        req.onupgradeneeded = () => req.result.createObjectStore('api');
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => resolve(null);
        req.onblocked = () => resolve(null);
      } catch (e) { resolve(null); }
    });
  }
  return apiDbp;
}

/** A saved copy, or null. Never waits long: slow storage must not make pages slower than the network. */
async function diskGet(path) {
  const d = await Promise.race([apiDb(), new Promise((r) => setTimeout(() => r(null), 400))]);
  if (!d) return null;
  return new Promise((resolve) => {
    const t = setTimeout(() => resolve(null), 400);
    try {
      const req = d.transaction('api', 'readonly').objectStore('api').get(path);
      req.onsuccess = () => { clearTimeout(t); const v = req.result; resolve(v && typeof v.text === 'string' ? v : null); };
      req.onerror = () => { clearTimeout(t); resolve(null); };
    } catch (e) { clearTimeout(t); resolve(null); }
  });
}

async function diskWrite(fn) {
  const d = await apiDb();
  if (!d) return;
  try { fn(d.transaction('api', 'readwrite').objectStore('api')); } catch (e) { /* quota or closed */ }
}

/** Drops copies matching `drop(path, entry)` from memory and disk. */
function forget(drop) {
  for (const [p, v] of mem) if (drop(p, v)) mem.delete(p);
  diskWrite((st) => {
    const req = st.openCursor();
    req.onsuccess = () => {
      const c = req.result;
      if (!c) return;
      if (drop(c.key, c.value || {})) c.delete();
      c.continue();
    };
  });
}

// Old copies go once per start, a little after startup so they don't compete with the first page.
setTimeout(() => forget((p, v) => !(v.at > Date.now() - FORGET_MS)), 20000);

/** Resolves when the speaker reports Apple Music ready, or after `ms`. */
function readyOrAfter(ms) {
  return new Promise((resolve) => {
    let un = () => {};
    const done = () => { clearTimeout(t); un(); resolve(); };
    const t = setTimeout(done, ms);
    un = subscribe((kind) => { if (kind === 'state' && S.state.ready) done(); });
  });
}

/**
 * Fetches from Apple and keeps the answer. Waits while Apple Music starts. Joins a request for the same path
 * that's already on its way, unless that one started before `notBefore`. A copy is dated by when its request
 * started, so an answer that may predate an edit never counts as newer than the edit.
 */
function fetchFresh(path, notBefore = 0) {
  const running = inflight.get(path);
  if (running && running.started >= notBefore) return running.p;
  const started = Date.now();
  const p = (async () => {
    for (let wait = 1000; ; wait = Math.min(wait * 2, 10000)) {
      try {
        const data = await http(ROOT + '/api/am?path=' + encodeURIComponent(path));
        const entry = { at: started, text: JSON.stringify(data) };
        if (isMine(path) && signedOut()) return entry.text; // don't keep anything while signed out
        const cur = mem.get(path);
        if (!cur || !(cur.at > started)) { // a newer request may have answered first: keep the newest
          mem.set(path, entry);
          diskWrite((st) => st.put(entry, path));
        }
        return entry.text;
      } catch (e) {
        if (e.status === 404) forget((p2) => p2 === path); // gone (e.g. an emptied playlist): drop the copy
        // 503 = Apple Music is still starting: wait for it instead of failing the page.
        if (e.status !== 503 || S.state.offline) throw e;
        await readyOrAfter(wait);
      }
    }
  })();
  const own = { p, started };
  inflight.set(path, own);
  const done = () => { if (inflight.get(path) === own) inflight.delete(path); };
  p.then(done, done);
  return p;
}

let updatedTimer = 0;
function recheck(path, oldText) {
  if (inflight.has(path)) return;
  const changed = () => {
    clearTimeout(updatedTimer);
    updatedTimer = setTimeout(() => document.dispatchEvent(new CustomEvent('data-updated')), 300);
  };
  fetchFresh(path).then((text) => { if (text !== oldText) changed(); }, (e) => { if (e.status === 404) changed(); });
}

/** GET from the Apple Music API (through the Orchard server that served this page). `fresh` skips the cache. */
export async function am(path, { fresh = false } = {}) {
  const mine = isMine(path);
  let hit = fresh || (mine && signedOut()) ? null : mem.get(path);
  if (!hit && !fresh && !(mine && signedOut())) {
    hit = await diskGet(path);
    if (hit) hit.disk = true; // from an earlier run: your library is checked again once in this one
  }
  if (!hit) return JSON.parse(await fetchFresh(path));
  mem.set(path, hit);
  const edited = mine ? editedSince(path) : 0;
  if (mine && hit.at < edited) {
    // Changed here since this copy was made: ask Apple first; the copy is only for when Apple can't be reached.
    try {
      return JSON.parse(await fetchFresh(path, edited));
    } catch (e) {
      if (e.status && e.status < 500) throw e;
      return JSON.parse(hit.text);
    }
  }
  if ((mine && hit.disk) || Date.now() - hit.at > (mine ? RECHECK_ME_MS : RECHECK_CATALOG_MS)) {
    hit.disk = false;
    recheck(path, hit.text);
  }
  return JSON.parse(hit.text); // a new object each time: pages may change what they're given
}

/**
 * For the warm-up (warmup.js): makes sure `path` is cached, fetching it only if there's no copy or the copy is
 * older than `maxAgeMs`. Fills the cache quietly (no redraws) and returns the data, or null when Apple has
 * nothing there (404).
 */
export async function prefetch(path, maxAgeMs) {
  if (isMine(path) && signedOut()) return null;
  let hit = mem.get(path);
  if (!hit) {
    hit = await diskGet(path);
    if (hit) hit.disk = true; // am() still checks it again once when a page shows it
  }
  if (hit && !(isMine(path) && hit.at < editedSince(path)) && Date.now() - hit.at < maxAgeMs) {
    if (!mem.has(path)) mem.set(path, hit);
    return JSON.parse(hit.text);
  }
  try {
    return JSON.parse(await fetchFresh(path));
  } catch (e) {
    if (e.status === 404) return null;
    throw e;
  }
}

export async function amWrite(method, path, body) {
  lastWriteAt = Date.now();
  try {
    return await http(ROOT + '/api/am', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      // origin: this device made the change, so the 'change' event it causes is skipped here (shown already).
      body: JSON.stringify({ method, path, body, origin: deviceId() }),
    });
  } finally {
    lastWriteAt = Date.now(); // reads that started during the write may have kept the old answer
  }
}

// ------------------------------------------------------------------ signed in (for browsing while Apple Music starts)

const SIGNED_IN_KEY = 'orchard.signedIn';
let wasSignedIn = persist(SIGNED_IN_KEY) === true;
const signedOut = () => !!(S.state.ready && !S.state.authorized);

/**
 * Whether the library and pages can be shown: signed in, or (while Apple Music is still starting) signed in
 * last time, in which case pages draw from the cache and anything not cached waits for Apple Music.
 */
export const browsable = () => (S.state.ready ? !!S.state.authorized : wasSignedIn);

/** Apple Music is still starting, but the last session was signed in: the UI is usable from the cache. */
export const warmStart = () => !S.state.ready && wasSignedIn && !S.state.offline;

let forgotMine = false;
function noteSignIn() {
  if (!S.state.ready) return;
  const now = !!S.state.authorized;
  if (now !== wasSignedIn) { wasSignedIn = now; persist(SIGNED_IN_KEY, now); }
  if (now) forgotMine = false;
  else if (!forgotMine) { forgotMine = true; forget((p) => isMine(p)); }
}

/** Sends a player command to the active speaker. */
export async function cmd(c, { quiet = false } = {}) {
  try {
    const s = await speakerRequest('/api/cmd', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(c),
    });
    // Not proof of a held change: the reply can be taken before the speaker's player has caught up.
    if (s) setState(s);
    return s;
  } catch (e) {
    releaseHeld(true); // the change didn't happen: show the speaker's real state again
    if (!quiet) toast(e.message);
    throw e;
  }
}

/** A request to the speaker being controlled (this computer, or another Orchard speaker at `base`). */
function speakerRequest(path, opts = {}, base = S.speakerBase) {
  if (!base) return http(ROOT + path, opts);
  // The app window can't reach plain-HTTP addresses directly: Orchard forwards to the (known) speaker for it.
  if (HOST_PROXY) return http(ROOT + path, { ...opts, headers: { ...(opts.headers || {}), 'X-Orchard-Peer': base } });
  return http(base + path, opts);
}

/** What a speaker in S.speakers is doing ({ isPlaying, item, … }), or null if it doesn't answer within `ms`. */
export function peekState(sp, ms = 4000) {
  if (!sp) return Promise.resolve(null);
  if (sp.base === S.speakerBase && S.connected && S.state.ready) return Promise.resolve(S.state);
  return Promise.race([
    speakerRequest('/api/state', {}, sp.base).catch(() => null),
    new Promise((resolve) => setTimeout(() => resolve(null), ms)),
  ]);
}

// The device this page runs on, when it is an Orchard speaker itself (the Orchard window, the Android app):
// its own player, even while the page controls another speaker. A phone's browser isn't a speaker.
export const localSpeaker = () => HOST_PROXY;

/** This device's own player state (its sound outputs…), whichever speaker the page controls. */
export const localState = () => (S.speakerBase ? http(ROOT + '/api/state') : Promise.resolve(S.state));

/** A command for this device's own player (e.g. which sound output it uses), not the speaker being controlled. */
export async function localCmd(c) {
  const s = await http(ROOT + '/api/cmd', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(c),
  });
  if (!S.speakerBase && s) setState(s);
  return s;
}

/** Songs [start, start+count) of the speaker's queue: { rev, position, total, start, items }. */
export const queuePage = (start, count) => speakerRequest(`/api/queue?start=${start}&count=${count}`);

export const post = (path, body) => speakerRequest(path, {
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(body || {}),
});

/*
 * Values the user just changed (play/pause, shuffle, a seek…). The speaker can still send reports from before
 * the change arrived, and command replies (HTTP) and events (stream) can overtake each other; without this,
 * pausing would flash play → pause → play. A held value overrides any report that disagrees with it until the
 * speaker confirms it, plus a short grace period for older reports still on their way (on a phone over Wi-Fi
 * those can take seconds). It's dropped when the song changes, the command fails, or after HOLD_MS.
 */
const expected = new Map(); // key → {value, at, until, item, confirmed}
const HOLD_MS = 8000;  // longest wait for a confirmation (the engine gives up on a command after 6 s)
const GRACE_MS = 1000; // after the confirmation, keep ignoring stale reports this long
const HELD = new Set(['isPlaying', 'shuffle', 'repeat', 'volume', 'position']); // not the queue: its edits confirm differently
const reported = {};   // the speaker's own latest value for each held key, shown again when a hold ends
let releaseTimer = null;

/** Optimistic local update so controls feel instant; the speaker's next event confirms it. */
export function patchState(partial) {
  if ('position' in partial || 'isPlaying' in partial) {
    S.state.position = positionNow();
    S.stateAt = performance.now();
  }
  const now = performance.now();
  const item = S.state.item ? S.state.item.id : null;
  for (const [k, value] of Object.entries(partial)) {
    if (HELD.has(k)) expected.set(k, { value, at: now, until: now + HOLD_MS, item, confirmed: false });
  }
  Object.assign(S.state, partial);
  scheduleRelease();
  notify('state');
}

function agrees(k, e, s, now) {
  if (k === 'position') {
    // A seek: reports within 2 s of where it should be by now count; older ones still show the old spot.
    const playing = expected.has('isPlaying') ? expected.get('isPlaying').value : s.isPlaying;
    return Math.abs((s.position || 0) - (e.value + (playing ? (now - e.at) / 1000 : 0))) <= 2;
  }
  if (k === 'volume') return Math.abs((s.volume ?? 1) - e.value) < 0.005;
  return s[k] === e.value;
}

function holdExpected(s) {
  const now = performance.now();
  const item = s.item ? s.item.id : null;
  for (const k of HELD) if (k !== 'position' && k in s) reported[k] = s[k];
  for (const [k, e] of expected) {
    if (now > e.until || e.item !== item) { expected.delete(k); continue; }
    if (agrees(k, e, s, now)) {
      if (!e.confirmed) { e.confirmed = true; e.until = Math.min(e.until, now + GRACE_MS); }
    } else if (k === 'position') {
      const playing = expected.has('isPlaying') ? expected.get('isPlaying').value : s.isPlaying;
      s.position = e.value + (playing ? (now - e.at) / 1000 : 0);
    } else {
      s[k] = e.value;
    }
  }
  scheduleRelease();
}

/** Ends holds that ran out (all of them with `all`); unconfirmed ones show what the speaker last reported. */
function releaseHeld(all = false) {
  const now = performance.now();
  const item = S.state.item ? S.state.item.id : null;
  let changed = false;
  for (const [k, e] of expected) {
    if (!all && now < e.until) continue;
    expected.delete(k);
    // A confirmed value stands (reports after it were stale ones); an unconfirmed one gives way to the speaker.
    if (!e.confirmed && k !== 'position' && e.item === item && k in reported && S.state[k] !== reported[k]) {
      S.state[k] = reported[k];
      changed = true;
    }
  }
  scheduleRelease();
  if (changed) notify('state');
}

function scheduleRelease() {
  clearTimeout(releaseTimer);
  releaseTimer = null;
  if (!expected.size) return;
  const next = Math.min(...[...expected.values()].map((e) => e.until));
  releaseTimer = setTimeout(() => releaseHeld(), Math.max(0, next - performance.now()) + 5);
}

function setState(s) {
  holdExpected(s);
  const prevQueue = S.state.queue;
  S.state = s;
  if (!s.queue && prevQueue && !S.switched) S.state.queue = prevQueue;
  S.switched = false;
  S.stateAt = performance.now();
  noteSignIn();
  notify('state');
}

// ------------------------------------------------------------------ live connection

let es = null;
let failures = 0;

// A speaker address must be http://<IP>:<port>: speaker lists can be relayed from another speaker, and the address
// is where this page then sends commands and opens its event stream.
const SPEAKER_URL = /^http:\/\/(\d{1,3}(\.\d{1,3}){3}|\[[0-9a-f:.]+\]):\d{1,5}$/i;

export function normalizeSpeakers(list) {
  return (Array.isArray(list) ? list : []).filter((sp) => sp && typeof sp === 'object').map((sp) => ({
    ...sp,
    base: S.info && sp.id === S.info.id ? '' : sp.self ? S.speakerBase : SPEAKER_URL.test(sp.url || '') ? sp.url : null,
  })).filter((sp) => sp.base !== null);
}

// ------------------------------------------------------------------ changes made elsewhere

/** Which cached library areas a change to `path` can affect. */
function affectedBy(path) {
  if (path.startsWith('/v1/me/ratings/')) return ['/v1/me/ratings', '/v1/me/library/playlists']; // + "Favorite Songs"
  if (path.startsWith('/v1/me/library/playlists')) return ['/v1/me/library/playlists'];
  if (path.startsWith('/v1/me/library')) return ['/v1/me/library'];
  return ['/v1/me/'];
}

/**
 * A 'change' event: { kind: 'library', method, path, by } or { kind: 'artwork', playlist, version, by }.
 * Fires a 'remote-change' DOM event (hearts and pictures update from it at once), then redraws the sidebar and
 * the page from Apple. Apple's library can take a few seconds to reflect an edit, so that happens twice.
 */
function onChange(d) {
  if (!d || typeof d !== 'object' || (d.by && d.by === deviceId())) return; // our own: shown already
  document.dispatchEvent(new CustomEvent('remote-change', { detail: d }));
  if (d.kind !== 'library' || typeof d.path !== 'string') return;
  // A favorite only changes hearts (updated in place from 'remote-change') and the Favorite Songs playlist:
  // nothing else is redrawn for it ('favorites-changed' lets that playlist's page refresh itself).
  const favorite = d.path.startsWith('/v1/me/ratings/');
  for (const ms of [600, 6000]) {
    setTimeout(() => {
      const now = Date.now();
      affectedBy(d.path).forEach((prefix) => changedAt.set(prefix, now));
      document.dispatchEvent(new CustomEvent(favorite ? 'favorites-changed' : 'data-updated'));
    }, ms);
  }
}

const handlers = {
  hello: (d) => {
    S.speaker = d.speaker;
    S.connected = true;
    failures = 0;
    notify('speaker');
  },
  state: (d) => setState(d),
  devices: (d) => { S.devices = d; notify('devices'); },
  speakers: (d) => { S.speakers = normalizeSpeakers(d); notify('speakers'); },
  'engine-ui': (d) => { S.engineUi = d; notify('engine-ui'); },
  'pair-requests': (d) => { S.pairRequests = Array.isArray(d) ? d : []; notify('pair-requests'); },
  // Something changed on another device or computer (Orchard.announceChange): show it here too, at once.
  change: (d) => onChange(d),
  'relay-lost': () => {
    toast('Lost the other speaker — switching back to this one');
    useSpeaker('');
  },
  // Another speaker handed its playback to this device (HostLink.playbackArrived): show the music where it is.
  // Not while our own selectSpeaker is moving it here; that switches when it's done.
  'playing-here': () => {
    if (!S.speakerBase || switching) return;
    toast(`Now playing on ${S.info?.name || 'this device'}`);
    useSpeaker('');
  },
  // The other way round: this device's music was taken by another speaker (HostLink.playbackLeft). This page
  // was controlling this device, so it follows the music and remote-controls that speaker instead.
  // Not while our own selectSpeaker is moving it; that switches when it's done.
  'playing-elsewhere': (d) => {
    if (S.speakerBase || switching || !d || typeof d !== 'object') return;
    const sp = S.speakers.find((x) => x.id === d.id) || S.speakers.find((x) => x.url && x.url === d.url);
    if (!sp || !sp.base) return;
    autoConnect.cancel();
    toast(`Music moved to ${sp.name}. You can control it from here.`);
    useSpeaker(sp.base, sp);
  },
};

/** Opens/closes the log window of the Orchard computer (app window only). Resolves to 'shown' / 'hidden' / 'unavailable'. */
export async function toggleConsole() {
  const r = await http(ROOT + '/__host/console', { method: 'POST' });
  return r && r.console;
}

export function connect() {
  if (es) es.close();
  const base = S.speakerBase;
  const device = { deviceId: deviceId(), name: deviceName(), kind: deviceKind() };
  if (HOST_PROXY) {
    // Events arrive via window.__orchardPush (called by Orchard over DevTools).
    window.__orchardPush = (event, data) => { const h = handlers[event]; if (h) h(data); };
    http(ROOT + '/__host/connect', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ...device, speaker: base }),
    }).then((r) => {
      // The remembered speaker isn't on this network (e.g. a different place): Orchard connected us to this
      // computer instead, so stop sending commands to the old one ("Unknown speaker").
      if (base && r && r.remote === false && S.speakerBase === base) {
        S.speakerBase = '';
        persist('orchard.speaker', '');
        notify('speaker');
      }
    }).catch((e) => toast(`Can't connect: ${e.message}`));
    return;
  }
  // EventSource can't send headers: the signature goes in the query string. It works once, so when the stream
  // drops, the browser's own retry (same address) is refused and a fresh connection is made here instead.
  const mine = new EventSource(signedUrl(`${base}/api/events?${new URLSearchParams(device)}`));
  es = mine;
  for (const [event, h] of Object.entries(handlers)) {
    if (event !== 'relay-lost') mine.addEventListener(event, (e) => h(JSON.parse(e.data)));
  }
  mine.onerror = () => {
    if (es !== mine) return;
    if (mine.readyState === EventSource.CLOSED) {
      checkAccess(base); // refused (401): maybe no longer paired
      setTimeout(() => { if (es === mine && !S.unpaired && S.speakerBase === base) connect(); }, 2000);
    }
    S.connected = false;
    notify('connection');
    failures++;
    if (base && failures >= 4) {
      toast('Lost the other speaker — switching back to this one');
      useSpeaker('');
    }
  };
}

/**
 * Points the page at another speaker. What's on screen stays until that speaker's first report replaces it
 * (the music is usually the same one, just moved), instead of the player emptying and "Starting Apple Music…"
 * flashing up for the moment the connection takes. Only the queue goes at once: it belongs to the old speaker.
 */
function useSpeaker(base, sp = null) {
  S.speakerBase = base;
  persist('orchard.speaker', base);
  expected.clear(); // holds were for the old speaker
  const known = sp || S.speakers.find((x) => x.base === base);
  S.speaker = known ? { id: known.id, name: known.name } : null;
  S.state = { ...S.state, queue: undefined };
  S.switched = true;
  notify('speaker');
  notify('state');
  connect();
}

let switching = false; // selectSpeaker is handing playback over

/**
 * Switches which speaker we control; hands over playback like Spotify Connect when something is playing here
 * and nothing is playing there. A speaker that's already playing is just taken over as it is: its music isn't
 * replaced. S.moving names the speaker while the handover runs (the device menu shows it).
 */
export async function selectSpeaker(sp) {
  if (!sp || sp.base === S.speakerBase || switching) return;
  autoConnect.cancel(); // the user chose
  switching = true;
  S.moving = sp.id;
  notify('moving');
  try {
    // sp.url is the address the *current* speaker knows the target by, so it can hand over directly.
    if (S.state.isPlaying && sp.url) {
      const there = await peekState(sp, 2500);
      if (!(there && there.isPlaying)) {
        try {
          await post('/api/transfer', { to: sp.url });
        } catch (e) {
          toast(`Couldn't move playback: ${e.message}`);
        }
      }
    }
    useSpeaker(sp.base, sp);
  } finally {
    switching = false;
    S.moving = null;
    notify('moving');
  }
}

/**
 * Stops remote-controlling another speaker and goes back to this device (app window / Android app), without moving
 * the music: the other speaker keeps playing on its own, and whatever is played here now plays here. With both
 * playing, "connect on opening" (below) leaves them as separate sessions.
 */
export function disconnectRemote() {
  if (!S.speakerBase || switching || !localSpeaker()) return;
  const was = S.speaker ? S.speaker.name : 'the other speaker';
  autoConnect.cancel();
  useSpeaker('');
  toast(`Disconnected from ${was}. It keeps playing; music you play now plays here.`);
}

// ------------------------------------------------------------------ connect to the music on opening

const AUTO_KEY = 'orchard.autoConnect';
export const autoConnectEnabled = () => persist(AUTO_KEY) === true;
export const setAutoConnect = (on) => { persist(AUTO_KEY, !!on); if (!on) autoConnect.cancel(); }; // takes effect next opening

/**
 * "Connect to music playing elsewhere when Orchard opens" (Settings). For a while after opening, and whenever the
 * list of speakers changes in that time (other computers take a moment to be found), asks every speaker whether
 * it's playing. Exactly one playing, and not this device: the page controls that one, without moving the music.
 * This device playing, or several speakers playing their own music: nothing changes. Choosing a speaker, or
 * pressing play here, ends it.
 */
const autoConnect = (() => {
  const WINDOW_MS = 45000;
  let until = 0;
  let unsub = null;
  let timers = [];
  let running = false;
  let again = false;

  function cancel() {
    until = 0;
    timers.forEach(clearTimeout);
    timers = [];
    if (unsub) { unsub(); unsub = null; }
  }

  async function check() {
    if (!until || Date.now() > until) { cancel(); return; }
    if (running) { again = true; return; }
    running = true;
    try {
      const list = S.speakers.slice();
      if (list.length < 2) return; // nothing else found yet
      const states = await Promise.all(list.map((sp) => peekState(sp)));
      if (!until || switching) return;
      const playing = list.filter((sp, i) => states[i] && states[i].isPlaying);
      const self = list.find((sp) => S.info && sp.id === S.info.id);
      if (self && playing.includes(self) && localSpeaker()) { cancel(); return; } // the music is here
      if (playing.length !== 1) return; // nothing playing yet, or several separate sessions: leave it
      const [sp] = playing;
      cancel();
      if (sp.base === S.speakerBase) return; // already on it
      useSpeaker(sp.base, sp);
      toast(`Connected to ${sp.name}`);
    } finally {
      running = false;
      if (again && until) { again = false; check(); }
    }
  }

  function start() {
    cancel();
    until = Date.now() + WINDOW_MS;
    unsub = subscribe((kind) => {
      if (kind === 'speakers') check();
      // Something started playing on the speaker this page controls: that's the session now.
      if (kind === 'state' && S.state.isPlaying && !S.switched) cancel();
    });
    // The speaker list arrives with the first events; look once it has had a moment, then a few more times.
    timers = [1500, 8000, 20000].map((ms) => setTimeout(check, ms));
  }

  return { start, cancel };
})();

/** After a refused event stream: if this device isn't paired any more, show the pairing screen. */
async function checkAccess(base) {
  try {
    const a = await http(`${base || ROOT}/api/access`);
    if (a && !a.paired && !S.unpaired) { S.unpaired = true; notify('unpaired'); }
  } catch (e) { /* unreachable: the usual reconnect handling applies */ }
}

/**
 * Opened from the QR code in the Orchard window (…/#pair=CODE): trade the code for this device's key. The code is in
 * the #fragment, which the browser never sends, and only a proof of it goes to the computer; the key comes back
 * encrypted with it.
 */
async function claimInvite() {
  const m = /^#pair=([A-Za-z0-9_-]{8,64})$/.exec(location.hash || '');
  const params = new URLSearchParams(location.search);
  if (params.has('pair')) { // an old-style QR code (the code was in the address): don't keep it around
    params.delete('pair');
    history.replaceState(history.state, '', `${location.pathname}${params.toString() ? `?${params}` : ''}${location.hash}`);
  }
  if (!m || HOST_PROXY) return;
  const code = m[1];
  history.replaceState(history.state, '', `${location.pathname}${location.search}#/`);
  try {
    const id = deviceId();
    const r = await http(ROOT + '/api/pair/claim', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        proof: b64url(hmac(utf8(code), utf8(`orchard-claim-v2:${id}`))), deviceId: id, name: deviceName(), kind: deviceKind(),
      }),
    });
    if (r && r.wrapped && r.deviceId === id) {
      setDeviceKey(b64url(xor(unb64url(r.wrapped), hmac(utf8(code), utf8(`orchard-wrap-v2:${id}`)))));
    }
  } catch (e) {
    toast(e.message);
  }
}

export async function init() {
  S.info = await http(ROOT + '/api/info');
  await claimInvite();
  if (!HOST_PROXY) {
    const a = await http(ROOT + '/api/access');
    if (!a.paired) {
      S.unpaired = true;
      notify('unpaired');
      return false;
    }
  }
  // Commands, and signed requests, go to this address: only ever a speaker address, whatever was stored.
  const saved = persist('orchard.speaker');
  S.speakerBase = typeof saved === 'string' && SPEAKER_URL.test(saved) ? saved : '';
  connect();
  if (autoConnectEnabled()) autoConnect.start();
  return true;
}

/**
 * Ask the Orchard computer for access (see pairing.js). Resolves to { id, secret, code, keyFrom }: `code` is shown
 * here and in the Orchard window (so the person there can tell this device from a look-alike), and keyFrom(answer)
 * opens the key in an "approved" answer. The key comes back encrypted to a one-off X25519 key made here.
 */
export async function requestAccess() {
  const priv = randomBytes(32);
  const pub = b64url(x25519(priv, X25519_BASE));
  const id = deviceId();
  const r = await http(ROOT + '/api/pair/request', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ deviceId: id, name: deviceName(), kind: deviceKind(), pub }),
  });
  return {
    ...r,
    code: confirmCode(r.id, pub),
    keyFrom: (a) => {
      if (!a || a.deviceId !== id || typeof a.pub !== 'string' || typeof a.wrapped !== 'string') return null;
      const shared = x25519(priv, unb64url(a.pub));
      return b64url(xor(unb64url(a.wrapped), hmac(shared, utf8(`orchard-wrap-v2:${id}|${r.id}`))));
    },
  };
}

export const accessStatus = (id, secret) => http(`${ROOT}/api/pair/status?${new URLSearchParams({ id, secret })}`);

// The Orchard window: devices asking to be let in, and the QR invite.
export const pendingRequests = () => http(ROOT + '/api/pair/pending');
export const decideRequest = (id, allow) => http(ROOT + '/api/pair/decide', {
  method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id, allow }),
});
export const pairInvite = () => http(ROOT + '/api/pair/invite', { method: 'POST' });
export const removeAllDevices = () => http(ROOT + '/api/pair/reset', { method: 'POST' });
