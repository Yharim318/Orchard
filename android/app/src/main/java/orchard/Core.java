package orchard;

import orchard.app.BuildConfig;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The app's shared context, like the desktop's Orchard class: who this speaker is, the engine (Apple's player), the
 * API, the event hub, the caches, and the network side (discovery of Orchard computers, account linking, the LAN
 * server). One per process, kept for as long as the process lives, so music keeps playing with the screen closed.
 */
final class Core {

    static final int DEFAULT_PORT = 8787;
    private static volatile Core instance;

    static Core get() {
        Core c = instance;
        if (c == null) throw new IllegalStateException("Core not initialised");
        return c;
    }

    static synchronized Core init(Context context) {
        if (instance == null) {
            Core c = new Core(context.getApplicationContext());
            instance = c;
            c.worker.execute(c::startNetwork); // sockets: never on the main thread
        }
        return instance;
    }

    private final Context context;
    private final String id;
    private final String name;
    private final ExecutorService worker = Executors.newCachedThreadPool(new java.util.concurrent.ThreadFactory() {
        private final AtomicInteger n = new AtomicInteger();

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "orchard-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    });
    private final Hub hub;
    private final WebServer server;
    private final ArtCache artCache;
    private final ArtworkStore artwork;
    private final Engine engine;
    private final Access access;
    private final AccountLink link;
    private final PeerTrust trust;
    private final HostLink hostLink;
    private final Updater updater;
    private final AudioRoute audioRoute;
    private volatile Discovery discovery;
    private volatile int port = -1;
    private volatile boolean wasAuthorized;
    private volatile long signedOutSince;
    private final Set<String> seenChanges = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
            return size() > 1000;
        }
    });

    private Core(Context context) {
        this.context = context;
        SharedPreferences prefs = context.getSharedPreferences("orchard", Context.MODE_PRIVATE);
        String saved = prefs.getString("speaker-id", null);
        if (saved == null) {
            saved = UUID.randomUUID().toString();
            prefs.edit().putString("speaker-id", saved).apply();
        }
        id = saved;
        name = deviceName(context);
        hub = new Hub(() -> Json.obj("speaker", self(), "info", info()), this::state, this::speakers);
        server = new WebServer(this);
        artCache = new ArtCache(context.getCacheDir());
        artwork = new ArtworkStore(context.getFilesDir().toPath());
        access = new Access(context.getFilesDir().toPath());
        link = new AccountLink(id, name, access, AccountLink.appleLibrary(this::engine), this::signedIn,
                AccountLink.httpTransport());
        trust = new PeerTrust(id, access, Core::postJson, worker);
        hostLink = new HostLink(this, worker);
        access.onChange(() -> {
            hub.broadcast("speakers", speakers());
            Object pending = access.pending();
            hub.broadcastLocal("pair-requests", pending);
            hostLink.pushIfRemote("pair-requests", pending); // the page may be controlling another speaker
        });
        updater = new Updater(context, worker, () -> Boolean.TRUE.equals(state().get("isPlaying")));
        String script = asset("android/engine-bridge.js").replace("/*ENGINE_JS*/", asset("engine/engine.js"));
        engine = new Engine(context, worker, script, this::onEngineState);
        audioRoute = new AudioRoute(context, () -> hub.broadcast("state", state()));
    }

    /**
     * The phone as an Orchard speaker on the network: the LAN server (so computers and browsers can control it),
     * discovery (so it finds your computers and they find it) and account linking (same Apple Music account =
     * trusted, no pairing). Wi-Fi drops multicast packets unless an app holds a multicast lock.
     */
    private void startNetwork() {
        LanServer lan = new LanServer(ex -> server.lan(ex), WebServer.MAX_BODY);
        port = lan.start(DEFAULT_PORT);
        if (port < 0) {
            Log.warn("No free port for the network side; this phone can't be a speaker for other devices.");
            return;
        }
        Log.info("Orchard on " + name + " listening on port " + port);
        try {
            WifiManager wifi = context.getSystemService(WifiManager.class);
            WifiManager.MulticastLock lock = wifi.createMulticastLock("orchard-discovery");
            lock.setReferenceCounted(false);
            lock.acquire();
        } catch (RuntimeException e) {
            Log.warn("No multicast lock (" + e.getMessage() + "); Orchard computers may not be found on Wi-Fi.");
        }
        Discovery d = new Discovery(id, name, port, new java.io.File(context.getFilesDir(), "known-speakers.txt"),
                () -> hub.broadcast("speakers", speakers()));
        d.setProven(trust::trusted);
        // A computer proven (or no longer) changes the speaker list even when its address stays the same, which is
        // the usual case: always send the list again, not only when discovery picks another address.
        trust.onChange(() -> {
            d.refresh();
            hub.broadcast("speakers", speakers());
        });
        discovery = d;
        d.start();
        link.start(() -> {
            List<AccountLink.Peer> out = new ArrayList<>();
            for (Discovery.Peer p : d.peers()) out.add(new AccountLink.Peer(p.id(), p.name(), p.url()));
            return out;
        });
        // Which address really is a linked computer: challenged before anything is sent there (see PeerTrust).
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "peer-trust");
            t.setDaemon(true);
            return t;
        }).scheduleWithFixedDelay(() -> {
            try {
                trust.tick(d.candidates());
            } catch (RuntimeException e) {
                Log.debug("Peer check failed: " + e);
            }
        }, 2, 3, java.util.concurrent.TimeUnit.SECONDS);
        updater.start();
    }

    /** POSTs JSON for {@link PeerTrust}'s challenges; throws unless the answer is 200 with a JSON object. */
    private static Map<String, Object> postJson(String url, Map<String, Object> body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(4000);
            c.setReadTimeout(8000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(Json.write(body).getBytes(StandardCharsets.UTF_8));
            }
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            String text = AccountLink.readAll(c.getInputStream());
            if (text.length() > 100_000) throw new IOException("answer too large");
            return Json.parseObject(text);
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ parts

    Context context() {
        return context;
    }

    ExecutorService worker() {
        return worker;
    }

    Hub hub() {
        return hub;
    }

    WebServer server() {
        return server;
    }

    ArtCache artCache() {
        return artCache;
    }

    ArtworkStore artwork() {
        return artwork;
    }

    Engine engine() {
        return engine;
    }

    Access access() {
        return access;
    }

    AccountLink link() {
        return link;
    }

    HostLink hostLink() {
        return hostLink;
    }

    Updater updater() {
        return updater;
    }

    Discovery discovery() {
        return discovery;
    }

    String id() {
        return id;
    }

    String name() {
        return name;
    }

    int port() {
        return port;
    }

    String version() {
        return BuildConfig.VERSION_NAME;
    }

    boolean signedIn() {
        return engine.isAuthorized();
    }

    // ------------------------------------------------------------------ what UIs ask for

    Map<String, Object> state() {
        return withRoute(engine.snapshot());
    }

    /** Adds where this phone's sound goes ({@link AudioRoute}) to an engine state. */
    Map<String, Object> withRoute(Map<String, Object> s) {
        AudioRoute r = audioRoute;
        if (s != null && r != null) {
            s.put("route", r.get());
            s.put("routePicker", true);
        }
        return s;
    }

    AudioRoute audioRoute() {
        return audioRoute;
    }

    Map<String, Object> self() {
        return Json.obj("id", id, "name", name, "url", null, "self", true);
    }

    /** /api/info for anyone who isn't paired: just enough to find this speaker and ask for access. */
    Map<String, Object> publicInfo() {
        return Json.obj("id", id, "name", name, "version", version(), "port", port, "platform", "android");
    }

    /** Like the desktop's /api/info, with the addresses other devices can use to reach this phone. */
    Map<String, Object> info() {
        List<String> urls = new ArrayList<>();
        List<Map<String, Object>> remotes = new ArrayList<>();
        if (port > 0) {
            for (Net.Address a : Net.remoteAddresses()) {
                String url = "http://" + a.ip() + ":" + port + "/";
                urls.add(url);
                remotes.add(Json.obj("url", url, "kind", a.kind().name().toLowerCase(java.util.Locale.ROOT), "adapter", a.adapter()));
            }
        }
        return Json.obj("id", id, "name", name, "version", version(), "hostname", name, "port", port,
                "lanUrls", urls, "remotes", remotes, "platform", "android");
    }

    List<String> lanAddresses() {
        List<String> out = new ArrayList<>();
        for (Net.Address a : Net.remoteAddresses()) out.add(a.ip());
        return out;
    }

    /** This phone plus every Orchard computer (or phone) on the network proven to use the same Apple Music account. */
    List<Map<String, Object>> speakers() {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(self());
        for (Discovery.Peer p : linkedPeers()) out.add(Json.obj("id", p.id(), "name", p.name(), "url", p.url(), "self", false));
        return out;
    }

    /** Linked computers whose address proved it is that computer ({@link PeerTrust}): only these are used. */
    List<Discovery.Peer> linkedPeers() {
        List<Discovery.Peer> out = new ArrayList<>();
        Discovery d = discovery;
        if (d == null) return out;
        for (Discovery.Peer p : d.peers()) if (access.isLinked(p.id()) && trust.trusted(p.id(), p.url())) out.add(p);
        return out;
    }

    Discovery.Peer linkedPeer(String url) {
        Discovery d = discovery;
        if (d == null || url == null) return null;
        Discovery.Peer p = d.peerByUrl(url);
        return p != null && access.isLinked(p.id()) && trust.trusted(p.id(), p.url()) ? p : null;
    }

    /**
     * Signs a request to another Orchard as this phone (a "computer" to them: pc:&lt;id&gt;). The key itself is
     * never sent (see {@link Access}). {@code body}: exactly the bytes that will be sent (null for none).
     */
    void authorize(HttpURLConnection c, String method, byte[] body) {
        String device = "pc:" + id;
        URL u = c.getURL();
        String target = Access.target(u.getPath(), u.getQuery());
        c.setRequestProperty(Access.DEVICE_HEADER, device);
        c.setRequestProperty(Access.AUTH_HEADER, access.authorization(device, method, target, body));
    }

    // ------------------------------------------------------------------ changes

    private void onEngineState(Map<String, Object> s) {
        hub.broadcast("state", withRoute(s));
        PlaybackService.onState(context, s);
        observeSignIn(s);
    }

    /** Signed out for 30 s (not just reloading): every paired device and linked computer loses access, like the desktop. */
    private void observeSignIn(Map<String, Object> state) {
        boolean ready = Boolean.TRUE.equals(state.get("ready"));
        if (Boolean.TRUE.equals(state.get("authorized"))) {
            wasAuthorized = true;
            signedOutSince = 0;
            return;
        }
        if (!ready || !wasAuthorized || signedOutSince != 0) return;
        long since = System.currentTimeMillis();
        signedOutSince = since;
        worker.execute(() -> {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                return;
            }
            if (signedOutSince == since && !signedIn()) signedOut();
        });
    }

    void signedOut() {
        wasAuthorized = false;
        signedOutSince = 0;
        access.reset("signed out of Apple Music");
        hub.dropRemote();
    }

    /**
     * Tells every UI here about a change (a favorite, a playlist edit, a new playlist picture); a library change made
     * here also goes once to every linked computer. Each change id is told once.
     */
    void announceChange(Map<String, Object> change, boolean fromPeer) {
        String changeId = Json.str(change, "id");
        if (changeId == null) return;
        synchronized (seenChanges) {
            if (!seenChanges.add(changeId)) return;
        }
        hub.broadcast("change", change);
        if (fromPeer || !"library".equals(Json.str(change, "kind"))) return;
        byte[] body = Json.write(change).getBytes(StandardCharsets.UTF_8);
        for (Discovery.Peer p : linkedPeers()) {
            worker.execute(() -> {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(p.url().replaceAll("/+$", "") + "/api/peer/change").openConnection();
                    try {
                        c.setConnectTimeout(3000);
                        c.setReadTimeout(5000);
                        c.setRequestMethod("POST");
                        c.setDoOutput(true);
                        c.setRequestProperty("Content-Type", "application/json");
                        authorize(c, "POST", body);
                        try (OutputStream out = c.getOutputStream()) {
                            out.write(body);
                        }
                        c.getResponseCode();
                    } finally {
                        c.disconnect();
                    }
                } catch (Exception e) {
                    Log.debug("Could not tell " + p.name() + " about a change: " + e.getMessage());
                }
            });
        }
    }

    void libraryChanged(String method, String path, String by) {
        announceChange(Json.obj("id", UUID.randomUUID().toString(), "kind", "library", "method", method,
                "path", path, "by", by, "from", id, "at", System.currentTimeMillis()), false);
    }

    void openExternal(Uri url) {
        try {
            context.startActivity(new Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException e) {
            Log.warn("No app can open " + url);
        }
    }

    // ------------------------------------------------------------------ helpers

    String asset(String path) {
        byte[] b = assetBytes(path);
        if (b == null) throw new IllegalStateException("Missing asset " + path);
        return new String(b, StandardCharsets.UTF_8);
    }

    /** An asset's bytes, or null if there's no such file. */
    byte[] assetBytes(String path) {
        try (InputStream in = context.getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static String deviceName(Context c) {
        try {
            String n = Settings.Global.getString(c.getContentResolver(), Settings.Global.DEVICE_NAME);
            if (n != null && !n.trim().isEmpty()) return n.trim();
        } catch (RuntimeException ignored) {
            // not readable on this phone
        }
        String model = Build.MODEL == null ? "Android" : Build.MODEL;
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
        if (!maker.isEmpty() && !model.toLowerCase().startsWith(maker.toLowerCase())) {
            model = Character.toUpperCase(maker.charAt(0)) + maker.substring(1) + " " + model;
        }
        return model;
    }
}
