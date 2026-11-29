// Android only. Runs at document start in the Orchard UI page (https://appassets.androidplatform.net/assets/web/),
// before the shared UI scripts (web/js). The UI was written to talk to an Orchard server over HTTP:
// fetch('/api/...') and EventSource('/api/events'). The Android app has no server (a port on the phone would let
// any app use the Apple Music account), so this file hands those requests to Java over a private message channel
// (window.orchardHost, injected by UiPage.java into this page's origin only) and the UI files run unchanged.
// Pictures (<img src="/api/img?…">, /api/artwork/…) are plain page loads, which Java answers directly.
//
// Java -> page messages are plain text, to avoid re-encoding big Apple Music answers:
//   R<id>\n<status>\n<content-type>\n<body>     the answer to request <id>
//   E<stream>\n<event>\n<json>                  one live event for event stream <stream>
//   P0\n<event>\n<json>                        one live event for window.__orchardPush (the app's own channel,
//                                              as the desktop app window gets them over DevTools)
(() => {
  const host = window.orchardHost;
  if (!host || window.__orchardAndroid) return;
  window.__orchardAndroid = true;

  let seq = 0;
  const waiting = new Map(); // request id -> { resolve, reject }
  const streams = new Map(); // stream id -> BridgeEventSource
  const send = (msg) => host.postMessage(JSON.stringify(msg));

  host.onmessage = (e) => {
    const text = String(e.data);
    const nl = text.indexOf('\n');
    if (nl < 1) return;
    const kind = text[0];
    const id = Number(text.slice(1, nl));
    if (kind === 'R') {
      const w = waiting.get(id);
      if (!w) return;
      waiting.delete(id);
      const a = text.indexOf('\n', nl + 1);
      const b = text.indexOf('\n', a + 1);
      const status = Number(text.slice(nl + 1, a)) || 500;
      const type = text.slice(a + 1, b);
      const body = text.slice(b + 1);
      const empty = status === 204 || status === 205 || status === 304;
      w.resolve(new Response(empty ? null : body, { status, headers: { 'Content-Type': type } }));
    } else if (kind === 'P') {
      const a = text.indexOf('\n', nl + 1);
      let data;
      try { data = JSON.parse(text.slice(a + 1)); } catch (err) { return; }
      if (typeof window.__orchardPush === 'function') window.__orchardPush(text.slice(nl + 1, a), data);
    } else if (kind === 'E') {
      const s = streams.get(id);
      if (!s) return;
      const a = text.indexOf('\n', nl + 1);
      s._event(text.slice(nl + 1, a), text.slice(a + 1));
    }
  };

  // ---------------------------------------------------------------- fetch('/api/...'), fetch('/__host/...')
  const realFetch = window.fetch.bind(window);
  const isPicture = (path) => /^\/api\/(img(\?|$)|artwork\/[^/?]+)/.test(path);

  window.fetch = function (input, init) {
    let url;
    try {
      url = new URL(input instanceof Request ? input.url : String(input), location.href);
    } catch (e) {
      return realFetch(input, init);
    }
    const path = url.pathname + url.search;
    const ours = url.pathname.startsWith('/api/') || url.pathname.startsWith('/__host/');
    if (url.origin !== location.origin || !ours || isPicture(path)) {
      return realFetch(input, init);
    }
    return (async () => {
      const opts = init || {};
      const method = String(opts.method || (input instanceof Request ? input.method : 'GET')).toUpperCase();
      let body = opts.body;
      if (body == null && input instanceof Request && method !== 'GET' && method !== 'HEAD') body = await input.text();
      if (body != null && typeof body !== 'string') body = await new Response(body).text();
      const signal = opts.signal || (input instanceof Request ? input.signal : null);
      // Headers Java needs: X-Orchard-Peer (a request for another speaker) and Content-Type.
      const headers = {};
      new Headers(opts.headers || (input instanceof Request ? input.headers : undefined)).forEach((v, k) => { headers[k] = v; });
      if (signal && signal.aborted) throw new DOMException('The request was aborted', 'AbortError');
      const id = ++seq;
      return new Promise((resolve, reject) => {
        waiting.set(id, { resolve, reject });
        if (signal) {
          signal.addEventListener('abort', () => {
            if (waiting.delete(id)) reject(new DOMException('The request was aborted', 'AbortError'));
          });
        }
        send({ t: 'req', id, method, path, headers, body: body == null ? null : body });
      });
    })();
  };

  // ---------------------------------------------------------------- EventSource('/api/events')
  const RealEventSource = window.EventSource;

  class BridgeEventSource extends EventTarget {
    constructor(url) {
      super();
      this.url = url.href;
      this.withCredentials = false;
      this.readyState = 0;
      this.onopen = null;
      this.onmessage = null;
      this.onerror = null;
      this._id = ++seq;
      streams.set(this._id, this);
      const q = url.searchParams;
      send({ t: 'connect', id: this._id, deviceId: q.get('deviceId'), name: q.get('name'), kind: q.get('kind') });
    }

    _event(event, data) {
      if (this.readyState === 2) return;
      if (this.readyState === 0) {
        this.readyState = 1;
        const open = new Event('open');
        this.dispatchEvent(open);
        if (this.onopen) this.onopen(open);
      }
      const e = new MessageEvent(event, { data, origin: location.origin });
      this.dispatchEvent(e);
      if (event === 'message' && this.onmessage) this.onmessage(e);
    }

    close() {
      if (this.readyState === 2) return;
      this.readyState = 2;
      streams.delete(this._id);
      send({ t: 'disconnect', id: this._id });
    }
  }

  function EventSource(url, opts) {
    const u = new URL(String(url), location.href);
    if (u.origin === location.origin && u.pathname === '/api/events') return new BridgeEventSource(u);
    return new RealEventSource(url, opts);
  }
  EventSource.CONNECTING = 0;
  EventSource.OPEN = 1;
  EventSource.CLOSED = 2;
  EventSource.prototype = RealEventSource.prototype;
  window.EventSource = EventSource;

  // ---------------------------------------------------------------- Android back button
  // Closes what's open on top (a dialog, menu, the devices panel, the full-screen player) the way a keyboard user
  // would, with Escape (or a tap outside for the devices panel). Returns false when nothing closed, so the app
  // goes back a page instead.
  const OPEN = '.dlg-back, #menu:not([hidden]), #popover:not([hidden]), #fullplayer:not([hidden])';
  window.__orchardBack = () => {
    const before = document.querySelectorAll(OPEN).length;
    if (!before) return false;
    const target = document.activeElement && document.activeElement !== document.body ? document.activeElement : document;
    target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true, cancelable: true }));
    if (document.querySelectorAll(OPEN).length < before) return true;
    document.body.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true }));
    return document.querySelectorAll(OPEN).length < before;
  };
})();
