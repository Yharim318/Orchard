package orchard;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;

/**
 * The app page's link to the speaker it controls, like the desktop HostLink. The page runs in the UI WebView and
 * talks to Java over a message channel (it can't reach plain-HTTP addresses from its https origin). When it
 * controls this phone, it's a {@link Hub} client here; when it controls an Orchard computer, this relays that
 * computer's event stream into the page, and {@link #forward} passes its requests on, with this phone's key.
 */
final class HostLink {

    interface Pusher {
        /** Delivers {@code __orchardPush(event, data)} to the page; false when there's no page. */
        boolean push(String event, String json);
    }

    private final class HostClient extends Hub.Client {
        private volatile boolean closed;

        HostClient(String deviceId, String name, String kind) {
            super(deviceId, name, kind);
            local = true;
        }

        @Override
        boolean send(String event, String json) {
            Pusher p = pusher;
            return !closed && p != null && p.push(event, json);
        }
    }

    private final Core app;
    private final ExecutorService worker;
    private volatile Pusher pusher;
    private HostClient current;
    private boolean remote; // the page controls another speaker (its events are relayed)
    private HttpURLConnection relay;

    HostLink(Core app, ExecutorService worker) {
        this.app = app;
        this.worker = worker;
    }

    void setPusher(Pusher p) {
        pusher = p;
    }

    /** Requests the page makes to {@code /__host/...}. */
    synchronized Map<String, Object> handle(String path, Map<String, Object> body) {
        switch (path) {
            case "/__host/connect":
                disconnect();
                current = new HostClient(str(body, "deviceId", "app"), str(body, "name", app.name()), str(body, "kind", "app"));
                return Json.obj("ok", true, "remote", attach(Json.str(body, "speaker")));
            case "/__host/speaker":
                if (current == null) return Json.obj("ok", true);
                stopRelay();
                app.hub().unregister(current);
                return Json.obj("ok", true, "remote", attach(Json.str(body, "speaker")));
            case "/__host/console": // the desktop's log window; the phone's log is adb logcat
                return Json.obj("ok", true, "console", "unavailable");
            default:
                throw new WebServer.HttpError(404, "Not found");
        }
    }

    /** The page reloaded or closed: its client is gone. */
    synchronized void pageGone() {
        disconnect();
    }

    /**
     * Another speaker just handed its playback to this phone ({@code /api/transfer} there). If the page is
     * controlling some other speaker, it switches to this phone, where the music now is.
     */
    synchronized void playbackArrived() {
        if (current != null && remote) current.send("playing-here", "{}");
    }

    /**
     * This speaker just handed its playback to {@code to} ({@code /api/transfer} here, whoever asked for it). If the
     * page is controlling this speaker, it switches to remote-controlling {@code to}, where the music now is.
     */
    synchronized void playbackLeft(Discovery.Peer to) {
        if (current != null && !remote && to != null) {
            current.send("playing-elsewhere", Json.write(Json.obj("id", to.id(), "name", to.name(), "url", to.url())));
        }
    }

    String peerBase(String requested) {
        if (requested == null || requested.trim().isEmpty()) return null;
        Discovery.Peer p = app.linkedPeer(requested.replaceAll("/+$", ""));
        return p == null ? null : p.url();
    }

    private void disconnect() {
        stopRelay();
        remote = false;
        if (current != null) {
            current.closed = true;
            app.hub().unregister(current);
            current = null;
        }
    }

    private boolean attach(String speaker) {
        String base = peerBase(speaker);
        remote = base != null;
        if (base == null) {
            app.hub().register(current);
            return false;
        }
        startRelay(base, current);
        return true;
    }

    private void startRelay(String base, HostClient client) {
        worker.execute(() -> {
            HttpURLConnection c = null;
            try {
                String q = "deviceId=" + enc(client.deviceId) + "&name=" + enc(client.name) + "&kind=" + enc(client.kind);
                c = (HttpURLConnection) new URL(base + "/api/events?" + q).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(45_000); // the other side pings every 15 s
                app.authorize(c, "GET", null);
                synchronized (this) {
                    if (current != client) return;
                    relay = c;
                }
                if (c.getResponseCode() != 200) throw new IllegalStateException("HTTP " + c.getResponseCode());
                try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String event = null;
                    StringBuilder data = new StringBuilder();
                    for (String line; (line = r.readLine()) != null; ) {
                        if (line.startsWith("event:")) event = line.substring(6).trim();
                        else if (line.startsWith("data:")) data.append(line.substring(5).trim());
                        else if (line.isEmpty()) {
                            if (event != null && data.length() > 0) relayEvent(client, event, data.toString());
                            event = null;
                            data.setLength(0);
                        }
                    }
                }
            } catch (Exception e) {
                Log.debug("Speaker relay ended: " + e.getMessage());
            }
            synchronized (this) {
                if (current == client && relay == c) {
                    Log.warn("Lost the connection to the speaker at " + base);
                    relay = null;
                    client.send("relay-lost", "{}");
                }
            }
        });
    }

    /** One event from the other speaker: only well-formed JSON, written out again by our own writer. */
    private static void relayEvent(HostClient client, String event, String data) {
        if (!event.matches("[a-z][a-z-]{0,31}") || data.length() > 4_000_000) return;
        // Who may use *this* phone is only ever answered here: never show another speaker's requests in this page.
        if (event.equals("pair-requests")) return;
        Object parsed;
        try {
            parsed = Json.parse(data);
        } catch (RuntimeException e) {
            return;
        }
        client.send(event, Json.write(parsed));
    }

    private void stopRelay() {
        HttpURLConnection r = relay;
        relay = null;
        if (r != null) worker.execute(r::disconnect); // not on this thread: disconnect can block on network
    }

    // ------------------------------------------------------------------ the page's requests for another speaker

    /** Performs one of the page's requests against a known speaker (X-Orchard-Peer), with this phone's key. */
    WebServer.Response forward(String method, String pathAndQuery, String contentType, String body, String peer) throws Exception {
        if (!pathAndQuery.startsWith("/") || pathAndQuery.startsWith("//") || pathAndQuery.contains("\\")) {
            return WebServer.Response.json(400, Json.obj("error", "Bad path"));
        }
        String base = peerBase(peer);
        if (base == null) return WebServer.Response.json(400, Json.obj("error", "Unknown speaker"));
        HttpURLConnection c = (HttpURLConnection) new URL(base + pathAndQuery).openConnection();
        try {
            String m = method == null ? "GET" : method;
            byte[] bytes = body != null && !"GET".equals(m) ? body.getBytes(StandardCharsets.UTF_8) : null;
            c.setConnectTimeout(5000);
            c.setReadTimeout(60_000);
            c.setRequestMethod(m);
            app.authorize(c, m, bytes); // signed as this phone
            if (contentType != null) c.setRequestProperty("Content-Type", contentType);
            if (bytes != null) {
                c.setDoOutput(true);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int status = c.getResponseCode();
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = AccountLink.readAll(in);
            String type = c.getContentType();
            return WebServer.Response.text(status, type == null ? "application/json" : type, text);
        } finally {
            c.disconnect();
        }
    }

    /**
     * An event for the page from this phone itself (devices asking for access here), delivered even while the page
     * remote-controls another speaker and so isn't one of this phone's hub clients.
     */
    synchronized void pushIfRemote(String event, Object data) {
        if (current != null && remote) current.send(event, Json.write(data));
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String str(Map<String, Object> m, String k, String def) {
        String v = Json.str(m, k);
        return v == null || v.trim().isEmpty() ? def : (v.length() > 64 ? v.substring(0, 64) : v);
    }
}
