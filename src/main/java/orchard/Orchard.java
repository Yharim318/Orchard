package orchard;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Application context shared by the web server, hub and engine. */
final class Orchard {
    static final String VERSION = "0.1.0";
    /**
     * True only in builds made by the GitHub release workflow (.github/workflows/release.yml sets it, together with
     * VERSION). Builds made with build.cmd never replace themselves with a release on their own.
     */
    static final boolean RELEASE_BUILD = false;

    /** Environment setting {@code ORCHARD_<name>}, or {@code JUICE_<name>} from before the app was renamed. */
    static String env(String name) {
        String v = System.getenv("ORCHARD_" + name);
        return v != null ? v : System.getenv("JUICE_" + name);
    }

    private final String id;
    private final String name;
    private final int port;
    private final String hostname = Net.hostname();
    /**
     * Marks requests from this computer's own Orchard window (added by {@link HostLink#forward}, or by the engine
     * in window mode). Only those are trusted without pairing: any program here can connect from 127.0.0.1, so an
     * address proves nothing. Lives in memory only, new on every start.
     */
    private final String localToken = newToken();
    private final boolean lan;
    private volatile Engine engine;
    private volatile String engineProblem = "Starting Apple Music…";
    private Hub hub;
    private Discovery discovery;
    private Updater updater;
    private Access access;
    private AccountLink link;
    private PeerTrust trust;
    private volatile boolean wasAuthorized;
    private volatile long signedOutSince;

    Orchard(String id, String name, int port, boolean lan) {
        this.id = id;
        this.name = name;
        this.port = port;
        this.lan = lan;
    }

    void init(Hub hub, Discovery discovery) {
        this.hub = hub;
        this.discovery = discovery;
    }

    void setAccess(Access a, AccountLink l, PeerTrust t) {
        access = a;
        link = l;
        trust = t;
    }

    Access access() {
        return access;
    }

    AccountLink link() {
        return link;
    }

    String id() {
        return id;
    }

    String name() {
        return name;
    }

    /** True while this computer is signed in to Apple Music (needed before devices can be paired or linked). */
    boolean signedIn() {
        Engine e = engine;
        return e != null && Boolean.TRUE.equals(e.snapshot().get("authorized"));
    }

    /**
     * Watches the engine state for a sign-out: once Apple Music has stayed signed out for 30 s (not just reloading),
     * every paired device and linked computer loses access, since they belonged to the account that was here.
     */
    void observeSignIn(Map<String, Object> state) {
        boolean ready = Boolean.TRUE.equals(state.get("ready"));
        if (Boolean.TRUE.equals(state.get("authorized"))) {
            wasAuthorized = true;
            signedOutSince = 0;
            return;
        }
        if (!ready || !wasAuthorized || signedOutSince != 0) return;
        long since = System.currentTimeMillis();
        signedOutSince = since;
        Thread.startVirtualThread(() -> {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                return;
            }
            if (signedOutSince == since && !signedIn()) signedOut();
        });
    }

    /** Signed out of Apple Music (here or in Apple's page): forget every device and computer. */
    void signedOut() {
        wasAuthorized = false;
        signedOutSince = 0;
        if (access != null) access.reset("signed out of Apple Music");
        if (hub != null) hub.dropRemote();
    }

    private volatile java.util.function.BiConsumer<String, Object> windowPush = (e, d) -> {};

    /** How to reach the Orchard window directly while it remote-controls another speaker ({@link HostLink}). */
    void setWindowPush(java.util.function.BiConsumer<String, Object> push) {
        windowPush = push;
    }

    /** Sends an event to the Orchard window here even while it shows another speaker (e.g. "Allow this device?"). */
    void pushToWindow(String event, Object data) {
        windowPush.accept(event, data);
    }

    void setUpdater(Updater u) {
        updater = u;
    }

    Updater updater() {
        return updater;
    }

    Hub hub() {
        return hub;
    }

    Discovery discovery() {
        return discovery;
    }

    int port() {
        return port;
    }

    String hostname() {
        return hostname;
    }

    String localToken() {
        return localToken;
    }

    private static String newToken() {
        byte[] b = new byte[32];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Addresses phones can use to reach us (re-read each time: Wi-Fi/VPN can change while running). */
    List<Net.Address> remoteAddresses() {
        return lan ? Net.remoteAddresses() : List.of();
    }

    List<String> lanAddresses() {
        List<String> out = new ArrayList<>();
        for (Net.Address a : remoteAddresses()) out.add(a.ip());
        return out;
    }

    void setEngine(Engine e) {
        engine = e;
    }

    /** Records why there is no engine (no browser found, browser failed…) and tells every device. */
    void setEngineProblem(String problem) {
        engineProblem = problem;
        if (hub != null) hub.broadcast("state", state());
    }

    Engine engine() {
        Engine e = engine;
        if (e == null) throw new Engine.EngineException(503, engineProblem);
        return e;
    }

    Map<String, Object> state() {
        Engine e = engine;
        if (e != null) return e.snapshot();
        return Json.obj("ready", false, "authorized", false, "offline", true, "message", engineProblem);
    }

    Map<String, Object> self() {
        return Json.obj("id", id, "name", name, "url", null, "self", true);
    }

    Map<String, Object> info() {
        List<String> urls = new ArrayList<>();
        List<Map<String, Object>> remotes = new ArrayList<>();
        for (Net.Address a : remoteAddresses()) {
            String url = "http://" + a.ip() + ":" + port + "/";
            urls.add(url);
            remotes.add(Json.obj("url", url, "kind", a.kind().name().toLowerCase(java.util.Locale.ROOT),
                    "adapter", a.adapter()));
        }
        return Json.obj("id", id, "name", name, "version", VERSION, "hostname", hostname, "port", port,
                "lanUrls", urls, "remotes", remotes);
    }

    /**
     * /api/info for anyone who isn't paired: just enough to find this speaker and ask for access. The addresses this
     * computer can be reached at (Tailscale, public IP…) are only for paired devices and linked computers.
     */
    Map<String, Object> publicInfo() {
        return Json.obj("id", id, "name", name, "version", VERSION, "port", port);
    }

    /** This speaker plus every other Orchard computer on the network that proved it uses the same Apple Music account. */
    List<Map<String, Object>> speakers() {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(self());
        for (Discovery.Peer p : linkedPeers()) {
            out.add(Json.obj("id", p.id(), "name", p.name(), "url", p.url(), "self", false));
        }
        return out;
    }

    /**
     * Computers heard on the network that are linked (same Apple Music account) and whose address proved it is that
     * computer ({@link PeerTrust}): only these are listed, sent commands or relayed.
     */
    List<Discovery.Peer> linkedPeers() {
        List<Discovery.Peer> out = new ArrayList<>();
        if (discovery == null || access == null || trust == null) return out;
        for (Discovery.Peer p : discovery.peers()) if (isLinkedPeer(p)) out.add(p);
        return out;
    }

    /** A linked computer by its address, or null (unknown, not on this account, or not proven to be at that address). */
    Discovery.Peer linkedPeer(String url) {
        if (discovery == null || access == null || trust == null || url == null) return null;
        Discovery.Peer p = discovery.peerByUrl(url);
        return p != null && isLinkedPeer(p) ? p : null;
    }

    private boolean isLinkedPeer(Discovery.Peer p) {
        return access.isLinked(p.id()) && trust.trusted(p.id(), p.url());
    }

    // ------------------------------------------------------------------ change signals

    private final java.util.Set<String> seenChanges = java.util.Collections.newSetFromMap(
            new java.util.LinkedHashMap<String, Boolean>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
                    return size() > 1000;
                }
            });
    private final java.net.http.HttpClient peerHttp = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(3)).build();

    /**
     * Something changed that every open Orchard should show right away, e.g. a song favorited or a playlist edited
     * ({@code kind: "library"}), or a playlist picture set on this computer ({@code kind: "artwork"}). Every client
     * of this computer gets a {@code change} event. A library change made here is also passed once to every linked
     * computer (same Apple Music account), which tells its own clients; those don't pass it on again. Each change
     * has an id, so one heard twice is announced once.
     */
    void announceChange(Map<String, Object> change, boolean fromPeer) {
        String changeId = Json.str(change, "id");
        if (changeId == null) return;
        synchronized (seenChanges) {
            if (!seenChanges.add(changeId)) return;
        }
        if (hub != null) hub.broadcast("change", change);
        if (fromPeer || !"library".equals(Json.str(change, "kind"))) return;
        byte[] body = Json.write(change).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (Discovery.Peer p : linkedPeers()) {
            Thread.startVirtualThread(() -> {
                try {
                    java.net.URI uri = java.net.URI.create(p.url().replaceAll("/+$", "") + "/api/peer/change");
                    java.net.http.HttpRequest req = authorize(java.net.http.HttpRequest.newBuilder(uri), "POST", uri, body)
                            .timeout(java.time.Duration.ofSeconds(5))
                            .header("Content-Type", "application/json")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(body)).build();
                    peerHttp.send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
                } catch (Exception e) {
                    Log.debug("Could not tell " + p.name() + " about a change: " + e.getMessage());
                }
            });
        }
    }

    /** A new library change made through this computer (see {@link #announceChange}). */
    void libraryChanged(String method, String path, String by) {
        announceChange(Json.obj("id", java.util.UUID.randomUUID().toString(), "kind", "library", "method", method,
                "path", path, "by", by, "from", id, "at", System.currentTimeMillis()), false);
    }

    /**
     * Signs a request to another Orchard computer as this one ("pc:&lt;id&gt;"): the key itself is never sent (see
     * {@link Access}). {@code body} must be exactly the bytes sent (empty or null for none).
     */
    java.net.http.HttpRequest.Builder authorize(java.net.http.HttpRequest.Builder b, String method, java.net.URI uri,
            byte[] body) {
        String device = "pc:" + id;
        String target = Access.target(uri.getRawPath(), uri.getRawQuery());
        return b.header(Access.DEVICE_HEADER, device)
                .header(Access.AUTH_HEADER, access.authorization(device, method, target, body));
    }
}
