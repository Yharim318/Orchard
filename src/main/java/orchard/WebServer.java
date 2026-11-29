package orchard;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/** HTTP front door: the web UI, the Apple Music API proxy, player commands and the live event stream. */
final class WebServer {

    static final class HttpError extends RuntimeException {
        final int status;

        HttpError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private record Cached(long expires, int status, String body) {}

    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("html", "text/html; charset=utf-8"),
            Map.entry("js", "text/javascript; charset=utf-8"),
            Map.entry("css", "text/css; charset=utf-8"),
            Map.entry("svg", "image/svg+xml"),
            Map.entry("png", "image/png"),
            Map.entry("ico", "image/x-icon"),
            Map.entry("json", "application/json"),
            Map.entry("webmanifest", "application/manifest+json"));
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final long CATALOG_TTL_MS = 10 * 60_000;
    private static final int MAX_BODY = 1 << 20;
    /** Bodies being read at once may take this much memory in total (before anything about them is checked). */
    private static final int BODY_BUDGET = 64 << 20;
    /** Header that marks this computer's own Orchard window (see {@link Orchard#localToken}). */
    static final String LOCAL_HEADER = "X-Orchard-Local";
    /** Pages can only run Orchard's own scripts (an injected script tag or event handler does nothing). */
    static final String CSP = "script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'";
    /**
     * What one request has been found to be: its body (read up front: signatures cover it), and whether it is signed,
     * by whom. Kept per thread, never as HttpExchange attributes: those are one map shared by every request on the
     * server (HttpExchange.setAttribute writes to the HttpContext), so one request's verdict would leak into the next.
     * A request is handled start to finish on one (virtual) thread, in {@link #handle}, which clears this after.
     */
    private static final class Call {
        byte[] body = new byte[0];
        Boolean authed;   // null: not checked yet
        String device;    // the id that signed it
    }

    private static final ThreadLocal<Call> CALL = ThreadLocal.withInitial(Call::new);

    private final Orchard app;
    private final ArtworkStore artwork;
    private final ArtCache artCache;
    private final HttpServer server;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Semaphore bodyBudget = new Semaphore(BODY_BUDGET);

    WebServer(Orchard app, String bindAddress, int port, Path dataDir) throws IOException {
        this.app = app;
        this.artwork = new ArtworkStore(dataDir);
        this.artCache = new ArtCache(dataDir);
        // A client must send its request (headers and body) within 30 s, and connections are capped: a client
        // trickling bytes can't hold connections open for ever. (Event streams aren't affected: their request is
        // complete once the headers are in.) Read when the server first starts, so set before creating it.
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null) System.setProperty("sun.net.httpserver.maxReqTime", "30");
        if (System.getProperty("jdk.httpserver.maxConnections") == null) System.setProperty("jdk.httpserver.maxConnections", "512");
        server = HttpServer.create(new InetSocketAddress(bindAddress, port), 64);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
    }

    void start() {
        server.start();
    }

    // ------------------------------------------------------------------ dispatch

    private void handle(HttpExchange ex) {
        CALL.set(new Call());
        try {
            String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
            String path = ex.getRequestURI().getPath();
            if (!hostAllowed(ex.getRequestHeaders().getFirst("Host"))) throw new HttpError(403, "Host not allowed");
            String origin = ex.getRequestHeaders().getFirst("Origin");
            if (origin != null) {
                if (!originAllowed(origin, ex.getRequestHeaders().getFirst("Host"))) {
                    throw new HttpError(403, "Origin not allowed");
                }
                ex.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
                ex.getResponseHeaders().set("Vary", "Origin");
            }
            if (method.equals("OPTIONS")) {
                Headers h = ex.getResponseHeaders();
                h.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
                h.set("Access-Control-Allow-Headers", "Content-Type, " + Access.DEVICE_HEADER + ", " + Access.AUTH_HEADER);
                h.set("Access-Control-Max-Age", "600");
                ex.sendResponseHeaders(204, -1);
                return;
            }
            if (path.startsWith("/api/")) {
                int permits = readBody(ex);
                try {
                    api(ex, method, path);
                } finally {
                    bodyBudget.release(permits);
                }
            } else {
                staticFile(ex, path);
            }
        } catch (HttpError e) {
            sendJson(ex, e.status, Json.obj("error", e.getMessage()));
        } catch (Engine.EngineException e) {
            sendJson(ex, e.status, Json.obj("error", e.getMessage()));
        } catch (Exception | StackOverflowError e) {
            Log.warn("Request failed " + ex.getRequestURI().getRawPath() + ": " + e);
            sendJson(ex, 500, Json.obj("error", "Request failed"));
        } finally {
            CALL.remove();
            ex.close();
        }
    }

    /**
     * Reads the request body up front (it is part of what a signed request covers), within {@link #MAX_BODY} and the
     * shared memory budget. Returns the budget taken, to give back once the request is done.
     */
    private int readBody(HttpExchange ex) throws IOException {
        Headers h = ex.getRequestHeaders();
        String length = h.getFirst("Content-Length");
        boolean chunked = "chunked".equalsIgnoreCase(String.valueOf(h.getFirst("Transfer-Encoding")).trim());
        long declared;
        try {
            declared = length != null ? Long.parseLong(length.trim()) : chunked ? MAX_BODY : 0;
        } catch (NumberFormatException e) {
            throw new HttpError(400, "Bad Content-Length");
        }
        if (declared < 0 || declared > MAX_BODY) throw new HttpError(413, "Request too large");
        int permits = (int) declared;
        if (!bodyBudget.tryAcquire(permits)) throw new HttpError(503, "Busy; try again in a moment.");
        try {
            byte[] bytes = permits == 0 ? new byte[0] : ex.getRequestBody().readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) throw new HttpError(413, "Request too large");
            CALL.get().body = bytes;
            return permits;
        } catch (IOException | RuntimeException e) {
            bodyBudget.release(permits);
            throw e;
        }
    }

    private void api(HttpExchange ex, String method, String path) throws Exception {
        Map<String, String> q = query(ex.getRequestURI());
        if (method.equals("GET") && path.startsWith("/api/artwork/")) {
            artworkImage(ex, path.substring("/api/artwork/".length())); // <img> can't send a key; ids aren't secret
            return;
        }
        boolean local = isLocal(ex);
        if (method.equals("GET") && path.equals("/api/img")) {
            // Apple artwork through the disk cache. Only for the Orchard window on this computer: an <img> can't
            // send a device key, and phones keep their own browser cache of Apple's images anyway.
            if (!local) throw new HttpError(403, "The artwork cache is only for the Orchard window on " + app.name());
            ArtCache.Hit img = artCache.get(q.get("u"));
            ex.getResponseHeaders().set("Content-Type", img.contentType());
            ex.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
            ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            ex.sendResponseHeaders(200, img.bytes().length);
            ex.getResponseBody().write(img.bytes());
            return;
        }
        if (method.equals("POST") && path.equals("/api/img/warm")) {
            if (!local) throw new HttpError(403, "The artwork cache is only for the Orchard window on " + app.name());
            List<String> urls = new java.util.ArrayList<>();
            for (Object o : Json.list(body(ex).get("urls"))) if (o instanceof String u) urls.add(u);
            sendJson(ex, 200, artCache.warm(urls));
            return;
        }
        String route = method + " " + path;
        if (!local && !PUBLIC.contains(route) && !authorized(ex)) {
            sendJson(ex, 401, Json.obj("error", "This device isn't paired with Orchard on " + app.name() + " yet.",
                    "pair", true, "time", System.currentTimeMillis()));
            return;
        }
        if (LOCAL_ONLY.contains(route) && !local) throw new HttpError(403, "Only the Orchard window on " + app.name() + " can do that.");
        switch (route) {
            case "GET /api/access" -> sendJson(ex, 200, Json.obj("paired", local || authorized(ex), "local", local,
                    "signedIn", app.signedIn(), "name", app.name(), "time", System.currentTimeMillis()));
            case "GET /api/info" -> sendJson(ex, 200, local || authorized(ex) ? app.info() : app.publicInfo());
            case "POST /api/pair/request" -> {
                requireSignedIn();
                throttle(ex, "pair", 5_000);
                Map<String, Object> b = body(ex);
                sendJson(ex, 200, app.access().request(Json.str(b, "deviceId"), Json.str(b, "name"), Json.str(b, "kind"),
                        Json.str(b, "pub"), ex.getRemoteAddress().getAddress().getHostAddress()));
            }
            case "GET /api/pair/status" -> sendJson(ex, 200, app.access().requestStatus(q.get("id"), q.get("secret")));
            case "POST /api/pair/claim" -> {
                requireSignedIn();
                throttle(ex, "claim", 1_000);
                Map<String, Object> b = body(ex);
                Map<String, Object> paired = app.access().claim(Json.str(b, "proof"), Json.str(b, "deviceId"));
                if (paired == null) throw new HttpError(403, "That QR code has expired or was used already. Scan the one in the Orchard window again, or ask for access.");
                Log.info("Paired " + Json.str(b, "name") + " (QR code).");
                sendJson(ex, 200, paired);
            }
            case "POST /api/peer/verify" -> {
                Map<String, Object> b = body(ex);
                String from = Json.str(b, "from");
                String nonce = Json.str(b, "nonce");
                if (!Access.validDeviceId(from) || !Access.validNonce(nonce)) throw new HttpError(400, "Bad challenge");
                sendJson(ex, 200, Json.obj("id", app.id(), "proofs", app.access().peerProofs(from, app.id(), nonce)));
            }
            case "POST /api/pair/invite" -> {
                requireSignedIn();
                sendJson(ex, 200, app.access().invite());
            }
            case "GET /api/pair/pending" -> sendJson(ex, 200, app.access().pending());
            case "POST /api/pair/decide" -> {
                Map<String, Object> b = body(ex);
                app.access().decide(Json.str(b, "id"), Json.bool(b, "allow"));
                sendJson(ex, 200, Json.obj("ok", true));
            }
            case "POST /api/pair/reset" -> {
                app.access().reset("all devices removed in Settings");
                app.hub().dropRemote();
                sendJson(ex, 200, Json.obj("ok", true));
            }
            case "POST /api/link/start", "POST /api/link/proved", "POST /api/link/finish" -> {
                if (path.endsWith("/start")) throttle(ex, "link", 3_000);
                sendJson(ex, 200, app.link().handle(path, body(ex)));
            }
            default -> routes(ex, method, path, q);
        }
    }

    /** Asked without a key: what a device needs to get one (and the computers' account and identity checks). */
    private static final Set<String> PUBLIC = Set.of("GET /api/info", "GET /api/access", "POST /api/pair/request",
            "GET /api/pair/status", "POST /api/pair/claim", "POST /api/link/start", "POST /api/link/proved",
            "POST /api/link/finish", "POST /api/peer/verify");
    /** Only the signed-in computer itself (the Orchard window) decides who gets in. */
    private static final Set<String> LOCAL_ONLY = Set.of("POST /api/pair/invite", "GET /api/pair/pending",
            "POST /api/pair/decide", "POST /api/pair/reset");

    /**
     * This computer's own Orchard window: from this computer, carrying the secret only Orchard's window requests
     * carry. Not just "from 127.0.0.1": every program on this computer can connect from there.
     */
    private boolean isLocal(HttpExchange ex) {
        InetSocketAddress remote = ex.getRemoteAddress();
        if (remote == null || remote.getAddress() == null || !remote.getAddress().isLoopbackAddress()) return false;
        String token = ex.getRequestHeaders().getFirst(LOCAL_HEADER);
        return token != null && java.security.MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                app.localToken().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The request is signed by a paired device or linked computer (headers, or query parameters for event streams;
     * see {@link Access#verify}). Checked once per request: a signature is only accepted once.
     */
    private boolean authorized(HttpExchange ex) {
        Call call = CALL.get();
        if (call.authed != null) return call.authed;
        Headers h = ex.getRequestHeaders();
        Map<String, String> q = query(ex.getRequestURI());
        String device = h.getFirst(Access.DEVICE_HEADER);
        String auth = h.getFirst(Access.AUTH_HEADER);
        if (device == null) device = q.get(Access.DEVICE_PARAM);
        if (auth == null) auth = q.get(Access.AUTH_PARAM);
        URI uri = ex.getRequestURI();
        boolean ok = app.access().verify(device, auth, ex.getRequestMethod(), Access.target(uri.getRawPath(), uri.getRawQuery()),
                bodyBytes(ex));
        call.authed = ok;
        call.device = ok ? device : null;
        return ok;
    }

    private void requireSignedIn() {
        if (!app.signedIn()) throw new HttpError(409, "Sign in to Apple Music in Orchard on " + app.name() + " first.");
    }

    private final Map<String, Long> lastHit = new ConcurrentHashMap<>();

    /**
     * At most one such request per address every {@code ms} (pairing requests, link attempts). IPv6 addresses count
     * per /64 (one device can use any address in its /64), and old entries are dropped, never the whole table.
     */
    private void throttle(HttpExchange ex, String what, long ms) {
        String who = what + " " + Net.throttleKey(ex.getRemoteAddress().getAddress());
        long now = System.currentTimeMillis();
        if (lastHit.size() > 2000) lastHit.values().removeIf(t -> now - t > 60_000);
        Long last = lastHit.put(who, now);
        if (last != null && now - last < ms) throw new HttpError(429, "Too many requests; try again in a moment.");
    }

    private void routes(HttpExchange ex, String method, String path, Map<String, String> q) throws Exception {
        switch (method + " " + path) {
            case "GET /api/state" -> sendJson(ex, 200, app.state());
            case "GET /api/speakers" -> sendJson(ex, 200, app.speakers());
            case "GET /api/events" -> events(ex, q, isLocal(ex));
            case "POST /api/cmd" -> {
                Map<String, Object> cmd = body(ex);
                Map<String, Object> result = app.engine().command(cmd);
                // "load" is what another speaker's /api/transfer sends: the window follows the music here.
                if ("load".equals(Json.str(cmd, "type"))) app.engine().hostLink().playbackArrived();
                sendJson(ex, 200, result);
            }
            case "GET /api/queue" -> sendJson(ex, 200, app.engine().queueItems(
                    intQuery(q, "start", 0), intQuery(q, "count", 200)));
            case "GET /api/am" -> appleGet(ex, q.get("path"));
            case "POST /api/am" -> appleWrite(ex, body(ex));
            case "GET /api/artwork" -> sendJson(ex, 200, Json.obj("items", artwork.list()));
            case "POST /api/artwork" -> artworkWrite(ex, body(ex));
            case "POST /api/signin" -> {
                app.engine().signIn();
                sendJson(ex, 200, Json.obj("ok", true));
            }
            case "POST /api/signout" -> {
                app.engine().signOut();
                cache.clear();
                app.signedOut(); // every paired device and linked computer belonged to that account
                sendJson(ex, 200, Json.obj("ok", true));
            }
            case "POST /api/engine-window" -> {
                app.engine().showEngine(null);
                sendJson(ex, 200, Json.obj("ok", true));
            }
            case "POST /api/transfer" -> transfer(ex, body(ex));
            case "POST /api/peer/change" -> peerChange(ex, body(ex));
            case "GET /api/update" -> sendJson(ex, 200, app.updater().status());
            case "POST /api/update" -> {
                Map<String, Object> b = body(ex);
                Updater u = app.updater();
                Object on = b.get("enabled");
                String action = Json.str(b, "action");
                if (on instanceof Boolean e) sendJson(ex, 200, u.setEnabled(e));
                else if ("check".equals(action)) sendJson(ex, 200, u.checkNow());
                else if ("restart".equals(action)) sendJson(ex, 200, u.restartNow());
                else throw new HttpError(400, "Expected {enabled: true|false} or {action: \"check\"|\"restart\"}");
            }
            default -> throw new HttpError(404, "Not found");
        }
    }

    // ------------------------------------------------------------------ endpoints

    private void events(HttpExchange ex, Map<String, String> q, boolean local) throws IOException, InterruptedException {
        String deviceId = limit(q.getOrDefault("deviceId", "unknown"), 64);
        String name = limit(q.getOrDefault("name", "Browser"), 60);
        String kind = limit(q.getOrDefault("kind", "browser"), 20);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-cache");
        h.set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
        try (OutputStream out = ex.getResponseBody()) {
            out.write("retry: 2000\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            Hub.SseClient client = new Hub.SseClient(deviceId, name, kind, out);
            client.local = local;
            app.hub().serve(client);
        }
    }

    private void appleGet(HttpExchange ex, String path) throws IOException {
        validateApplePath(path);
        boolean cacheable = path.startsWith("/v1/catalog/");
        if (cacheable) {
            Cached c = cache.get(path);
            if (c != null && c.expires() > System.currentTimeMillis()) {
                send(ex, c.status(), "application/json; charset=utf-8", c.body());
                return;
            }
        }
        Map<String, Object> r = app.engine().api("GET", path, null);
        int status = r.get("status") instanceof Number n ? n.intValue() : 502;
        String body = Json.str(r, "body");
        if (body == null || body.isEmpty()) body = "{}";
        if (cacheable && status == 200) {
            if (cache.size() > 400) cache.clear();
            cache.put(path, new Cached(System.currentTimeMillis() + CATALOG_TTL_MS, status, body));
        }
        send(ex, status, "application/json; charset=utf-8", body);
    }

    /** A linked computer passing on a library change made through it (see {@link Orchard#announceChange}). */
    private void peerChange(HttpExchange ex, Map<String, Object> c) {
        String device = CALL.get().device; // the id that signed this request (checked: not a public route)
        if (device == null || !device.startsWith("pc:") || !app.access().isLinked(device.substring(3))) {
            throw new HttpError(403, "Only linked Orchard computers can send changes");
        }
        // Passed on to every client here: rebuilt from checked fields only, never forwarded as received.
        String changeId = Json.str(c, "id");
        String method = String.valueOf(Json.str(c, "method")).toUpperCase(Locale.ROOT);
        String path = Json.str(c, "path");
        if (changeId == null || !changeId.matches("[A-Za-z0-9-]{8,64}") || !"library".equals(Json.str(c, "kind"))
                || !WRITE_METHODS.contains(method)) {
            throw new HttpError(400, "Bad change");
        }
        validateApplePath(path);
        app.announceChange(Json.obj("id", changeId, "kind", "library", "method", method, "path", path,
                "by", deviceIdOrNull(Json.str(c, "by")), "from", device.substring(3),
                "at", System.currentTimeMillis()), true);
        sendJson(ex, 200, Json.obj("ok", true));
    }

    private static String deviceIdOrNull(String s) {
        return s != null && s.matches("[A-Za-z0-9:._-]{1,64}") ? s : null;
    }

    private void appleWrite(HttpExchange ex, Map<String, Object> req) throws IOException {
        String method = String.valueOf(req.get("method")).toUpperCase(Locale.ROOT);
        String path = Json.str(req, "path");
        if (!WRITE_METHODS.contains(method)) throw new HttpError(400, "Unsupported method");
        validateApplePath(path);
        // A device could otherwise add (or rename a playlist to) the playlist that proves "this computer is on your
        // account" for a link it starts itself, and so get this computer's keyring (see AccountLink).
        if (AccountLink.touchesProofName(path, req.get("body"))) throw new HttpError(403, "That playlist name is reserved by Orchard.");
        Map<String, Object> r = app.engine().api(method, path, req.get("body"));
        int status = r.get("status") instanceof Number n ? n.intValue() : 502;
        String body = Json.str(r, "body");
        // Every other open Orchard (here, phones, linked computers) shows the change at once. "origin" is the
        // device that made it: that one has shown it already.
        if (status >= 200 && status < 300) app.libraryChanged(method, path, deviceIdOrNull(Json.str(req, "origin")));
        // Edits and deletes usually answer "204 No Content", which must not carry a body.
        if (status == 204) body = "";
        else if (body == null || body.isEmpty()) body = "{}";
        send(ex, status, "application/json; charset=utf-8", body);
    }

    /** Custom playlist artwork (see {@link ArtworkStore}). URLs carry ?v=version, so they can be cached for long. */
    private void artworkImage(HttpExchange ex, String id) throws IOException {
        ArtworkStore.Image img = artwork.get(id);
        if (img == null) throw new HttpError(404, "No custom artwork");
        ex.getResponseHeaders().set("Content-Type", img.contentType());
        ex.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(200, img.bytes().length);
        ex.getResponseBody().write(img.bytes());
    }

    private void artworkWrite(HttpExchange ex, Map<String, Object> req) throws IOException {
        String op = Json.str(req, "op");
        String id = Json.str(req, "id");
        if ("delete".equals(op)) {
            artwork.delete(id);
            artworkChanged(id, null, Json.str(req, "origin"));
            sendJson(ex, 200, Json.obj("ok", true));
        } else if ("put".equals(op)) {
            Long version = artwork.put(id, Json.str(req, "upload"), intArg(req, "part"), intArg(req, "parts"), Json.str(req, "data"));
            if (version != null) artworkChanged(id, version, Json.str(req, "origin")); // the last part arrived
            sendJson(ex, 200, version == null ? Json.obj("ok", true) : Json.obj("ok", true, "version", version));
        } else {
            throw new HttpError(400, "Unknown artwork operation");
        }
    }

    /** A playlist picture kept on this computer changed: this computer's clients show it at once. */
    private void artworkChanged(String playlistId, Long version, String origin) {
        app.announceChange(Json.obj("id", java.util.UUID.randomUUID().toString(), "kind", "artwork",
                "playlist", playlistId, "version", version, "by", deviceIdOrNull(origin)), false);
    }

    private static int intQuery(Map<String, String> q, String key, int def) {
        try {
            String v = q.get(key);
            return v == null ? def : Math.max(0, Integer.parseInt(v.trim()));
        } catch (NumberFormatException e) {
            throw new HttpError(400, "Invalid " + key);
        }
    }

    private static int intArg(Map<String, Object> m, String key) {
        return m.get(key) instanceof Number n ? n.intValue() : -1;
    }

    private static void validateApplePath(String path) {
        if (path == null || !path.startsWith("/v1/") || path.length() > 4000
                || path.contains("..") || path.chars().anyMatch(c -> c < 0x20)) {
            throw new HttpError(400, "Invalid Apple Music API path");
        }
    }

    /** Hands playback to another Orchard speaker on the network, then pauses here. */
    private void transfer(HttpExchange ex, Map<String, Object> req) throws Exception {
        String to = Json.str(req, "to");
        Discovery.Peer peer = app.linkedPeer(to);
        if (peer == null) throw new HttpError(400, "Unknown speaker");
        Map<String, Object> load = app.engine().exportQueue();
        load.put("type", "load");
        URI uri = URI.create(peer.url() + "/api/cmd");
        byte[] payload = Json.write(load).getBytes(StandardCharsets.UTF_8);
        HttpRequest request = app.authorize(HttpRequest.newBuilder(uri), "POST", uri, payload)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            String msg = "The other speaker could not start playback";
            try {
                msg = Json.str(Json.parseObject(resp.body()), "error");
            } catch (RuntimeException ignored) {
                // keep generic message
            }
            throw new HttpError(502, msg);
        }
        try {
            app.engine().command(Json.obj("type", "pause"));
        } catch (RuntimeException e) {
            Log.warn("Transferred playback but could not pause locally: " + e.getMessage());
        }
        app.engine().hostLink().playbackLeft(peer); // the window here follows the music, as a remote
        sendJson(ex, 200, Json.obj("ok", true, "speaker", Json.obj("id", peer.id(), "name", peer.name(), "url", peer.url())));
    }

    private void staticFile(HttpExchange ex, String path) throws IOException {
        if (path.contains("..")) throw new HttpError(400, "Bad path");
        if (path.equals("/") || path.isEmpty()) path = "/index.html";
        InputStream in = WebServer.class.getResourceAsStream("/web" + path);
        if (in == null && !path.substring(path.lastIndexOf('/') + 1).contains(".")) {
            path = "/index.html";
            in = WebServer.class.getResourceAsStream("/web/index.html");
        }
        if (in == null) throw new HttpError(404, "Not found");
        byte[] bytes;
        try (InputStream stream = in) {
            bytes = stream.readAllBytes();
        }
        String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        ex.getResponseHeaders().set("Content-Type", TYPES.getOrDefault(ext, "application/octet-stream"));
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        if (ext.equals("html")) ex.getResponseHeaders().set("Content-Security-Policy", CSP);
        // Browsers keep the files and ask "still this version?" each time; an unchanged file is answered with a
        // bodyless 304, so a phone on weak Wi-Fi doesn't download the whole app again on every start.
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        String etag = etag(bytes);
        ex.getResponseHeaders().set("ETag", etag);
        String ifNoneMatch = ex.getRequestHeaders().getFirst("If-None-Match");
        if (ifNoneMatch != null && List.of(ifNoneMatch.split("\\s*,\\s*")).contains(etag)) {
            ex.sendResponseHeaders(304, -1);
            return;
        }
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    private static String etag(byte[] bytes) {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(bytes);
        return "\"" + Long.toHexString(crc.getValue()) + "-" + Integer.toHexString(bytes.length) + "\"";
    }

    // ------------------------------------------------------------------ security

    /** Blocks DNS-rebinding: only accept requests addressed to an IP, localhost, our hostname or *.local. */
    private boolean hostAllowed(String hostHeader) {
        if (hostHeader == null) return true;
        String host = stripPort(hostHeader).toLowerCase(Locale.ROOT);
        return host.equals("localhost") || Net.isIpLiteral(host) || host.endsWith(".local")
                || host.endsWith(".ts.net") || host.equalsIgnoreCase(app.hostname());
    }

    /** Only our own UI (any of our addresses) and other Orchard speakers may call the API from a browser. */
    private boolean originAllowed(String origin, String hostHeader) {
        try {
            URI u = URI.create(origin);
            if (!"http".equals(u.getScheme()) || u.getHost() == null) return false;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            int port = u.getPort() == -1 ? 80 : u.getPort();
            // Same-origin requests (the page this server served, under whatever address the device used).
            // The Host header itself already passed the DNS-rebinding check.
            if (hostHeader != null && (host + ":" + port).equalsIgnoreCase(hostHeader.contains(":")
                    ? hostHeader : hostHeader + ":80")) {
                return true;
            }
            if (port == app.port() && (host.equals("localhost") || host.equals("127.0.0.1")
                    || host.equals("[::1]") || host.equalsIgnoreCase(app.hostname())
                    || host.equalsIgnoreCase(app.hostname() + ".local")
                    || app.lanAddresses().contains(host))) {
                return true;
            }
            // A linked computer, at an address that proved it is that computer (its UI controlling this speaker).
            return app.linkedPeer("http://" + u.getHost() + ":" + port) != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String stripPort(String host) {
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            return end > 0 ? host.substring(0, end + 1) : host;
        }
        int colon = host.lastIndexOf(':');
        return colon > 0 ? host.substring(0, colon) : host;
    }

    // ------------------------------------------------------------------ helpers

    private static byte[] bodyBytes(HttpExchange ex) {
        return CALL.get().body;
    }

    private static Map<String, Object> body(HttpExchange ex) {
        String text = new String(bodyBytes(ex), StandardCharsets.UTF_8);
        if (text.isBlank()) return new LinkedHashMap<>();
        try {
            return Json.parseObject(text);
        } catch (IllegalArgumentException e) {
            throw new HttpError(400, "Invalid JSON: " + e.getMessage());
        }
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> out = new LinkedHashMap<>();
        String raw = uri.getRawQuery();
        if (raw == null) return out;
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            try {
                String k = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8);
                String v = eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
                out.put(k, v);
            } catch (IllegalArgumentException e) {
                throw new HttpError(400, "Bad query string");
            }
        }
        return out;
    }

    private static String limit(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static void sendJson(HttpExchange ex, int status, Object body) {
        send(ex, status, "application/json; charset=utf-8", Json.write(body));
    }

    private static void send(HttpExchange ex, int status, String type, String body) {
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", type);
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) ex.getResponseBody().write(bytes);
        } catch (IOException e) {
            Log.debug("Client went away: " + e.getMessage());
        }
    }
}
