package orchard;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Orchard API on the phone, with the desktop WebServer's routes and rules. Two ways in:
 * <ul>
 *   <li>{@link #local}: the app's own page, over its private message channel ({@link UiPage}). Trusted, like the
 *       Orchard window on a computer.</li>
 *   <li>{@link #lan}: browsers and Orchard computers on the network ({@link LanServer}), when the phone is their
 *       speaker. They need a key: devices paired here (QR code / asking), or computers linked through the same
 *       Apple Music account (see {@link Access}, {@link AccountLink}).</li>
 * </ul>
 * (The class keeps the desktop's name so shared code throwing {@code WebServer.HttpError} compiles unchanged.)
 */
final class WebServer {

    static final class HttpError extends RuntimeException {
        final int status;

        HttpError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    record Response(int status, String contentType, byte[] body) {
        static Response json(int status, Object data) {
            return new Response(status, JSON, Json.write(data).getBytes(StandardCharsets.UTF_8));
        }

        static Response text(int status, String type, String body) {
            return new Response(status, type, body.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * One API request, from either side. {@code signed}: a network request signed by a paired device or linked
     * computer ({@code device}); see {@link Access#verify}. Checked once, when the request arrives.
     */
    private record Req(String method, String path, Map<String, String> query, Map<String, String> headers,
            String body, boolean local, java.net.InetAddress remote, boolean signed, String device) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        String remoteIp() {
            return remote == null ? "?" : remote.getHostAddress();
        }
    }

    private record Cached(long expires, int status, String body) {}

    private static final String JSON = "application/json; charset=utf-8";
    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "svg", "image/svg+xml",
            "png", "image/png",
            "ico", "image/x-icon",
            "json", "application/json",
            "webmanifest", "application/manifest+json");
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final long CATALOG_TTL_MS = 10 * 60_000;
    static final int MAX_BODY = 4 << 20;
    /** Asked without a key: what a device needs to get one (and the account check between Orchards). */
    private static final Set<String> PUBLIC = Set.of("GET /api/info", "GET /api/access", "POST /api/pair/request",
            "GET /api/pair/status", "POST /api/pair/claim", "POST /api/link/start", "POST /api/link/proved",
            "POST /api/link/finish", "POST /api/peer/verify");
    /** Pages can only run Orchard's own scripts (an injected script tag or event handler does nothing). */
    private static final String CSP = "script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'";
    /** Only the phone's own page decides who gets in. */
    private static final Set<String> LOCAL_ONLY = Set.of("POST /api/pair/invite", "GET /api/pair/pending",
            "POST /api/pair/decide", "POST /api/pair/reset");

    private final Core app;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, Long> lastHit = new ConcurrentHashMap<>();

    WebServer(Core app) {
        this.app = app;
    }

    // ------------------------------------------------------------------ the app's own page

    /** A request from the app's page. With {@code X-Orchard-Peer} it's meant for another speaker. Never throws. */
    Response local(String method, String pathAndQuery, Map<String, String> headers, String body) {
        try {
            method = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
            String peer = headers.get("x-orchard-peer");
            if (peer != null && !peer.trim().isEmpty()) {
                return app.hostLink().forward(method, pathAndQuery, headers.get("content-type"), body, peer);
            }
            int q = pathAndQuery.indexOf('?');
            String path = q < 0 ? pathAndQuery : pathAndQuery.substring(0, q);
            return handle(new Req(method, path, query(q < 0 ? null : pathAndQuery.substring(q + 1)), headers, body, true,
                    null, false, null));
        } catch (Exception e) {
            Log.warn("Request failed " + pathAndQuery + ": " + e);
            return Response.json(502, Json.obj("error", String.valueOf(e.getMessage())));
        }
    }

    // ------------------------------------------------------------------ the network

    /** A request from the network ({@link LanServer}). */
    void lan(LanServer.Exchange ex) throws Exception {
        String host = ex.header("Host");
        if (!hostAllowed(host)) {
            send(ex, Response.json(403, Json.obj("error", "Host not allowed")));
            return;
        }
        String origin = ex.header("Origin");
        if (origin != null) {
            if (!originAllowed(origin, host)) {
                send(ex, Response.json(403, Json.obj("error", "Origin not allowed")));
                return;
            }
            ex.responseHeaders.put("Access-Control-Allow-Origin", origin);
            ex.responseHeaders.put("Vary", "Origin");
        }
        if (ex.method.equals("OPTIONS")) {
            ex.responseHeaders.put("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            ex.responseHeaders.put("Access-Control-Allow-Headers", "Content-Type, " + Access.DEVICE_HEADER + ", " + Access.AUTH_HEADER);
            ex.responseHeaders.put("Access-Control-Max-Age", "600");
            ex.send(204, null, null);
            return;
        }
        if (!ex.path.startsWith("/api/")) {
            staticFile(ex);
            return;
        }
        Map<String, String> q = query(ex.rawQuery);
        String device = ex.header(Access.DEVICE_HEADER);
        String auth = ex.header(Access.AUTH_HEADER);
        if (device == null) device = q.get(Access.DEVICE_PARAM);
        if (auth == null) auth = q.get(Access.AUTH_PARAM);
        boolean signed = auth != null && app.access().verify(device, auth, ex.method, Access.target(ex.path, ex.rawQuery), ex.body);
        Req r = new Req(ex.method, ex.path, q, ex.headers, ex.bodyText(), false, ex.remote, signed, signed ? device : null);
        if (r.method().equals("GET") && r.path().equals("/api/events")) {
            if (!authorized(r)) {
                send(ex, unpaired());
                return;
            }
            events(ex, r);
            return;
        }
        send(ex, handle(r));
    }

    private static void send(LanServer.Exchange ex, Response r) throws IOException {
        boolean picture = r.status() == 200 && r.contentType().startsWith("image/");
        ex.responseHeaders.put("Cache-Control", picture ? "public, max-age=31536000, immutable" : "no-store");
        ex.responseHeaders.put("X-Content-Type-Options", "nosniff");
        ex.send(r.status(), r.contentType(), r.body());
    }

    private void events(LanServer.Exchange ex, Req r) throws IOException, InterruptedException {
        String deviceId = limit(r.query().getOrDefault("deviceId", "unknown"), 64);
        String name = limit(r.query().getOrDefault("name", "Browser"), 60);
        String kind = limit(r.query().getOrDefault("kind", "browser"), 20);
        ex.responseHeaders.put("Cache-Control", "no-cache");
        ex.responseHeaders.put("X-Accel-Buffering", "no");
        OutputStream out = ex.stream(200, "text/event-stream; charset=utf-8");
        out.write("retry: 2000\n\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
        app.hub().serve(new Hub.SseClient(deviceId, name, kind, out));
    }

    private void staticFile(LanServer.Exchange ex) throws IOException {
        String path = ex.path;
        if (path.contains("..")) {
            send(ex, Response.json(400, Json.obj("error", "Bad path")));
            return;
        }
        if (path.equals("/") || path.isEmpty()) path = "/index.html";
        byte[] bytes = app.assetBytes("web" + path);
        if (bytes == null && !path.substring(path.lastIndexOf('/') + 1).contains(".")) {
            path = "/index.html";
            bytes = app.assetBytes("web/index.html");
        }
        if (bytes == null) {
            send(ex, Response.json(404, Json.obj("error", "Not found")));
            return;
        }
        String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        ex.responseHeaders.put("Cache-Control", "no-cache");
        ex.responseHeaders.put("X-Content-Type-Options", "nosniff");
        if (ext.equals("html")) ex.responseHeaders.put("Content-Security-Policy", CSP);
        ex.send(200, TYPES.getOrDefault(ext, "application/octet-stream"), bytes);
    }

    // ------------------------------------------------------------------ routes (both sides)

    private Response handle(Req r) {
        try {
            if (r.body() != null && r.body().length() > MAX_BODY) throw new HttpError(413, "Request too large");
            return route(r);
        } catch (HttpError e) {
            return Response.json(e.status, Json.obj("error", e.getMessage()));
        } catch (Engine.EngineException e) {
            return Response.json(e.status, Json.obj("error", e.getMessage()));
        } catch (Exception e) {
            Log.warn("Request failed " + r.path() + ": " + e);
            return Response.json(500, Json.obj("error", String.valueOf(e.getMessage())));
        }
    }

    private Response route(Req r) throws Exception {
        String method = r.method();
        String path = r.path();
        Map<String, String> q = r.query();
        if (method.equals("GET") && path.startsWith("/api/artwork/")) return artworkImage(path.substring("/api/artwork/".length()));
        if (path.equals("/api/img") || path.equals("/api/img/warm")) {
            // The artwork cache is for this phone's own page; other devices load Apple's pictures themselves.
            if (!r.local()) throw new HttpError(403, "The artwork cache is only for the Orchard app on " + app.name());
            if (method.equals("GET") && path.equals("/api/img")) {
                ArtCache.Hit img = app.artCache().get(q.get("u"));
                return new Response(200, img.contentType(), img.bytes());
            }
            if (method.equals("POST") && path.equals("/api/img/warm")) {
                List<String> urls = new ArrayList<>();
                for (Object o : Json.list(object(r.body()).get("urls"))) if (o instanceof String u) urls.add(u);
                return Response.json(200, app.artCache().warm(urls));
            }
        }
        String route = method + " " + path;
        if (!r.local() && !PUBLIC.contains(route) && !authorized(r)) return unpaired();
        if (LOCAL_ONLY.contains(route) && !r.local()) throw new HttpError(403, "Only the Orchard app on " + app.name() + " can do that.");
        Access access = app.access();
        switch (route) {
            case "GET /api/access":
                return Response.json(200, Json.obj("paired", r.local() || authorized(r), "local", r.local(),
                        "signedIn", app.signedIn(), "name", app.name(), "time", System.currentTimeMillis()));
            case "POST /api/pair/request": {
                requireSignedIn();
                throttle(r, "pair", 5_000);
                Map<String, Object> b = object(r.body());
                return Response.json(200, access.request(Json.str(b, "deviceId"), Json.str(b, "name"), Json.str(b, "kind"),
                        Json.str(b, "pub"), r.local() ? "this phone" : r.remoteIp()));
            }
            case "GET /api/pair/status":
                return Response.json(200, access.requestStatus(q.get("id"), q.get("secret")));
            case "POST /api/pair/claim": {
                requireSignedIn();
                throttle(r, "claim", 1_000);
                Map<String, Object> b = object(r.body());
                Map<String, Object> paired = access.claim(Json.str(b, "proof"), Json.str(b, "deviceId"));
                if (paired == null) throw new HttpError(403, "That QR code has expired or was used already. Scan the one in the Orchard app again, or ask for access.");
                Log.info("Paired " + Json.str(b, "name") + " (QR code).");
                return Response.json(200, paired);
            }
            case "POST /api/peer/verify": {
                Map<String, Object> b = object(r.body());
                String from = Json.str(b, "from");
                String nonce = Json.str(b, "nonce");
                if (!Access.validDeviceId(from) || !Access.validNonce(nonce)) throw new HttpError(400, "Bad challenge");
                return Response.json(200, Json.obj("id", app.id(), "proofs", access.peerProofs(from, app.id(), nonce)));
            }
            case "POST /api/pair/invite":
                requireSignedIn();
                return Response.json(200, access.invite());
            case "GET /api/pair/pending":
                return Response.json(200, access.pending());
            case "POST /api/pair/decide": {
                Map<String, Object> b = object(r.body());
                access.decide(Json.str(b, "id"), Json.bool(b, "allow"));
                return Response.json(200, Json.obj("ok", true));
            }
            case "POST /api/pair/reset":
                access.reset("all devices removed in Settings");
                app.hub().dropRemote();
                return Response.json(200, Json.obj("ok", true));
            case "POST /api/link/start":
            case "POST /api/link/proved":
            case "POST /api/link/finish":
                if (path.endsWith("/start")) throttle(r, "link", 3_000);
                return Response.json(200, app.link().handle(path, object(r.body())));
            case "GET /api/info":
                return Response.json(200, r.local() || authorized(r) ? app.info() : app.publicInfo());
            case "GET /api/state":
                return Response.json(200, app.state());
            case "GET /api/speakers":
                return Response.json(200, app.speakers());
            case "POST /api/cmd": {
                Map<String, Object> cmd = object(r.body());
                if ("output-picker".equals(Json.str(cmd, "type"))) {
                    // Only the app's own page: a system dialog popping up on the phone from elsewhere would be odd.
                    if (!r.local()) throw new HttpError(403, "Choose this phone's output on the phone itself");
                    app.audioRoute().showPicker();
                    return Response.json(200, app.state());
                }
                Map<String, Object> result = app.withRoute(app.engine().command(cmd));
                // "load" is what another speaker's /api/transfer sends: the app's page follows the music here.
                if ("load".equals(Json.str(cmd, "type"))) app.hostLink().playbackArrived();
                return Response.json(200, result);
            }
            case "GET /api/queue":
                return Response.json(200, app.engine().queueItems(intQuery(q, "start", 0), intQuery(q, "count", 200)));
            case "GET /api/am":
                return appleGet(q.get("path"));
            case "POST /api/am":
                return appleWrite(object(r.body()));
            case "GET /api/artwork":
                return Response.json(200, Json.obj("items", app.artwork().list()));
            case "POST /api/artwork":
                return artworkWrite(object(r.body()));
            case "POST /api/signin":
                app.engine().signIn();
                return Response.json(200, Json.obj("ok", true));
            case "POST /api/signout":
                app.engine().signOut();
                cache.clear();
                app.signedOut();
                return Response.json(200, Json.obj("ok", true));
            case "POST /api/engine-window":
                app.engine().showEngine(null);
                return Response.json(200, Json.obj("ok", true));
            case "POST /api/transfer":
                return transfer(object(r.body()));
            case "POST /api/peer/change":
                return peerChange(r, object(r.body()));
            case "GET /api/update":
                return Response.json(200, app.updater().status());
            case "POST /api/update": {
                if (!r.local()) throw new HttpError(403, "Only the Orchard app on " + app.name() + " can do that.");
                Map<String, Object> b = object(r.body());
                Object on = b.get("enabled");
                String action = Json.str(b, "action");
                if (on instanceof Boolean e) return Response.json(200, app.updater().setEnabled(e));
                if ("check".equals(action)) return Response.json(200, app.updater().checkNow());
                if ("restart".equals(action)) return Response.json(200, app.updater().installNow());
                throw new HttpError(400, "Expected {enabled: true|false} or {action: \"check\"|\"restart\"}");
            }
            default:
                throw new HttpError(404, "Not found");
        }
    }

    // ------------------------------------------------------------------ endpoints

    private Response appleGet(String path) {
        validateApplePath(path);
        boolean cacheable = path.startsWith("/v1/catalog/");
        if (cacheable) {
            Cached c = cache.get(path);
            if (c != null && c.expires() > System.currentTimeMillis()) return Response.text(c.status(), JSON, c.body());
        }
        Map<String, Object> r = app.engine().api("GET", path, null);
        int status = r.get("status") instanceof Number n ? n.intValue() : 502;
        String body = Json.str(r, "body");
        if (body == null || body.isEmpty()) body = "{}";
        if (cacheable && status == 200) {
            if (cache.size() > 400) cache.clear();
            cache.put(path, new Cached(System.currentTimeMillis() + CATALOG_TTL_MS, status, body));
        }
        return Response.text(status, JSON, body);
    }

    private Response appleWrite(Map<String, Object> req) {
        String method = String.valueOf(req.get("method")).toUpperCase(Locale.ROOT);
        String path = Json.str(req, "path");
        if (!WRITE_METHODS.contains(method)) throw new HttpError(400, "Unsupported method");
        validateApplePath(path);
        // A device could otherwise add (or rename a playlist to) the playlist that proves "this phone is on your
        // account" for a link it starts itself, and so get the phone's keyring (see AccountLink).
        if (AccountLink.touchesProofName(path, req.get("body"))) throw new HttpError(403, "That playlist name is reserved by Orchard.");
        Map<String, Object> r = app.engine().api(method, path, req.get("body"));
        int status = r.get("status") instanceof Number n ? n.intValue() : 502;
        String body = Json.str(r, "body");
        if (status >= 200 && status < 300) app.libraryChanged(method, path, deviceIdOrNull(Json.str(req, "origin")));
        if (status == 204) body = "";
        else if (body == null || body.isEmpty()) body = "{}";
        return Response.text(status, JSON, body);
    }

    /** A linked computer passing on a library change made through it. */
    private Response peerChange(Req r, Map<String, Object> c) {
        String device = r.device(); // the id that signed this request
        if (device == null || !device.startsWith("pc:") || !app.access().isLinked(device.substring(3))) {
            throw new HttpError(403, "Only linked Orchard computers can send changes");
        }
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
        return Response.json(200, Json.obj("ok", true));
    }

    /** Hands playback to another Orchard speaker on the network, then pauses here. */
    private Response transfer(Map<String, Object> req) throws Exception {
        Discovery.Peer peer = app.linkedPeer(Json.str(req, "to"));
        if (peer == null) throw new HttpError(400, "Unknown speaker");
        Map<String, Object> load = app.engine().exportQueue();
        load.put("type", "load");
        byte[] payload = Json.write(load).getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = (HttpURLConnection) new URL(peer.url() + "/api/cmd").openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(30_000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            app.authorize(c, "POST", payload);
            try (OutputStream out = c.getOutputStream()) {
                out.write(payload);
            }
            int status = c.getResponseCode();
            if (status != 200) {
                String msg = "The other speaker could not start playback";
                try {
                    msg = Json.str(Json.parseObject(AccountLink.readAll(c.getErrorStream())), "error");
                } catch (RuntimeException ignored) {
                    // keep the generic message
                }
                throw new HttpError(502, msg);
            }
        } finally {
            c.disconnect();
        }
        try {
            app.engine().command(Json.obj("type", "pause"));
        } catch (RuntimeException e) {
            Log.warn("Transferred playback but could not pause here: " + e.getMessage());
        }
        app.hostLink().playbackLeft(peer); // the app's page follows the music, as a remote
        return Response.json(200, Json.obj("ok", true, "speaker", Json.obj("id", peer.id(), "name", peer.name(), "url", peer.url())));
    }

    Response artworkImage(String id) throws Exception {
        ArtworkStore.Image img = app.artwork().get(id);
        if (img == null) throw new HttpError(404, "No custom artwork");
        return new Response(200, img.contentType(), img.bytes());
    }

    private Response artworkWrite(Map<String, Object> req) throws Exception {
        String op = Json.str(req, "op");
        String id = Json.str(req, "id");
        if ("delete".equals(op)) {
            app.artwork().delete(id);
            artworkChanged(id, null, Json.str(req, "origin"));
            return Response.json(200, Json.obj("ok", true));
        }
        if ("put".equals(op)) {
            Long version = app.artwork().put(id, Json.str(req, "upload"), intArg(req, "part"), intArg(req, "parts"), Json.str(req, "data"));
            if (version != null) artworkChanged(id, version, Json.str(req, "origin"));
            return Response.json(200, version == null ? Json.obj("ok", true) : Json.obj("ok", true, "version", version));
        }
        throw new HttpError(400, "Unknown artwork operation");
    }

    private void artworkChanged(String playlistId, Long version, String origin) {
        app.announceChange(Json.obj("id", UUID.randomUUID().toString(), "kind", "artwork",
                "playlist", playlistId, "version", version, "by", deviceIdOrNull(origin)), false);
    }

    // ------------------------------------------------------------------ security

    /** A network request signed by a paired device or linked computer (checked when it arrived, see {@link #lan}). */
    private static boolean authorized(Req r) {
        return r.signed();
    }

    private Response unpaired() {
        return Response.json(401, Json.obj("error", "This device isn't paired with Orchard on " + app.name() + " yet.",
                "pair", true, "time", System.currentTimeMillis()));
    }

    private void requireSignedIn() {
        if (!app.signedIn()) throw new HttpError(409, "Sign in to Apple Music in Orchard on " + app.name() + " first.");
    }

    /** At most one such request per address (IPv6: per /64) every {@code ms}; old entries go, never the whole table. */
    private void throttle(Req r, String what, long ms) {
        if (r.local()) return;
        String who = what + " " + Net.throttleKey(r.remote());
        long now = System.currentTimeMillis();
        if (lastHit.size() > 2000) lastHit.values().removeIf(t -> now - t > 60_000);
        Long last = lastHit.put(who, now);
        if (last != null && now - last < ms) throw new HttpError(429, "Too many requests; try again in a moment.");
    }

    /** Blocks DNS rebinding: only requests addressed to an IP, localhost, *.local or *.ts.net. */
    private static boolean hostAllowed(String hostHeader) {
        if (hostHeader == null) return true;
        String host = stripPort(hostHeader).toLowerCase(Locale.ROOT);
        return host.equals("localhost") || Net.isIpLiteral(host) || host.endsWith(".local") || host.endsWith(".ts.net");
    }

    /** Only Orchard pages served by this phone (any of its addresses) or by a known Orchard speaker. */
    private boolean originAllowed(String origin, String hostHeader) {
        try {
            URI u = URI.create(origin);
            if (!"http".equals(u.getScheme()) || u.getHost() == null) return false;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            int port = u.getPort() == -1 ? 80 : u.getPort();
            if (hostHeader != null && (host + ":" + port).equalsIgnoreCase(hostHeader.contains(":") ? hostHeader : hostHeader + ":80")) {
                return true;
            }
            if (port == app.port() && (host.equals("localhost") || host.equals("127.0.0.1") || app.lanAddresses().contains(host))) {
                return true;
            }
            // A linked computer, at an address that proved it is that computer (its UI controlling this phone).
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

    private static Map<String, Object> object(String body) {
        if (body == null || body.trim().isEmpty()) return new LinkedHashMap<>();
        try {
            return Json.parseObject(body);
        } catch (IllegalArgumentException e) {
            throw new HttpError(400, "Invalid JSON: " + e.getMessage());
        }
    }

    private static String deviceIdOrNull(String s) {
        return s != null && s.matches("[A-Za-z0-9:._-]{1,64}") ? s : null;
    }

    private static void validateApplePath(String path) {
        if (path == null || !path.startsWith("/v1/") || path.length() > 4000 || path.contains("..")
                || path.chars().anyMatch(c -> c < 0x20)) {
            throw new HttpError(400, "Invalid Apple Music API path");
        }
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

    private static String limit(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static Map<String, String> query(String raw) throws UnsupportedEncodingException {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            try {
                String k = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), "UTF-8");
                String v = eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), "UTF-8");
                out.put(k, v);
            } catch (IllegalArgumentException e) {
                throw new HttpError(400, "Bad query string");
            }
        }
        return out;
    }
}
