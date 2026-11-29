// Android only. Runs at document start in Apple's page (https://music.apple.com, top frame only), before
// Apple's own scripts, followed by the shared bridge (engine/engine.js, put in place of the marker at the end).
// On the desktop, Orchard talks to engine.js over DevTools; here Java uses a WebView message channel instead:
//   page -> Java: orchardBridge.postMessage(text)    (injected by Engine.java, only into music.apple.com's top frame)
//   Java -> page: evaluateJavascript("__orchardCall(id, fn, args)"), answered with a {type: 'reply'} message.
// It also smooths the sound where a phone's audio path is less forgiving than a computer's (see "Sound" below).
(() => {
  if (window !== window.top || !window.orchardBridge || window.__orchardCall) return;
  const bridge = window.orchardBridge;
  const post = (text) => { try { bridge.postMessage(String(text)); } catch (e) { /* page closing */ } };
  const log = (...a) => { try { console.log('[orchard]', ...a); } catch (e) { /* ignore */ } };

  // engine.js reports state through window.__orchardEmit (a DevTools binding on the desktop).
  window.__orchardEmit = post;

  const mk = () => {
    try { return window.MusicKit && typeof MusicKit.getInstance === 'function' ? MusicKit.getInstance() || null : null; }
    catch (e) { return null; }
  };

  // ---------------------------------------------------------------- Sound
  // Every media element Apple's player starts, and one volume "gate" over all of them. The page's own volume
  // (MusicKit's) is kept as it set it; the element plays at that volume times the gate. MusicKit reading the
  // volume back gets its own value, so it never notices the gate.
  const mediaEls = new Set();
  const wanted = new WeakMap();
  const volDesc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'volume');
  const clamp01 = (v) => Math.max(0, Math.min(1, Number(v) || 0));
  let gate = 1;
  // The gate never goes all the way to 0: Chromium treats a media element at volume 0 as muted and swaps its audio
  // output for a dummy one (the sound already queued for the speaker, ~0.4 s on a phone, is dropped and the
  // element's clock jumps ahead), then swaps back when the volume returns, closing and reopening the phone's audio
  // output each time. 0.0001 is -80 dB: silent, but still "playing" to Chromium.
  const GATE_FLOOR = 0.0001;
  const gated = (v) => clamp01(v) * Math.max(gate, GATE_FLOOR);
  const applyGate = (el) => {
    try { volDesc.set.call(el, gated(wanted.has(el) ? wanted.get(el) : 1)); } catch (e) { /* ignore */ }
  };
  const track = (el) => {
    if (mediaEls.has(el)) return;
    if (!wanted.has(el)) wanted.set(el, volDesc.get.call(el));
    mediaEls.add(el);
    applyGate(el);
  };
  if (volDesc && volDesc.get && volDesc.set) {
    Object.defineProperty(HTMLMediaElement.prototype, 'volume', {
      configurable: true,
      enumerable: volDesc.enumerable,
      get() { return wanted.has(this) ? wanted.get(this) : volDesc.get.call(this); },
      set(v) {
        wanted.set(this, clamp01(v));
        volDesc.set.call(this, mediaEls.has(this) ? gated(v) : clamp01(v));
      },
    });
  }
  try {
    const realPlay = HTMLMediaElement.prototype.play;
    HTMLMediaElement.prototype.play = function (...args) {
      try { track(this); } catch (e) { /* never block playback */ }
      return realPlay.apply(this, args);
    };
  } catch (e) { /* keep the browser's */ }

  // With the phone's screen off, Apple's page counts as hidden, and Chromium runs a hidden page's timers at most
  // once a second while it's silent (a resume, say). A 10 ms timer then fires a second later, so fades would jump
  // straight from silent to full. While hidden, short waits run on message-channel tasks instead, which aren't
  // throttled (only for the few hundred ms a fade lasts).
  const ticker = new MessageChannel();
  let tickers = [];
  ticker.port1.onmessage = () => {
    const due = tickers;
    tickers = [];
    due.forEach((fn) => fn());
  };
  function soon(fn, ms) {
    if (!document.hidden) { setTimeout(fn, ms); return; }
    const until = performance.now() + ms;
    const check = () => {
      if (performance.now() >= until) fn();
      else { tickers.push(check); ticker.port2.postMessage(0); }
    };
    check();
  }

  let fadeSeq = 0;
  let fadeDone = null;
  /** Moves the gate to `target` over `ms`. A newer fade takes over (the older one's promise resolves). */
  function fadeTo(target, ms) {
    const seq = ++fadeSeq;
    if (fadeDone) fadeDone();
    const from = gate;
    const start = performance.now();
    return new Promise((resolve) => {
      fadeDone = resolve;
      const step = () => {
        if (seq !== fadeSeq) return;
        const t = ms <= 0 ? 1 : Math.min(1, (performance.now() - start) / ms);
        gate = from + (target - from) * t * t * (3 - 2 * t); // smoothstep: no corners, no clicks
        mediaEls.forEach(applyGate);
        if (t >= 1) {
          fadeDone = null;
          resolve();
        } else {
          soon(step, 10);
        }
      };
      step();
    });
  }

  const playingEl = () => [...mediaEls].find((el) => !el.paused && !el.ended && el.readyState > 2);
  const PAUSED_STATES = [0, 3, 4, 9]; // MusicKit: none, paused, stopped, completed

  /**
   * Resolves once sound has really been coming from the new song for `ms` (its element's time moved that much
   * while MusicKit plays), or after `timeout`, or as soon as it's clear nothing is going to play.
   */
  function soundFlowing(ms, timeout) {
    const started = performance.now();
    let ref = null;
    let refTime = 0;
    return new Promise((resolve) => {
      const t = setInterval(() => {
        const m = mk();
        const el = playingEl();
        const waited = performance.now() - started;
        let done = waited > timeout;
        if (!done && m && !m.isPlaying && PAUSED_STATES.includes(m.playbackState) && waited > 400) done = true;
        if (!done && m && m.isPlaying && el) {
          if (el !== ref) { ref = el; refTime = el.currentTime; } else if (el.currentTime - refTime >= ms / 1000) done = true;
        }
        if (done) { clearInterval(t); resolve(); }
      }, 25);
    });
  }

  // Manual switches (skip, previous, picking a song, a new album, seeking). After a skip, MusicKit keeps playing the
  // old song for about half a second on the same media element, then tears its sound down (on a phone that comes out
  // as a crackle), then starts the next song. So: fade the old song out at once, stay silent through the teardown,
  // and fade in when the element's position has really jumped to the new song (or seek target) and moves on from
  // there. "Something is playing" isn't enough: the old song's tail plays on the very same element, and waiting for
  // that let the crackle through (an earlier version did exactly that).
  const SWITCHES = new Set(['next', 'prev', 'jump', 'playQueue', 'load', 'seek']);
  const SWITCH_FADE_OUT_MS = 120;
  const SWITCH_HOLD_S = 0.05;   // the new position must have played this long before the sound comes back
  const SWITCH_FADE_IN_MS = 150;
  const SWITCH_MAX_MS = 4000;   // never silent longer than this, whatever happens
  const HOLD_MS = 400;          // edit guard: the right song's sound must have flowed this long before it's let through
  const FADE_IN_MS = 400;
  let switchSeq = 0;

  /**
   * Resolves when the playing position has jumped (a different element, or a position change that doesn't match
   * the time that passed) and then advanced SWITCH_HOLD_S normally; or after SWITCH_MAX_MS; or once it's clear
   * nothing is going to play. Resolves to how it ended (useful when debugging).
   */
  function newSoundFlowing(seq) {
    const started = performance.now();
    const m0 = mk();
    const item0 = m0 ? itemId(m0.nowPlayingItem) : null;
    let el = playingEl();
    let lastPos = el ? el.currentTime : 0;
    let lastAt = started;
    let jumpedAt = 0;   // ms after the press
    let from = -1;      // position the new sound started from
    return new Promise((resolve) => {
      const t = setInterval(() => {
        const now = performance.now();
        const waited = now - started;
        const finish = (how) => { clearInterval(t); resolve(how); };
        if (seq !== switchSeq) return finish('replaced by a newer switch');
        if (waited > SWITCH_MAX_MS) return finish(jumpedAt ? `timed out ${Math.round(jumpedAt)} ms after the jump` : 'timed out, no jump seen');
        const m = mk();
        if (m && !m.isPlaying && PAUSED_STATES.includes(m.playbackState) && waited > 600) return finish('paused');
        const cur = playingEl();
        if (!cur) return; // between songs: nothing plays
        const pos = cur.currentTime;
        if (!jumpedAt) {
          // Nothing changed (e.g. "next" on the last song): the same song just played on.
          if (waited > 1500 && m && itemId(m.nowPlayingItem) === item0) return finish('nothing changed');
          const moved = pos - lastPos;
          // A new element, a seek, or the position going backwards (a new song or source starts near 0). Not a
          // jump ahead: Chromium's clock skips forward when queued sound is dropped, while the old song plays on.
          // Standing still is a stall, not a jump.
          if (cur !== el || cur.seeking || moved < -0.2) { jumpedAt = waited; from = -1; }
          el = cur;
          lastPos = pos;
          lastAt = now;
          if (!jumpedAt) return;
        }
        if (cur !== el || cur.seeking || !(m && m.isPlaying)) { el = cur; from = -1; return; }
        if (from < 0) { from = pos; return; }
        if (pos - from >= SWITCH_HOLD_S) finish(`new sound ${Math.round(jumpedAt)} ms after the press`);
      }, 20);
    });
  }

  async function switching(run) {
    resetEditGuard(); // a manual switch replaces the transition an earlier queue edit was waiting for
    editGuard.muted = false;
    const seq = ++switchSeq;
    const m = mk();
    // Paused: nothing to hide, the next song starts from silence anyway. (Loading/waiting between songs, e.g. a
    // second skip during the first one, does count as playing.)
    if (!m || (!m.isPlaying && PAUSED_STATES.includes(m.playbackState))) {
      if (gate !== 1) fadeTo(1, 0);
      return run();
    }
    await fadeTo(0, SWITCH_FADE_OUT_MS);
    const waiting = newSoundFlowing(seq);
    let ok = false;
    try {
      const value = await run();
      ok = true;
      return value;
    } finally {
      if (!ok && seq === switchSeq) { // the switch failed: the old song plays on, let it be heard
        switchSeq++;
        fadeTo(1, SWITCH_FADE_IN_MS);
      }
      waiting.then(() => {
        if (seq !== switchSeq) return; // a newer switch owns the gate
        if (!editGuard.active) fadeTo(1, SWITCH_FADE_IN_MS);
      });
    }
  }

  // Pause and resume, faded like skips. A hard stop clicks, and with the screen off the phone plays from a deeper
  // buffer: the music went on for a moment after a pause and that moment came back on resume, with a crackle.
  // Fading out first makes what's still in the buffer silent; on resume the paused audio output is reopened
  // before the music starts (not up to a second later by a throttled timer, a second stream opening mid-song)
  // and the sound fades in.
  const PAUSE_FADE_MS = 100;
  const RESUME_FADE_MS = 200;
  const isPlayingNow = () => { const m = mk(); return !!m && (m.isPlaying || !PAUSED_STATES.includes(m.playbackState)); };

  async function pausing(run) {
    if (!isPlayingNow()) return run();
    const seq = ++switchSeq; // takes over from a switch's fade-in
    await fadeTo(0, PAUSE_FADE_MS);
    try {
      return await run();
    } finally {
      // Paused: nothing plays, so the gate goes back up (once the element has surely stopped), ready for whatever
      // starts the music next. A pause that didn't take (MusicKit still playing) fades its sound back in.
      soon(() => {
        if (seq === switchSeq && !editGuard.muted) fadeTo(1, isPlayingNow() ? RESUME_FADE_MS : 0);
      }, 50);
    }
  }

  async function resuming(run) {
    if (isPlayingNow()) return run();
    const seq = ++switchSeq;
    const fade = !editGuard.muted; // an edit guard already holding the sound down keeps it
    if (fade) fadeTo(0, 0);
    await wakeAudio();
    let ok = false;
    try {
      const value = await run();
      ok = true;
      return value;
    } finally {
      if (fade && seq === switchSeq) {
        if (!ok) fadeTo(1, 0);
        else soon(() => { if (seq === switchSeq && !editGuard.active) fadeTo(1, RESUME_FADE_MS); }, 30);
      }
    }
  }

  // After a queue edit (move, remove, play next…) MusicKit may already have buffered the song that used to be
  // next. engine.js drops that preload (refreshNextPreload, the desktop fix), but on a phone a moment of the old
  // song can still come out at the change of song. So the next change of song after an edit is played silent
  // until the song that's really next is playing, then faded in. Normal listening is never touched.
  const EDITS = new Set(['move', 'remove', 'playNext', 'playLater']);
  const editGuard = { pending: false, active: false, muted: false, fromItem: null, expected: null, since: 0 };
  function resetEditGuard() {
    editGuard.pending = false;
    editGuard.active = false;
  }
  const itemId = (it) => (it && it.id != null ? String(it.id) : null);
  setInterval(() => {
    const m = mk();
    if (!m || !(editGuard.pending || editGuard.active)) return;
    const now = performance.now();
    if (editGuard.pending && !editGuard.active && m.isPlaying) {
      const remaining = (m.currentPlaybackDuration || 0) - (m.currentPlaybackTime || 0);
      if (remaining > 0 && remaining <= 1.5) {
        editGuard.active = true;
        editGuard.since = now;
        editGuard.fromItem = itemId(m.nowPlayingItem);
        const next = m.queue && m.queue.nextPlayableItem;
        editGuard.expected = itemId(next);
        log('edited queue: muting the change of song until', next ? next.title : '(nothing)', 'plays');
        editGuard.muted = true;
        fadeTo(0, 500);
      }
      return;
    }
    if (!editGuard.active) return;
    const cur = itemId(m.nowPlayingItem);
    const timedOut = now - editGuard.since > 8000;
    if (!timedOut && cur === editGuard.fromItem) return; // still on the old song
    if (!timedOut && editGuard.expected && cur !== editGuard.expected) {
      if (!editGuard.warned) {
        editGuard.warned = true;
        log('edited queue: MusicKit moved to', m.nowPlayingItem ? m.nowPlayingItem.title : '?', 'instead of the new next song; kept silent');
      }
      return;
    }
    editGuard.active = false;
    editGuard.pending = false;
    editGuard.warned = false;
    soundFlowing(HOLD_MS, 3000).then(() => {
      if (editGuard.active) return; // a newer edit guard took over
      editGuard.muted = false;
      fadeTo(1, FADE_IN_MS);
    });
  }, 100);

  // The phone's audio output stays open from the moment music plays until it has been paused for 3 s, and is given
  // back after that. Every song change makes MusicKit pause and empty its media element and start it again, which
  // on its own closes the phone's audio output and opens it again mid-switch. So an inaudible Web Audio stream (a
  // -80 dB constant) runs alongside the music and keeps the output open through it. After 3 s of real pause it's
  // suspended with everything else: multipoint Bluetooth headphones (connected to the phone and a computer at once)
  // follow whichever device has an open audio stream, even a silent one, so a paused phone must not keep one.
  const contexts = new Set();
  ['AudioContext', 'webkitAudioContext'].forEach((name) => {
    const Real = window[name];
    if (typeof Real !== 'function') return;
    const Tracked = function (...args) {
      const ctx = new Real(...args);
      contexts.add(ctx);
      return ctx;
    };
    Tracked.prototype = Real.prototype;
    window[name] = Tracked;
  });
  const RELEASE_AFTER_MS = 3000;
  let keepAlive = null;
  function startKeepAlive() {
    if (keepAlive) return;
    try {
      const ctx = new window.AudioContext({ latencyHint: 'playback' }); // tracked: suspended/resumed with the rest
      const src = ctx.createConstantSource();
      const level = ctx.createGain();
      level.gain.value = GATE_FLOOR; // not exactly 0, so it's never treated as silence
      src.connect(level).connect(ctx.destination);
      src.start();
      if (ctx.state !== 'running') ctx.resume().catch(() => {});
      keepAlive = ctx;
      log('audio output kept open while playing');
    } catch (e) {
      keepAlive = false; // not available: don't retry every second
      log('could not keep the audio output open:', String(e && e.message || e));
    }
  }
  let idleTimer = 0;
  const isIdle = () => {
    const m = mk();
    return !!m && !m.isPlaying && PAUSED_STATES.includes(m.playbackState);
  };
  function releaseAudio() {
    idleTimer = 0;
    if (!isIdle()) return;
    let suspended = 0;
    let paused = 0;
    contexts.forEach((c) => {
      if (c.state === 'running') { c.__orchardHeld = true; suspended++; c.suspend().catch(() => {}); }
    });
    mediaEls.forEach((el) => { if (!el.paused) { paused++; try { el.pause(); } catch (e) { /* ignore */ } } });
    if (suspended || paused) log(`audio released while paused: ${suspended} Web Audio context(s) suspended, ${paused} media element(s) stopped`);
  }
  function watchIdle() {
    if (isIdle()) {
      if (!idleTimer) idleTimer = setTimeout(releaseAudio, RELEASE_AFTER_MS);
    } else {
      clearTimeout(idleTimer);
      idleTimer = 0;
      const m = mk();
      if (m && m.isPlaying && keepAlive === null) startKeepAlive();
      contexts.forEach((c) => {
        if (c.__orchardHeld && c.state === 'suspended') { c.__orchardHeld = false; c.resume().catch(() => {}); }
      });
    }
  }
  setInterval(watchIdle, 1000);

  /** Before music starts again: resumes the Web Audio held while paused (waits for it, at most 300 ms). */
  function wakeAudio() {
    clearTimeout(idleTimer);
    idleTimer = 0;
    const waits = [];
    contexts.forEach((c) => {
      if (c.__orchardHeld && c.state === 'suspended') {
        c.__orchardHeld = false;
        waits.push(c.resume().catch(() => {}));
      }
    });
    if (!waits.length) return Promise.resolve();
    return Promise.race([Promise.all(waits), new Promise((r) => soon(r, 300))]);
  }

  // ---------------------------------------------------------------- commands from Java
  // Returns true at once when the call started (the result follows as a message), or false when the bridge isn't
  // there yet (Apple's page is still loading), so Java can answer "still loading" quickly.
  window.__orchardCall = (id, fn, args) => {
    const api = window.__orchard;
    if (!api || typeof api[fn] !== 'function') return false;
    const list = Array.isArray(args) ? args : [];
    const reply = (o) => post(JSON.stringify({ type: 'reply', id, ...o }));
    const type = fn === 'cmd' && list[0] && list[0].type;
    const run = () => api[fn](...list);
    const m0 = mk();
    const pause = type === 'pause' || (type === 'toggle' && !!m0 && m0.isPlaying); // engine.js's toggle test
    const resume = type === 'play' || (type === 'toggle' && !pause);
    Promise.resolve()
      .then(() => (SWITCHES.has(type) ? switching(run) : pause ? pausing(run) : resume ? resuming(run) : run()))
      .then((value) => {
        if (EDITS.has(type)) { editGuard.pending = true; editGuard.active = false; }
        reply({ ok: true, value: value === undefined ? null : value });
      }, (e) => reply({ ok: false, error: String((e && (e.message || e.description)) || e || 'Unknown error') }));
    setTimeout(watchIdle, 0);
    return true;
  };

  // Desktop Chrome plays Apple Music through Media Source Extensions with Widevine, which is what Orchard is
  // built around. Android's WebView may also claim native HLS support, which would steer MusicKit towards
  // Safari's FairPlay path; it can't decrypt that here. Saying "no HLS" keeps MusicKit on the Chrome path.
  try {
    const realCanPlay = HTMLMediaElement.prototype.canPlayType;
    HTMLMediaElement.prototype.canPlayType = function (type) {
      if (/mpegurl/i.test(String(type || ''))) return '';
      return realCanPlay.call(this, type);
    };
  } catch (e) { /* keep the browser's answer */ }

  // While Apple's page is hidden behind the Orchard UI, don't render it (as engine.js does for the desktop's
  // hidden frame): MusicKit and its media elements play without being rendered. Java switches this.
  let idle = false;
  const css = document.createElement('style');
  css.textContent = 'html[data-orchard-idle] body > :not(audio):not(video) { content-visibility: hidden !important; }';
  const sync = () => {
    const root = document.documentElement;
    if (!root) return;
    if (!css.isConnected) root.appendChild(css); // outside <head>, which Apple's app manages
    root.toggleAttribute('data-orchard-idle', idle);
  };
  window.__orchardIdle = (on) => { idle = !!on; sync(); return idle; };
  document.addEventListener('readystatechange', sync);
  sync();
})();

/*ENGINE_JS*/
