// Player bar, mobile mini/full player, device picker ("Connect"), right panel and engine status overlay.
import { $, esc, art, fmtTime, icon, EQ, throttle, toast, store as persist, BACKDROP, backdrop } from './util.js';
import {
  S, cmd, post, subscribe, positionNow, displayPosition, patchState, selectSpeaker, isHostApp, HOST_PROXY, pairInvite, warmStart,
  peekState, localSpeaker, localState, localCmd, disconnectRemote,
} from './store.js';
import { isLoved, toggleLoved, lovedCached, trackMenuItems, openMenu, markPlaying, artistLink, trackMenuHead } from './components.js';
import { mountLyrics, lyricsViewButtons } from './lyrics.js';
import { seekStep } from './keys.js';
import { renderQueue, fromItem } from './views.js';

let seeking = false;
let loveItemId = null;
let barAnimPending = false;

// ------------------------------------------------------------------ markup

function controlsHtml(cls = '') {
  return `<div class="controls ${cls}">
    <button class="icon-btn" data-c="shuffle" title="Shuffle">${icon('shuffle')}</button>
    <button class="icon-btn" data-c="prev" title="Previous">${icon('prev')}</button>
    <button class="toggle" data-c="toggle" title="Play/Pause">${icon('play', 'i-play')}${icon('pause', 'i-pause')}</button>
    <button class="icon-btn" data-c="next" title="Next">${icon('next')}</button>
    <button class="icon-btn" data-c="repeat" title="Repeat">${icon('repeat', 'i-rep')}${icon('repeatOne', 'i-rep1')}</button>
  </div>`;
}

const seekHtml = (cls = '') => `<div class="progress ${cls}"><span class="t-cur">0:00</span>
  <input type="range" class="seek range" min="0" max="1000" value="0" aria-label="Seek"><span class="t-dur">0:00</span></div>`;

function buildPlayer() {
  $('#player').innerHTML = `
    <div class="bar">
      <div class="np">
        <button class="np-art-btn" data-c="open-full" title="Open full-screen player">
          <img class="np-art" src="" alt="" hidden><span class="np-expand">${icon('up')}</span></button>
        <div class="np-text"><div class="np-title"></div><div class="np-artist"></div></div>
        <button class="icon-btn love" data-c="love" title="Add to Favorite Songs" hidden>${icon('heartOutline', 'i-off')}${icon('heart', 'i-on')}</button>
      </div>
      <div class="center">${controlsHtml()}${seekHtml()}</div>
      <div class="right">
        <button class="icon-btn" data-c="lyrics" title="Lyrics">${icon('lyrics')}</button>
        <button class="icon-btn" data-c="queue" title="Queue">${icon('queue')}</button>
        <button class="icon-btn" data-c="devices" title="Connect to a device">${icon('devices')}</button>
        <button class="icon-btn" data-c="mute" title="Mute">${icon('volume', 'i-vol')}${icon('mute', 'i-mute')}</button>
        <input type="range" class="vol range" min="0" max="100" value="100" aria-label="Volume">
        <label class="vol-pct" title="Volume (type a number, or use ↑/↓)"><input type="text" inputmode="numeric" maxlength="3" value="100" aria-label="Volume percent"><span>%</span></label>
      </div>
    </div>
    <div class="mini">
      <img class="np-art" src="" alt="">
      <div class="mini-text"><div class="np-title"></div><div class="mini-sub"></div></div>
      <button class="icon-btn" data-c="devices" title="Devices">${icon('devices')}</button>
      <button class="icon-btn mini-toggle" data-c="toggle" title="Play/Pause">${icon('play', 'i-play')}${icon('pause', 'i-pause')}</button>
      <div class="mini-progress"><i></i></div>
    </div>
    <div class="remote-banner" data-c="devices" hidden>${icon('speaker')}<span></span></div>`;

  $('#fullplayer').innerHTML = `
    ${BACKDROP}
    <header class="fp-head">
      <button class="icon-btn" data-c="close-full" title="Close (Esc)">${icon('down')}</button>
      <div class="fp-head-r">
        <span class="fp-lyr-views">
          <button class="icon-btn" data-c="lyrics-side" title="Show lyrics in the sidebar">${icon('panel')}</button>
        </span>
        <button class="fp-device" data-c="devices" title="Choose where music plays">
          <span class="fp-device-ic"></span>
          <span class="fp-device-text"><span class="fp-speaker"></span><span class="fp-output"></span></span>
        </button>
        <button class="icon-btn fp-fs" data-c="fp-fullscreen" title="Full screen">${icon('fullscreen', 'i-fs')}${icon('fullscreenExit', 'i-fsx')}</button>
        <button class="icon-btn" data-c="item-menu" title="More">${icon('more')}</button>
      </div>
    </header>
    <div class="fp-stage">
      <div class="fp-art-wrap"><img class="fp-art" src="" alt=""></div>
      <div class="fp-meta">
        <div class="fp-text"><div class="np-title"></div><div class="np-artist"></div><div class="fp-album"></div></div>
        <button class="icon-btn love" data-c="love" title="Favorite">${icon('heartOutline', 'i-off')}${icon('heart', 'i-on')}</button>
      </div>
      ${seekHtml('fp-progress')}
      ${controlsHtml('fp-controls')}
      <div class="fp-bottom">
        <button class="icon-btn fp-btn" data-c="fp-lyrics" title="Lyrics">${icon('lyrics')}</button>
        <button class="icon-btn fp-btn" data-c="fp-queue" title="Queue">${icon('queue')}</button>
        <span class="grow"></span>
        <div class="fp-vol">
          <button class="icon-btn fp-btn" data-c="mute" title="Mute">${icon('volume', 'i-vol')}${icon('mute', 'i-mute')}</button>
          <input type="range" class="vol range" min="0" max="100" value="100" aria-label="Volume">
        </div>
      </div>
      <div class="fp-panel" hidden></div>
    </div>`;
}

// ------------------------------------------------------------------ updates

function itemLinks(item) {
  const title = item.albumId ? `<a href="#/album/${esc(item.albumId)}">${esc(item.title)}</a>` : esc(item.title);
  const artistName = artistLink(item);
  return { title, artistName };
}

function update() {
  const s = S.state;
  const item = s.item;
  const body = document.body;
  body.classList.toggle('has-item', !!item);
  body.classList.toggle('is-playing', !!s.isPlaying);
  body.classList.toggle('shuffle-on', !!s.shuffle);
  body.classList.toggle('repeat-on', !!s.repeat);
  body.classList.toggle('repeat-one', s.repeat === 1);

  const { title, artistName } = item ? itemLinks(item) : { title: '', artistName: '' };
  const fullSong = beginSongChange(s);
  live('.np-title').forEach((n) => { n.innerHTML = title; });
  live('.np-artist').forEach((n) => { n.innerHTML = artistName; });
  // Phones: with nothing playing, the mini player stays as a slim "Not playing" bar, so the Devices button (and
  // which speaker this controls) is always there.
  if (!item) document.querySelectorAll('.mini .np-title').forEach((n) => { n.textContent = 'Not playing'; });
  document.querySelectorAll('.mini-sub').forEach((n) => {
    n.innerHTML = S.speaker && (!isLocalOnly() || !item) ? `${icon('speaker')} ${esc(S.speaker.name)}` : esc(item ? item.artist : '');
  });
  const src = item ? art(item.artwork, 120) : '';
  document.querySelectorAll('.np-art').forEach((n) => {
    // The bar's artwork stays put while the bar folds it away (CSS hides it once nothing is queued).
    if (!item && n.closest('.bar')) return;
    if (n.getAttribute('src') !== src) n.src = src;
    n.hidden = !item;
  });
  // Size the bar for the first real state without animating; animate later changes (queued ↔ empty).
  if (s.ready && !body.classList.contains('bar-anim') && !barAnimPending) {
    barAnimPending = true;
    requestAnimationFrame(() => requestAnimationFrame(() => body.classList.add('bar-anim')));
  }
  const big = $('.fp-art');
  const bigSrc = item ? art(item.artwork, 1000) : '';
  if (big.getAttribute('src') !== bigSrc) big.src = bigSrc;
  $('.fp-album').innerHTML = item && item.album
    ? (item.albumId ? `<a href="#/album/${esc(item.albumId)}">${esc(item.album)}</a>` : esc(item.album)) : '';
  if (fullSong) finishSongChange(fullSong);
  if (fullBackdrop) fullBackdrop(item);
  preloadNextArtwork(s);
  updateDevicePill(s);

  document.querySelectorAll('.vol').forEach((vol) => {
    if (document.activeElement !== vol) setRange(vol, Math.round((s.volume ?? 1) * 100), 100);
  });
  const pct = $('.vol-pct input');
  if (document.activeElement !== pct) pct.value = Math.round((s.volume ?? 1) * 100);
  body.classList.toggle('muted', (s.volume ?? 1) === 0);

  const banner = $('.remote-banner');
  const remote = S.speaker && !isLocalOnly();
  banner.hidden = !remote;
  if (remote) banner.querySelector('span').innerHTML = `Listening on <b>${esc(S.speaker.name)}</b>`;
  body.classList.toggle('remote', !!remote);

  document.title = item ? `${item.title} • ${item.artist}` : 'Orchard';
  updateLove(item);
  tick();
  markPlaying();
}

let fullBackdrop = null;

/** Elements matching sel, without the outgoing-song copies of a running song-change animation. */
const live = (sel) => [...document.querySelectorAll(sel)].filter((n) => !n.closest('.fp-ghost'));

// ------------------------------------------------------------------ full-screen player: song change animation

// A crossfade in place: the outgoing artwork and text are copied ("ghosts") just before update() swaps in the new
// song, laid exactly over the new ones and faded out while the new ones fade in. Nothing moves. The real content
// changes at once, so nothing waits for the animation.
let shownSongId = null;
let songAnims = [];

/** Called at the start of update(): copies the outgoing song when the full-screen player is about to change song. */
function beginSongChange(s) {
  const id = s.item ? s.item.id : null;
  const prevId = shownSongId;
  shownSongId = id;
  const fp = $('#fullplayer');
  if (!id || !prevId || id === prevId || fp.hidden || !fp.classList.contains('open')) return null;
  if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) return null;
  stopSongChange();
  const art = $('.fp-art');
  const text = $('.fp-text');
  const artGhost = art.cloneNode();
  const textGhost = text.cloneNode(true);
  for (const g of [artGhost, textGhost]) { g.classList.add('fp-ghost'); g.setAttribute('aria-hidden', 'true'); }
  return { art, text, artGhost, textGhost };
}

/** Called once update() has put in the new song: plays the crossfade. */
function finishSongChange({ art, text, artGhost, textGhost }) {
  art.parentElement.appendChild(artGhost);
  text.appendChild(textGhost);
  const fade = (el, out, opts) => {
    const a = el.animate([{ offset: out ? 1 : 0, opacity: 0 }], { easing: 'ease-in-out', ...opts });
    songAnims.push(a);
    const drop = () => { songAnims = songAnims.filter((x) => x !== a); };
    a.finished.then(drop, drop);
    if (out) a.finished.then(() => el.remove(), () => el.remove());
    return a;
  };
  // Text: the old lines fade out while the new ones fade in.
  fade(textGhost, true, { duration: 260, fill: 'forwards' });
  [...text.children].filter((n) => n !== textGhost).forEach((n) => fade(n, false, { duration: 360, delay: 120, fill: 'backwards' }));
  // Artwork: the old picture stays on top until the new one can be drawn (usually at once: it was preloaded),
  // then fades away to reveal it.
  const ready = art.complete && art.naturalWidth ? Promise.resolve()
    : Promise.race([art.decode().catch(() => {}), new Promise((r) => setTimeout(r, 1500))]);
  ready.then(() => {
    if (artGhost.isConnected) fade(artGhost, true, { duration: 450, fill: 'forwards' });
  });
}

/** Ends a running song change at once (the next song came before it finished, or the player closed). */
function stopSongChange() {
  songAnims.forEach((a) => a.cancel());
  songAnims = [];
  document.querySelectorAll('#fullplayer .fp-ghost').forEach((g) => g.remove());
}

/**
 * Fetches the next song's artwork ahead of time (the full-screen player's big picture and the small one the bar and
 * backdrops use), so they change together with the title when the song does instead of waiting for a download.
 */
let preloaded = null;
const preloads = [];
function preloadNextArtwork(s) {
  const q = s.queue;
  const next = q && q.items ? q.items[q.position - q.offset + 1] : null;
  const url = next && next.artwork;
  if (!url || url === preloaded) return;
  preloaded = url;
  preloads.length = 0; // keep the Image objects alive until their download finishes, then let them go
  for (const size of [1000, 120]) {
    const img = new Image();
    img.src = art(url, size);
    preloads.push(img);
  }
}

const isHeadphones = (label) => /head|bud|pods|wh-|wf-|bose|beats|xm\d/i.test(label || '');

/** The output the speaker plays through, when it isn't the system default: {name, headphones}. */
function currentOutput(s) {
  if (!s.output || !s.outputs) return null;
  const o = s.outputs.find((x) => x.id === s.output);
  if (!o) return null;
  // "Headphones (WH-1000XM6)" → "WH-1000XM6"; "Speakers (Realtek(R) Audio)" → "Realtek(R) Audio".
  const label = typeof o.label === 'string' ? o.label : ''; // another speaker reports these
  const m = label.match(/^[^(]+\((.+)\)$/);
  return { name: m ? m[1] : label, headphones: isHeadphones(label) };
}

/** Full-screen player header: "Playing on <speaker> · <output>", which also opens the device picker. */
function updateDevicePill(s) {
  const out = currentOutput(s);
  const name = S.speaker ? S.speaker.name : 'this device';
  $('.fp-speaker').textContent = name;
  $('.fp-output').textContent = out ? out.name : '';
  const ic = out && out.headphones ? 'headphones' : 'speaker';
  const box = $('.fp-device-ic');
  if (box.dataset.ic !== ic) { box.dataset.ic = ic; box.innerHTML = icon(ic); }
  $('.fp-device').title = `Playing on ${name}${out ? ` (${out.name})` : ''}. Click to change.`;
}

/** True when this window is the app running on the same machine as the speaker. */
function isLocalOnly() {
  return isHostApp && S.info && S.speaker && S.speaker.id === S.info.id;
}

const paintLove = (on) => document.querySelectorAll('.love').forEach((b) => b.classList.toggle('on', !!on));

async function updateLove(item) {
  const id = item && item.catalogId;
  document.querySelectorAll('.love').forEach((b) => { b.hidden = !id || !S.state.authorized; });
  if (!id || !S.state.authorized) return;
  if (loveItemId !== id) {
    loveItemId = id;
    paintLove(lovedCached(id));
    const on = await isLoved(id);
    if (loveItemId === id) paintLove(on);
  }
}

document.addEventListener('loved-changed', (e) => {
  if (e.detail.id === loveItemId) paintLove(e.detail.value);
});

function setRange(input, value, max) {
  input.value = value;
  input.style.setProperty('--p', `${max ? (value / max) * 100 : 0}%`);
}

const setText = (n, t) => { if (n.textContent !== t) n.textContent = t; };

function tick() {
  const s = S.state;
  const dur = s.duration || (s.item && s.item.duration) || 0;
  const pos = displayPosition();
  const frac = dur ? Math.min(1, pos / dur) : 0;
  if (!seeking) {
    const value = String(Math.round(frac * 1000));
    const p = `${(Math.round(frac * 2000) / 20).toFixed(2)}%`; // 0.05% steps: no restyle on frames where nothing moves
    document.querySelectorAll('.seek').forEach((r) => {
      if (r.value !== value) r.value = value;
      if (r.style.getPropertyValue('--p') !== p) r.style.setProperty('--p', p);
    });
    const cur = fmtTime(pos);
    document.querySelectorAll('.t-cur').forEach((n) => setText(n, cur));
  }
  const total = fmtTime(dur);
  document.querySelectorAll('.t-dur').forEach((n) => setText(n, total));
  const mini = $('.mini-progress i');
  if (mini) mini.style.transform = `scaleX(${frac.toFixed(5)})`;
}

// While playing, the progress bars move every frame (smooth at any refresh rate, instead of a step every 250 ms).
// The interval covers everything else: paused, the window hidden (no frames), state changes.
let progressFrame = 0;
function progressLoop() {
  progressFrame = 0;
  tick();
  if (S.state.isPlaying && !document.hidden) progressFrame = requestAnimationFrame(progressLoop);
}
function heartbeat() {
  if (S.state.isPlaying && !document.hidden) {
    if (!progressFrame) progressFrame = requestAnimationFrame(progressLoop);
  } else {
    tick();
  }
}

// ------------------------------------------------------------------ controls

const sendVolume = throttle((v) => cmd({ type: 'volume', value: v }, { quiet: true }).catch(() => {}), 150);
let lastVolume = 1;

async function control(c, btn) {
  const s = S.state;
  switch (c) {
    case 'toggle':
      if (!s.item) return;
      patchState({ isPlaying: !s.isPlaying });
      return cmd({ type: 'toggle' });
    case 'next': return cmd({ type: 'next' });
    case 'prev': return cmd({ type: 'prev' });
    case 'shuffle':
      patchState({ shuffle: s.shuffle ? 0 : 1 });
      return cmd({ type: 'shuffle', on: !!S.state.shuffle });
    case 'repeat': {
      // Spotify order: off → all → one → off  (MusicKit: 0 none, 1 one, 2 all)
      const nextMode = s.repeat === 0 ? 2 : s.repeat === 2 ? 1 : 0;
      patchState({ repeat: nextMode });
      return cmd({ type: 'repeat', mode: nextMode });
    }
    case 'mute': {
      const v = s.volume ?? 1;
      if (v > 0) lastVolume = v;
      const nv = v > 0 ? 0 : lastVolume || 1;
      patchState({ volume: nv });
      return cmd({ type: 'volume', value: nv });
    }
    case 'love': {
      const id = s.item && s.item.catalogId;
      if (id) toggleLoved(id).catch(() => {});
      return;
    }
    case 'devices': return openDevices(btn);
    case 'queue':
      closeFull();
      if (window.matchMedia('(min-width: 1100px)').matches) return toggleRight('queue');
      location.hash = location.hash === '#/queue' ? '#/' : '#/queue';
      return;
    case 'lyrics': return toggleLyrics();
    case 'lyrics-side': return showLyrics('side');
    case 'lyrics-widen': return setMainCollapsed(!document.body.classList.contains('main-collapsed'));
    case 'lyrics-full': return showLyrics('full');
    case 'lyrics-close': return closeLyrics();
    case 'seekBack': return seekBy(-seekStep());
    case 'seekFwd': return seekBy(seekStep());
    case 'open-full': return openFull();
    case 'close-full': return closeFull();
    case 'fp-lyrics': return setFullPanel(fullPanel === 'lyrics' ? null : 'lyrics');
    case 'fp-queue': return setFullPanel(fullPanel === 'queue' ? null : 'queue');
    case 'fp-fullscreen':
      if (document.fullscreenElement) return document.exitFullscreen().catch(() => {});
      return document.documentElement.requestFullscreen().catch(() => toast('Full screen isn’t available here'));
    case 'item-menu':
      if (s.item) openMenu(btn, trackMenuItems({ ...fromItem(s.item) }), trackMenuHead(s.item));
      return;
    default:
  }
}

const fullOpen = () => !$('#fullplayer').hidden;

/**
 * Runs a keyboard-shortcut action (see keys.js): toggle, next, prev, mute, seekBack, seekFwd, volUp, volDown,
 * shuffle, repeat, love, lyrics, queue, fullPlayer, closeFull. Returns false when it doesn't apply right now.
 */
export function playerAction(name) {
  let r;
  switch (name) {
    case 'closeFull':
      // Esc by default: leave it to an open menu or popover first.
      if (!fullOpen() || !$('#menu').hidden || !$('#popover').hidden) return false;
      closeFull();
      return true;
    case 'fullPlayer':
      if (fullOpen()) closeFull(); else openFull();
      return true;
    case 'volUp': case 'volDown': {
      if (!S.state.ready) return false;
      const v = Math.min(1, Math.max(0, Math.round(((S.state.volume ?? 1) + (name === 'volUp' ? 0.05 : -0.05)) * 100) / 100));
      patchState({ volume: v });
      sendVolume(v);
      return true;
    }
    case 'love':
      if (!S.state.item || !S.state.item.catalogId) return false;
      r = control('love');
      break;
    case 'lyrics':
      if (fullOpen()) { setFullPanel(fullPanel === 'lyrics' ? null : 'lyrics'); return true; }
      r = control('lyrics');
      break;
    case 'queue':
      if (fullOpen()) { setFullPanel(fullPanel === 'queue' ? null : 'queue'); return true; }
      r = control('queue');
      break;
    default:
      r = control(name);
  }
  if (r && typeof r.catch === 'function') r.catch(() => {}); // errors are already shown as toasts
  return true;
}

function seekBy(delta) {
  const s = S.state;
  if (!s.item) return null;
  const dur = s.duration || s.item.duration || 0;
  const t = Math.max(0, Math.min(dur ? dur - 0.5 : Infinity, positionNow() + delta));
  patchState({ position: t });
  tick();
  return cmd({ type: 'seek', position: t }, { quiet: true });
}

function bindControls() {
  document.addEventListener('click', (e) => {
    const b = e.target.closest('[data-c]');
    if (!b || !b.closest('#player, #fullplayer, #right, #popover')) return;
    e.preventDefault();
    control(b.dataset.c, b);
  });
  // Following the title/artist link from the full-screen player should reveal that page.
  $('#fullplayer').addEventListener('click', (e) => { if (e.target.closest('.fp-text a, .fp-queue a')) closeFull(); });
  document.addEventListener('fullscreenchange', () => {
    document.body.classList.toggle('doc-fullscreen', !!document.fullscreenElement);
  });
  // Tap on the mini player opens the full-screen player (phones); with nothing playing, the devices.
  $('.mini').addEventListener('click', (e) => {
    if (e.target.closest('[data-c], a')) return;
    if (!S.state.item) openDevices(e.currentTarget.querySelector('[data-c="devices"]'));
    else openFull();
  });
  document.querySelectorAll('.seek').forEach((r) => {
    r.addEventListener('input', () => {
      seeking = true;
      const dur = S.state.duration || (S.state.item && S.state.item.duration) || 0;
      r.style.setProperty('--p', `${r.value / 10}%`);
      const t = (r.value / 1000) * dur;
      r.parentElement.querySelector('.t-cur').textContent = fmtTime(t);
    });
    r.addEventListener('change', async () => {
      const dur = S.state.duration || (S.state.item && S.state.item.duration) || 0;
      const t = (r.value / 1000) * dur;
      patchState({ position: t });
      S.state.position = t;
      seeking = false;
      try { await cmd({ type: 'seek', position: t }); } catch (e) { /* toast shown */ }
    });
  });
  const vols = document.querySelectorAll('.vol');
  const pct = $('.vol-pct input');
  const current = () => Math.round((S.state.volume ?? 1) * 100);
  const applyVolume = (percent) => {
    const p = Math.min(100, Math.max(0, Math.round(percent)));
    S.state.volume = p / 100;
    vols.forEach((v) => setRange(v, p, 100));
    if (document.activeElement !== pct || pct.value !== String(p)) pct.value = p;
    document.body.classList.toggle('muted', p === 0);
    sendVolume(p / 100);
  };
  vols.forEach((v) => v.addEventListener('input', () => applyVolume(Number(v.value))));

  // Percent box: type a number (applied on Enter or when leaving the box), ↑/↓ for ±1 (Shift: ±10), or scroll.
  const commit = () => {
    const n = parseInt(pct.value, 10);
    if (Number.isNaN(n)) pct.value = current();
    else if (n !== current()) applyVolume(n);
    else pct.value = n;
  };
  pct.addEventListener('focus', () => pct.select());
  pct.addEventListener('input', () => { pct.value = pct.value.replace(/\D/g, '').slice(0, 3); });
  pct.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); commit(); pct.blur(); }
    else if (e.key === 'Escape') { e.preventDefault(); pct.value = current(); pct.blur(); }
    else if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
      e.preventDefault();
      applyVolume(current() + (e.key === 'ArrowUp' ? 1 : -1) * (e.shiftKey ? 10 : 1));
      pct.select();
    }
  });
  pct.addEventListener('blur', commit);
  pct.parentElement.addEventListener('wheel', (e) => {
    e.preventDefault();
    if (e.deltaY) applyVolume(current() + (e.deltaY < 0 ? 1 : -1) * (e.shiftKey ? 10 : 1));
  }, { passive: false });
}

// ------------------------------------------------------------------ full-screen player

let fullPanel = null;      // what the full-screen player shows beside the artwork: 'lyrics', 'queue' or null
let fullPanelStop = null;
const isPhone = () => window.matchMedia('(max-width: 760px)').matches;

function openFull({ lyrics = false } = {}) {
  if (!S.state.item) return;
  const fp = $('#fullplayer');
  if (fp.hidden) {
    closeDevices();
    fp.hidden = false;
    requestAnimationFrame(() => requestAnimationFrame(() => fp.classList.add('open')));
    history.pushState({ full: true }, '');
    if (lyrics) setFullPanel('lyrics', false);
  } else if (lyrics) {
    setFullPanel('lyrics');
  }
}

/** Hides the player (after its closing animation) and resets lyrics and browser full screen. */
function hideFull() {
  const fp = $('#fullplayer');
  fp.classList.remove('open');
  stopSongChange();
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  setTimeout(() => {
    if (fp.classList.contains('open')) return; // reopened meanwhile
    fp.hidden = true;
    setFullPanel(null, false);
  }, 300);
}

function closeFull() {
  if ($('#fullplayer').hidden) return;
  hideFull();
  if (history.state && history.state.full) history.back();
}

/**
 * The panel beside the artwork: lyrics, the queue, or nothing. On a wide screen the artwork, text and controls
 * slide into a left column and the panel fills the right; on a phone the artwork shrinks to a thumbnail above
 * it. The move is animated with a View Transition where the browser has them.
 */
function setFullPanel(mode, animate = true) {
  mode = mode || null;
  if (mode === fullPanel) return;
  const fp = $('#fullplayer');
  const box = $('.fp-panel');
  const apply = () => {
    if (fullPanelStop) { fullPanelStop(); fullPanelStop = null; }
    box.className = 'fp-panel';
    box.innerHTML = '';
    box.scrollTop = 0;
    box.hidden = !mode;
    if (mode === 'lyrics') {
      fullPanelStop = mountLyrics(box, { compact: isPhone() });
    } else if (mode === 'queue') {
      box.classList.add('fp-queue');
      box.innerHTML = '<h2 class="fp-panel-title">Up next</h2><div class="fp-queue-list"></div>';
      fullPanelStop = renderQueue(box.querySelector('.fp-queue-list'), { compact: true });
    }
    fullPanel = mode;
    fp.classList.toggle('panel-on', !!mode);
    fp.classList.toggle('lyrics-on', mode === 'lyrics');
    fp.classList.toggle('queue-on', mode === 'queue');
  };
  const motion = !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  if (animate && motion && document.startViewTransition && !fp.hidden) document.startViewTransition(apply);
  else apply();
}

window.addEventListener('popstate', () => {
  if (!$('#fullplayer').hidden && !(history.state && history.state.full)) hideFull();
});

// ------------------------------------------------------------------ lyrics: sidebar (optionally widened) or full screen

const wide = () => window.matchMedia('(min-width: 1100px)').matches;

/** The bar's lyrics button: open or close the lyrics sidebar (full-screen player on windows too narrow for it). */
function toggleLyrics() {
  if (rightMode === 'lyrics') return closeLyrics();
  return showLyrics('side');
}

/** 'full' opens the full-screen player (a feature of its own, never remembered); 'side' the lyrics sidebar. */
async function showLyrics(view) {
  if (view === 'full' || !wide()) {
    if (rightMode === 'lyrics') toggleRight('lyrics');
    return openFull({ lyrics: true });
  }
  await leaveFull(); // picked from the full-screen player's header
  if (rightMode !== 'lyrics') toggleRight('lyrics');
  return null;
}

/** Closes the full-screen player and waits until its history entry is gone. */
async function leaveFull() {
  if ($('#fullplayer').hidden) return;
  const viaHistory = history.state && history.state.full;
  hideFull();
  if (viaHistory) {
    await new Promise((resolve) => {
      window.addEventListener('popstate', () => resolve(), { once: true });
      history.back();
    });
  }
}

function closeLyrics() {
  if (rightMode === 'lyrics') toggleRight('lyrics');
}

function markLyricsButton() {
  document.querySelectorAll('#player [data-c="lyrics"]').forEach((b) => b.classList.toggle('active', rightMode === 'lyrics'));
}

/**
 * Collapses the middle column so the lyrics sidebar spreads over it (like the left sidebar collapses), or brings
 * it back. Only while lyrics are in the sidebar; going anywhere else brings the page back.
 */
function setMainCollapsed(on) {
  document.body.classList.toggle('main-collapsed', !!on && rightMode === 'lyrics');
}
window.addEventListener('hashchange', () => setMainCollapsed(false));
document.addEventListener('click', (e) => {
  const a = e.target.closest('a[href^="#"]');
  if (a && !a.closest('#right')) setMainCollapsed(false);
});

// ------------------------------------------------------------------ right panel (desktop)

let rightMode = null;
let rightCleanup = null;

function toggleRight(mode) {
  rightMode = rightMode === mode ? null : mode;
  persist('orchard.right', rightMode);
  renderRight();
}

function renderRight() {
  const el = $('#right');
  if (rightCleanup) { rightCleanup(); rightCleanup = null; }
  document.body.classList.toggle('right-open', !!rightMode);
  el.hidden = !rightMode;
  el.classList.toggle('lyrics-mode', rightMode === 'lyrics');
  document.querySelectorAll('[data-c="queue"]').forEach((b) => b.classList.toggle('active', rightMode === 'queue'));
  markLyricsButton();
  if (rightMode !== 'lyrics') setMainCollapsed(false);
  if (!rightMode) { el.innerHTML = ''; return; }
  if (rightMode === 'lyrics') {
    el.innerHTML = `${BACKDROP}<header class="right-head"><h2>Lyrics</h2>${lyricsViewButtons()}</header><div class="right-body"></div>`;
    const paint = backdrop(el.querySelector('.fp-bg'));
    paint(S.state.item);
    const stop = mountLyrics(el.querySelector('.right-body'), { variant: 'side' });
    const unsub = subscribe((k) => { if (k === 'state') paint(S.state.item); });
    rightCleanup = () => { stop(); unsub(); };
    return;
  }
  el.innerHTML = `<header class="right-head"><h2>Queue</h2><button class="icon-btn" data-c="queue" title="Close">${icon('close')}</button></header><div class="right-body"></div>`;
  rightCleanup = renderQueue(el.querySelector('.right-body'), { compact: true });
}

// ------------------------------------------------------------------ devices ("Connect")

const kindIcon = (k) => (k === 'phone' || k === 'tablet' ? 'phone' : 'computer');

// The menu has a main page (the speaker being controlled, the others to switch to) and two pull-out pages: the
// sound output of the device this page runs on, and phones/remotes. Only the open page is drawn.

let devPage = 'main';
let devAnim = '';           // 'in' / 'back': slide the page in once, after a page change
const peeks = new Map();    // speaker id -> its last reported state (the others' "Playing · …" lines)
let localSt = null;         // this device's own state, while the page controls another speaker

/** The page runs in an app (a speaker itself) and is remote-controlling another speaker. */
const isRemoteFor = () => localSpeaker() && !!S.speakerBase && !!S.speaker;
const thisName = () => (S.info && S.info.name) || 'this device';
const thisIcon = () => (S.info && S.info.platform === 'android' ? 'phone' : 'computer');
const nowLine = (st) => (st && st.item ? `${st.isPlaying ? 'Playing' : 'Paused'} · ${st.item.title}` : '');

/** Where "Sound output" applies: this device when it plays music itself, otherwise (a phone's browser) the speaker. */
function soundTarget() {
  if (localSpeaker()) return { st: S.speakerBase ? localSt : S.state, name: thisName(), local: true };
  return { st: S.state, name: S.speaker ? S.speaker.name : 'the speaker', local: false };
}

/** The output a state plays through: {name, headphones}. The Android app reports its audio route natively. */
function soundNow(st) {
  if (!st) return null;
  if (st.route && st.route.name) return { name: st.route.name, headphones: !!st.route.headphones };
  const outs = st.outputs || [];
  const o = outs.find((x) => x.id === (st.output || ''));
  if (!o) return null;
  if (!o.id) return { name: o.detail || 'System default', headphones: isHeadphones(o.detail) };
  return currentOutput(st);
}

function devicesHtml() {
  const page = devPage === 'sound' ? soundPageHtml() : devPage === 'more' ? morePageHtml() : mainPageHtml();
  return `<div class="dev-page${devAnim ? ` dev-${devAnim}` : ''}">${page}</div>`;
}

function mainPageHtml() {
  const cur = S.speaker;
  const st = S.state;
  const here = localSpeaker() && cur && S.info && cur.id === S.info.id; // a browser's S.info is the computer
  const curOut = soundNow(st);
  const others = S.speakers.filter((sp) => !cur || sp.id !== cur.id);
  const sound = soundTarget();
  const out = soundNow(sound.st);
  const remotes = S.devices.length;
  // The speaker's own output, when the "Sound on" row below is about another device (this one).
  const sub = [nowLine(st) || (st.ready ? 'Nothing playing' : 'Connecting…'), !here && sound.local && curOut ? curOut.name : '']
    .filter(Boolean).map(esc).join(' · ');
  return `<div class="dev-head"><h3>Devices</h3></div>
    ${cur ? `<div class="dev-now${st.isPlaying ? ' playing' : ''}">
      <span class="dev-now-ic">${st.isPlaying ? EQ : icon(here ? thisIcon() : 'speaker')}</span>
      <div><small class="dev-label">${here ? 'This device' : 'Controlling'}</small><b>${esc(cur.name)}</b><small>${sub}</small></div>
      ${isRemoteFor() ? `<button class="chip dev-disc" data-a="solo" title="Stop controlling ${esc(cur.name)} and play on ${esc(thisName())} on its own">Disconnect</button>` : ''}</div>` : ''}
    ${others.length ? `<h4>Switch to</h4>${others.map((sp) => {
      const self = localSpeaker() && S.info && sp.id === S.info.id;
      const moving = S.moving === sp.id;
      const line = moving ? (st.isPlaying ? 'Moving the music…' : 'Connecting…')
        : [self ? 'This device' : '', nowLine(peeks.get(sp.id))].filter(Boolean).join(' · ');
      return `<button class="dev${moving ? ' moving' : ''}" data-speaker="${esc(sp.id)}"${S.moving ? ' disabled' : ''}>
        ${icon(self ? thisIcon() : 'speaker')}<div><b>${esc(sp.name)}</b>${line ? `<small>${esc(line)}</small>` : ''}</div>
        ${moving ? '<span class="spinner"></span>' : ''}</button>`;
    }).join('')}`
    : '<p class="dev-note">Other Orchard computers and phones on this Apple Music account show up here: on the same Wi-Fi, or with Tailscale on both. A newly found one takes about a minute to appear.</p>'}
    <div class="dev-links">
      ${sound.st || sound.local ? `<button class="dev-link" data-page="sound">
        ${icon(out && out.headphones ? 'headphones' : 'speaker')}
        <div><b>Sound on ${esc(sound.name)}</b><small>${esc(out ? out.name : sound.st ? 'System default' : '…')}</small></div>
        ${icon('forward', 'chev')}</button>` : ''}
      <button class="dev-link" data-page="more">${icon('phone')}
        <div><b>Phones &amp; remotes</b><small>${isRemoteFor() ? `Remote for ${esc(cur.name)}` : remotes ? `${remotes} connected` : 'Use your phone as a remote'}</small></div>
        ${icon('forward', 'chev')}</button>
    </div>`;
}

const subHead = (title) => `<div class="dev-subhead"><button class="icon-btn" data-page="main" title="Back">${icon('back')}</button><h3>${title}</h3></div>`;

function soundPageHtml() {
  const { st, name } = soundTarget();
  if (!st) return `${subHead(`Sound on ${esc(name)}`)}<div class="dev-wait"><span class="spinner"></span></div>`;
  let body = '';
  if (st.route) {
    // Android: the system decides (Bluetooth, wired, the phone's speaker); Orchard shows it and opens its picker.
    body = `<div class="dev out on">${icon(st.route.headphones ? 'headphones' : 'speaker')}
        <div><b>${esc(st.route.name)}</b><small>${esc(st.route.detail || 'Playing through')}</small></div>${icon('check', 'tick')}</div>
      ${st.routePicker ? '<button class="btn small dev-pick" data-a="picker">Choose another output…</button>' : ''}`;
  } else {
    body = outputsHtml(st) || '<p class="dev-note">Only the system default output was found.</p>';
  }
  return `${subHead(`Sound on ${esc(name)}`)}${body}`;
}

function morePageHtml() {
  const remotes = S.devices;
  const solo = isRemoteFor() ? `<div class="dev-solo">
      <div class="dev">${icon('speaker')}<div><b>Remote for ${esc(S.speaker.name)}</b><small>${esc(thisName())} is controlling it</small></div></div>
      <button class="btn small primary" data-a="solo">Disconnect and play independently</button>
      <p class="dev-note">${esc(S.speaker.name)} keeps playing. Music you start next plays on ${esc(thisName())}, as a separate session.</p>
    </div>` : '';
  return `${subHead('Phones &amp; remotes')}${solo}
    ${remotes.length ? `<h4>Connected to ${esc(S.speaker ? S.speaker.name : 'this speaker')}</h4>${remotes.map((d) => `
      <div class="dev remote">${icon(kindIcon(d.kind))}<div><b>${esc(d.name)}</b>${d.kind === 'app' ? '<small>App window</small>' : ''}</div></div>`).join('')}` : ''}
    ${pairingHtml()}
    ${S.state.ready && S.state.authorized ? `<button class="text-btn signout" data-a="signout">${icon('logout')} Sign out of Apple Music</button>` : ''}`;
}

/** The sound outputs a speaker reported (its speakers, headphones…). */
function outputsHtml(st) {
  const outs = st.outputs || [];
  if (outs.length < 2) return '';
  const cur = st.output || '';
  const away = st.outputWanted && !cur
    ? `<p class="dev-note">${esc(st.outputWanted)} isn’t connected. Playing on the system default until it is.</p>` : '';
  return `${away}${outs.map((o) => `
    <button class="dev out${o.id === cur ? ' on' : ''}" data-output="${esc(o.id)}">
      ${icon(isHeadphones(o.label + ' ' + (o.detail || '')) ? 'headphones' : 'speaker')}
      <div><b>${esc(o.label)}</b>${o.detail ? `<small>${esc(o.detail)}</small>` : ''}</div>
      ${o.id === cur ? icon('check', 'tick') : ''}</button>`).join('')}`;
}

/** What the open page shows, so it's only drawn again when that changes. */
function devicesKey() {
  const st = S.state;
  const snd = soundTarget().st;
  const base = [devPage, S.speaker && S.speaker.id, S.moving];
  if (devPage === 'sound') return JSON.stringify([...base, snd && [snd.outputs, snd.output, snd.outputWanted, snd.route]]);
  if (devPage === 'more') return JSON.stringify([...base, S.speakerBase, S.devices, st.ready && st.authorized, pairIdx]);
  return JSON.stringify([...base, S.speakers.map((x) => x.id), st.ready, st.isPlaying, st.item && st.item.id,
    soundNow(st), soundNow(snd), [...peeks].map(([id, p]) => [id, nowLine(p)]), S.devices.length]);
}

let qrLib = null;
function loadQr() {
  if (!qrLib) {
    qrLib = new Promise((resolve, reject) => {
      const s = document.createElement('script');
      s.src = 'vendor/qrcode.js';
      s.onload = () => resolve(window.qrcode);
      s.onerror = reject;
      document.head.appendChild(s);
    });
  }
  return qrLib;
}

const PAIR_HINTS = {
  lan: 'Your phone must be on the <b>same Wi-Fi/network</b> as this computer.',
  tailscale: 'Works from anywhere: install the <b>Tailscale</b> app on your phone and sign in with the same Tailscale account as this computer.',
  public: 'This computer’s public address. Only works if your network lets other devices connect to it (campus and work networks often block this, and Windows Firewall must allow Orchard on this network).',
};
const PAIR_LABEL = { lan: 'Wi-Fi / LAN', tailscale: 'Tailscale', public: 'Public IP' };
let pairIdx = 0;

function pairingHtml() {
  const list = (S.info && S.info.remotes) || [];
  if (!list.length) {
    return `<h4>Use your phone as a remote</h4><p class="dev-note">No network address found that a phone could reach.
      Connect this computer to Wi-Fi/Ethernet (or Tailscale) and restart Orchard.</p>`;
  }
  if (pairIdx >= list.length) pairIdx = 0;
  const cur = list[pairIdx];
  return `<h4>Use your phone as a remote</h4>
    ${list.length > 1 ? `<div class="pair-tabs">${list.map((r, i) =>
      `<button class="chip${i === pairIdx ? ' on' : ''}" data-pair="${i}">${PAIR_LABEL[r.kind] || esc(r.kind)}</button>`).join('')}</div>` : ''}
    <div class="pair"><div class="qr" data-url="${esc(cur.url)}"></div><div><p>${HOST_PROXY ? 'Scan with your phone’s camera to connect it, or open this address and allow it here:' : 'Scan with your phone’s camera, or open:'}</p>
      <code>${esc(cur.url)}</code></div></div>
    <p class="pair-hint">${PAIR_HINTS[cur.kind] || ''} No app needed: it opens in your phone's browser. Use “Add to Home screen” for an app icon.</p>`;
}

/**
 * In the Orchard window the QR code carries an invite (#pair=…), so a phone that scans it is paired at once;
 * typing the address instead makes the phone ask, and this window shows Allow / Deny. The invite is in the
 * #fragment, which a browser never sends anywhere: it only crosses from this screen to the phone's camera. It works
 * once; the code changes after a phone used it.
 */
async function qrUrl(url) {
  if (!HOST_PROXY) return url;
  try {
    const { code } = await pairInvite();
    return `${url.replace(/#.*$/, '')}#pair=${encodeURIComponent(code)}`;
  } catch (e) {
    return url; // not signed in yet: the phone will ask instead
  }
}

function renderQr(root) {
  const box = root.querySelector('.qr');
  if (!box) return;
  Promise.all([loadQr(), qrUrl(box.dataset.url)]).then(([qrcode, url]) => {
    if (!box.isConnected) return;
    const qr = qrcode(0, 'M');
    qr.addData(url);
    qr.make();
    box.innerHTML = qr.createSvgTag({ cellSize: 4, margin: 2, scalable: true });
  }).catch(() => box.remove());
}

let devUnsub = null;
let devTimer = null;
let devAnchor = null;

/** Asks the other speakers what they're playing, and this device about its sound output (menu open: every 5 s). */
async function refreshDevices(draw) {
  const others = S.speakers.filter((sp) => !S.speaker || sp.id !== S.speaker.id);
  const jobs = others.map((sp) => peekState(sp, 3000).then((st) => { if (st) peeks.set(sp.id, st); else peeks.delete(sp.id); }));
  if (localSpeaker() && S.speakerBase) jobs.push(localState().then((st) => { localSt = st; }, () => {}));
  await Promise.all(jobs);
  draw();
}

function placeDevices() {
  const pop = $('#popover');
  const anchor = devAnchor;
  if (!window.matchMedia('(max-width: 760px)').matches && anchor && anchor.isConnected && anchor.getBoundingClientRect) {
    const r = anchor.getBoundingClientRect();
    pop.style.left = `${Math.max(8, Math.min(r.left + r.width / 2 - pop.offsetWidth / 2, window.innerWidth - pop.offsetWidth - 8))}px`;
    const above = r.top - pop.offsetHeight - 10;
    pop.style.top = `${above >= 8 ? above : Math.max(8, Math.min(r.bottom + 10, window.innerHeight - pop.offsetHeight - 8))}px`;
  } else {
    pop.style.left = pop.style.top = '';
  }
}

function openDevices(anchor) {
  const pop = $('#popover');
  if (!pop.hidden) { closeDevices(); return; }
  devPage = 'main';
  devAnim = '';
  devAnchor = anchor;
  localSt = null;
  let shown = '';
  const draw = (force = false) => {
    const key = devicesKey();
    if (!force && key === shown) return;
    shown = key;
    pop.innerHTML = devicesHtml();
    devAnim = '';
    renderQr(pop);
    placeDevices();
  };
  const go = (page) => {
    devAnim = page === 'main' ? 'back' : 'in';
    devPage = page;
    draw(true);
    pop.scrollTop = 0;
  };
  pop.classList.add('devices');
  pop.hidden = false;
  draw(true);
  refreshDevices(draw);
  devTimer = setInterval(() => refreshDevices(draw), 5000);
  devUnsub = subscribe((k) => {
    if (k === 'speakers') refreshDevices(draw);
    else if (k === 'devices' || k === 'speaker' || k === 'state' || k === 'moving') draw();
  });
  pop.onclick = async (e) => {
    const nav = e.target.closest('[data-page]');
    if (nav) { go(nav.dataset.page); return; }
    const tab = e.target.closest('[data-pair]');
    if (tab) { pairIdx = +tab.dataset.pair; draw(true); return; }
    const out = e.target.closest('[data-output]');
    if (out) {
      if (out.classList.contains('on')) return;
      const c = { type: 'output', id: out.dataset.output };
      try {
        if (soundTarget().local) {
          const st = await localCmd(c);
          if (S.speakerBase) localSt = st;
        } else {
          await cmd(c);
        }
        draw();
      } catch (err) {
        toast(err.message);
      }
      return;
    }
    if (e.target.closest('[data-a="solo"]')) {
      disconnectRemote();
      closeDevices();
      return;
    }
    if (e.target.closest('[data-a="picker"]')) {
      try { await localCmd({ type: 'output-picker' }); } catch (err) { toast(err.message); }
      return;
    }
    const b = e.target.closest('[data-speaker]');
    if (b) {
      const sp = S.speakers.find((x) => x.id === b.dataset.speaker);
      if (!sp || S.moving) return;
      await selectSpeaker(sp);
      if (S.speaker && S.speaker.id === sp.id) closeDevices();
      return;
    }
    if (e.target.closest('[data-a="signout"]')) {
      if (!confirm('Sign out of Apple Music on this speaker? Every phone and computer allowed to use it will have to be allowed again.')) return;
      try { await post('/api/signout'); } catch (err) { toast(err.message); }
      closeDevices();
    }
  };
  setTimeout(() => document.addEventListener('pointerdown', awayDevices, true));
}

function awayDevices(e) {
  const pop = $('#popover');
  if (!pop.contains(e.target) && !e.target.closest('[data-c="devices"]')) closeDevices();
}

export function closeDevices() {
  const pop = $('#popover');
  pop.hidden = true;
  pop.innerHTML = '';
  pop.classList.remove('devices');
  if (devUnsub) { devUnsub(); devUnsub = null; }
  clearInterval(devTimer);
  devTimer = null;
  document.removeEventListener('pointerdown', awayDevices, true);
}

// ------------------------------------------------------------------ embedded Apple Music page (host app)

let engineForSignIn = false;

export const hasEngineFrame = () => !!document.getElementById('am-engine');

/** Shows/hides Apple's page inside the Orchard window. `forSignIn` auto-hides it once signed in. */
export function setEngineVisible(show, forSignIn = false) {
  if (!hasEngineFrame()) return;
  engineForSignIn = show && (forSignIn || engineForSignIn);
  document.body.classList.toggle('engine-visible', show);
  if (show) closeFull();
  if (!show) document.getElementById('am-engine').blur();
}

export function toggleEngine() {
  setEngineVisible(!document.body.classList.contains('engine-visible'));
}

function onEngineUi(ui) {
  if (!hasEngineFrame()) return;
  if (ui.toggle) toggleEngine();
  else setEngineVisible(!!ui.show, !!ui.show && !S.state.authorized);
}

// ------------------------------------------------------------------ engine status overlay

function updateOverlay() {
  const el = $('#overlay');
  const s = S.state;
  let html = '';
  let pill = false;
  if (!S.connected && !S.speaker) {
    html = `<div class="ov-card"><div class="spinner"></div><h2>Connecting…</h2></div>`;
  } else if (warmStart()) {
    // Signed in last time: browse from the cache meanwhile; just say that playback is on its way.
    pill = true;
    html = `<div class="ov-pill"><div class="spinner"></div>Starting Apple Music…</div>`;
  } else if (!s.ready) {
    html = `<div class="ov-card"><div class="spinner"${s.offline ? ' hidden' : ''}></div>
      <h2>${s.offline ? 'Playback unavailable' : 'Starting Apple Music…'}</h2>
      <p>${esc(s.message || 'Loading the Apple Music player.')}</p>${otherSpeakersHtml()}</div>`;
  } else if (!s.authorized) {
    const here = isHostApp && S.speaker && S.info && S.speaker.id === S.info.id;
    html = `<div class="ov-card"><div class="logo-big">${icon('library')}</div>
      <h2>Sign in to Apple Music</h2>
      <p>${here ? 'Music plays through your Apple Music subscription. Apple’s sign-in page opens right here: click its <b>Sign In</b> button and log in with your Apple ID. It closes again as soon as you’re signed in, and you stay signed in next time.'
        : `Sign in on <b>${esc(S.speaker ? S.speaker.name : 'the speaker')}</b>. Pressing the button opens Apple’s sign-in page there.`}</p>
      <button class="btn primary" data-a="signin">Sign in</button>${otherSpeakersHtml()}</div>`;
  }
  el.hidden = !html;
  el.classList.toggle('pill', pill);
  if (html && el.dataset.html !== html) { el.innerHTML = html; el.dataset.html = html; }
  if (!html) el.dataset.html = '';
}

function otherSpeakersHtml() {
  const others = S.speakers.filter((sp) => !S.speaker || sp.id !== S.speaker.id);
  if (!others.length) return '';
  return `<div class="ov-others"><small>Or control another speaker</small>${others.map((sp) =>
    `<button class="dev" data-speaker="${esc(sp.id)}">${icon('speaker')}<div><b>${esc(sp.name)}</b></div></button>`).join('')}</div>`;
}

function bindOverlay() {
  $('#overlay').addEventListener('click', async (e) => {
    const a = e.target.closest('[data-a]');
    const sp = e.target.closest('[data-speaker]');
    try {
      if (a && a.dataset.a === 'signin') {
        if (hasEngineFrame()) setEngineVisible(true, true);
        await post('/api/signin');
        if (!hasEngineFrame()) toast('Opening Apple sign-in…');
      }
      if (sp) await selectSpeaker(S.speakers.find((x) => x.id === sp.dataset.speaker));
    } catch (err) {
      toast(err.message);
    }
  });
}

// ------------------------------------------------------------------ init

export function initPlayer() {
  buildPlayer();
  fullBackdrop = backdrop($('#fullplayer .fp-bg'));
  bindControls();
  bindOverlay();
  // The right panel holds the queue or lyrics ('now' was the old Now-playing panel).
  const savedRight = persist('orchard.right');
  rightMode = wide() && (savedRight === 'queue' || savedRight === 'lyrics') ? savedRight : null;
  renderRight();
  subscribe((kind) => {
    if (kind === 'state' || kind === 'speaker') { update(); heartbeat(); }
    if (kind === 'engine-ui') onEngineUi(S.engineUi || {});
    if (kind === 'state' && S.state.authorized && engineForSignIn) setEngineVisible(false);
    updateOverlay();
  });
  $('#engine-back').addEventListener('click', () => setEngineVisible(false));
  setInterval(heartbeat, 250);
  update();
  updateOverlay();
}
