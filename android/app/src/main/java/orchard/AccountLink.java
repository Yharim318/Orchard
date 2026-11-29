package orchard;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Android port of the desktop AccountLink: proves that another Orchard (computer or phone) is signed in to the same
 * Apple Music account, then swaps keyrings with it, so the phone and your computers can control each other with no
 * pairing. The protocol is the desktop's, byte for byte (X25519, the same transcript and pairing-playlist names,
 * AES-GCM boxes); see the desktop class for how it works. Only the plumbing differs: threads instead of virtual
 * threads, HttpURLConnection instead of java.net.http.
 *
 * <p>X25519 is in Android's crypto provider from Android 13 (API 33); on older phones linking is unavailable and
 * the app works on its own.
 */
final class AccountLink {

    interface Library {
        String create(String name, String description) throws Exception;

        boolean has(String name) throws Exception;

        void delete(String id) throws Exception;
    }

    interface Transport {
        Map<String, Object> post(String baseUrl, String path, Map<String, Object> body, long timeoutMs) throws Exception;
    }

    record Peer(String id, String name, String url) {}

    private static final String CONTEXT = "orchard-link-v1";
    private static final String DESCRIPTION = "Orchard created this to confirm that another computer uses your Apple "
            + "Music account. It deletes itself within a minute or two.";
    static volatile long searchForMs = 90_000;
    static volatile long pollMs = 3000;
    private static final long SESSION_MS = 4 * 60_000;
    private static final long RETRY_MS = 10 * 60_000;
    private static final int MAX_SESSIONS = 4;
    /**
     * Starting a link adds a playlist to the user's library, and anything on the network can announce itself as an
     * Orchard computer under as many made-up ids as it likes. So link attempts run one at a time, at most one a minute.
     */
    private static final long MIN_GAP_MS = 60_000;
    /** A pairing playlist only counts if it was added to the library this recently (it was just made). */
    private static final long PROOF_AGE_MS = 60 * 60_000;

    private final String selfId;
    private final String selfName;
    private final Access access;
    private final Library library;
    private final BooleanSupplier signedIn;
    private final Transport transport;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Set<String> linking = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> lastTry = new ConcurrentHashMap<>();
    private final Map<String, Long> firstSeen = new ConcurrentHashMap<>();
    private volatile long lastStart;
    private final ExecutorService work = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "account-link-work");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "account-link");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean warnedUnsupported;

    private static final class Session {
        final String peerId;
        final String peerName;
        final byte[] k;
        final long created = System.currentTimeMillis();
        volatile boolean checking;
        volatile boolean peerProved;
        volatile String ownPlaylist;

        Session(String peerId, String peerName, byte[] k) {
            this.peerId = peerId;
            this.peerName = peerName;
            this.k = k;
        }
    }

    AccountLink(String selfId, String selfName, Access access, Library library, BooleanSupplier signedIn,
            Transport transport) {
        this.selfId = selfId;
        this.selfName = selfName;
        this.access = access;
        this.library = library;
        this.signedIn = signedIn;
        this.transport = transport;
    }

    /** True if this phone can do the key exchange (Android 13+). */
    static boolean supported() {
        try {
            keyPair();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Links with Orchards heard on the network; whether a linked one still is one is checked by {@link PeerTrust}. */
    void start(Supplier<List<Peer>> peers) {
        timer.scheduleWithFixedDelay(() -> {
            try {
                tick(peers.get());
            } catch (RuntimeException e) {
                Log.debug("Link check failed: " + e);
            }
        }, 3, 5, TimeUnit.SECONDS);
    }

    private void tick(List<Peer> peers) {
        long now = System.currentTimeMillis();
        sweep();
        Set<String> present = ConcurrentHashMap.newKeySet();
        for (Peer p : peers) {
            present.add(p.id());
            firstSeen.putIfAbsent(p.id(), now);
            if (access.isLinked(p.id())) continue;
            if (!signedIn.getAsBoolean() || !linking.isEmpty() || now - lastStart < MIN_GAP_MS) continue;
            if (now - lastTry.getOrDefault(p.id(), 0L) < RETRY_MS) continue;
            if (!supported()) {
                if (!warnedUnsupported) {
                    warnedUnsupported = true;
                    Log.warn("This Android version can't link with Orchard computers (needs Android 13 or newer).");
                }
                return;
            }
            boolean first = selfId.compareTo(p.id()) < 0;
            if (!first && now - firstSeen.get(p.id()) < 45_000) continue;
            if (!first && sessions.values().stream().anyMatch(s -> s.peerId.equals(p.id()))) continue;
            lastTry.put(p.id(), now);
            lastStart = now;
            linking.add(p.id()); // (taken here, so the next tick doesn't start a second attempt meanwhile)
            work.execute(() -> link(p));
        }
        firstSeen.keySet().retainAll(present);
    }

    // ------------------------------------------------------------------ initiator

    boolean link(Peer peer) {
        linking.add(peer.id());
        String ownPlaylist = null;
        try {
            if (peer.id().equals(selfId) || !Access.validDeviceId(peer.id())) return false;
            Log.info("Checking whether " + peer.name() + " uses this Apple Music account…");
            KeyPair mine = keyPair();
            String myPub = b64(mine.getPublic().getEncoded());
            Map<String, Object> r = transport.post(peer.url(), "/api/link/start",
                    Json.obj("id", selfId, "name", selfName, "pub", myPub), 15_000);
            if (!peer.id().equals(Json.str(r, "id"))) throw new IllegalStateException("it answered as another computer");
            String sid = Json.str(r, "sid");
            String theirPub = Json.str(r, "pub");
            byte[] k = deriveK(mine, theirPub, selfId, peer.id(), myPub, theirPub);

            ownPlaylist = library.create(playlistName(k, selfId), DESCRIPTION);
            Map<String, Object> proved = transport.post(peer.url(), "/api/link/proved", Json.obj("sid", sid),
                    searchForMs + 30_000);
            if (!Boolean.TRUE.equals(proved.get("ok"))) {
                throw new IllegalStateException(String.valueOf(Json.str(proved, "error")));
            }
            deleteQuietly(ownPlaylist);
            ownPlaylist = null;
            if (!find(playlistName(k, peer.id()))) {
                throw new IllegalStateException("its pairing playlist never showed up in this library, so it isn't "
                        + "signed in to the same Apple Music account");
            }
            Map<String, Object> done = transport.post(peer.url(), "/api/link/finish",
                    Json.obj("sid", sid, "box", seal(k, Json.obj("keys", access.exportKeys()))), 30_000);
            Map<String, Object> theirs = Json.parseObject(open(k, Json.str(done, "box")));
            access.merge(Json.list(theirs.get("keys")));
            access.markLinked(peer.id());
            Log.info("Linked with " + peer.name() + ": it uses the same Apple Music account.");
            return true;
        } catch (Exception e) {
            Log.info("Not linked with " + peer.name() + ": " + message(e) + ". Trying again in 10 minutes.");
            return false;
        } finally {
            if (ownPlaylist != null) deleteQuietly(ownPlaylist);
            linking.remove(peer.id());
        }
    }

    // ------------------------------------------------------------------ responder

    Map<String, Object> handle(String path, Map<String, Object> body) throws Exception {
        sweep();
        switch (path) {
            case "/api/link/start":
                return start(body);
            case "/api/link/proved":
                return proved(body);
            case "/api/link/finish":
                return finish(body);
            default:
                throw new WebServer.HttpError(404, "Not found");
        }
    }

    private Map<String, Object> start(Map<String, Object> body) throws Exception {
        if (!signedIn.getAsBoolean()) throw new WebServer.HttpError(409, "this phone isn't signed in to Apple Music");
        if (!supported()) throw new WebServer.HttpError(501, "this phone's Android version can't link (needs Android 13+)");
        String peerId = Json.str(body, "id");
        String theirPub = Json.str(body, "pub");
        if (!Access.validDeviceId(peerId) || peerId.equals(selfId) || theirPub == null || theirPub.length() > 200) {
            throw new WebServer.HttpError(400, "Bad link request");
        }
        if (sessions.size() >= MAX_SESSIONS) throw new WebServer.HttpError(429, "Busy linking; try again shortly");
        String peerName = clean(Json.str(body, "name"));
        KeyPair mine = keyPair();
        String myPub = b64(mine.getPublic().getEncoded());
        byte[] k = deriveK(mine, theirPub, peerId, selfId, theirPub, myPub);
        String sid = b64(bytes(18));
        sessions.put(sid, new Session(peerId, peerName, k));
        return Json.obj("sid", sid, "id", selfId, "pub", myPub);
    }

    private Map<String, Object> proved(Map<String, Object> body) throws Exception {
        Session s = session(body);
        synchronized (s) {
            if (s.checking || s.peerProved) throw new WebServer.HttpError(409, "Already checked");
            s.checking = true;
        }
        try {
            if (!find(playlistName(s.k, s.peerId))) {
                sessions.values().remove(s);
                Log.info("Not linking with " + s.peerName + ": its pairing playlist never showed up in this library.");
                return Json.obj("ok", false, "error", "its pairing playlist never showed up on the other device, "
                        + "so the two aren't signed in to the same Apple Music account");
            }
            s.peerProved = true;
            s.ownPlaylist = library.create(playlistName(s.k, selfId), DESCRIPTION);
            return Json.obj("ok", true);
        } finally {
            s.checking = false;
        }
    }

    private Map<String, Object> finish(Map<String, Object> body) throws Exception {
        Session s = session(body);
        if (!s.peerProved) throw new WebServer.HttpError(403, "Not proved");
        sessions.values().remove(s);
        try {
            Map<String, Object> theirs = Json.parseObject(open(s.k, Json.str(body, "box")));
            String reply = seal(s.k, Json.obj("keys", access.exportKeys()));
            access.merge(Json.list(theirs.get("keys")));
            access.markLinked(s.peerId);
            Log.info("Linked with " + s.peerName + ": it uses the same Apple Music account.");
            return Json.obj("box", reply);
        } finally {
            if (s.ownPlaylist != null) deleteQuietly(s.ownPlaylist);
        }
    }

    private Session session(Map<String, Object> body) {
        Session s = sessions.get(String.valueOf(Json.str(body, "sid")));
        if (s == null) throw new WebServer.HttpError(404, "Unknown or expired link attempt");
        return s;
    }

    private void sweep() {
        long now = System.currentTimeMillis();
        sessions.values().removeIf(s -> {
            if (now - s.created < SESSION_MS) return false;
            if (s.ownPlaylist != null) work.execute(() -> deleteQuietly(s.ownPlaylist));
            return true;
        });
    }

    // ------------------------------------------------------------------ library

    private boolean find(String name) throws Exception {
        long until = System.currentTimeMillis() + searchForMs;
        while (true) {
            if (library.has(name)) return true;
            if (System.currentTimeMillis() > until) return false;
            Thread.sleep(pollMs);
        }
    }

    private void deleteQuietly(String playlistId) {
        try {
            library.delete(playlistId);
        } catch (Exception e) {
            Log.warn("Couldn't delete Orchard's pairing playlist " + playlistId + " (" + message(e)
                    + "); you can delete \"Orchard pairing …\" from your library yourself.");
        }
    }

    /** The signed-in Apple Music library, through Apple's page (same calls as the desktop). */
    static Library appleLibrary(Supplier<Engine> engine) {
        return new Library() {
            @Override
            public String create(String name, String description) {
                Map<String, Object> r = engine.get().api("POST", "/v1/me/library/playlists", Json.obj("attributes",
                        Json.obj("name", name, "description", description, "isPublic", false)));
                int status = r.get("status") instanceof Number n ? n.intValue() : 0;
                if (status < 200 || status >= 300) throw new IllegalStateException("Apple Music refused to create a playlist (" + status + ")");
                Map<String, Object> first = Json.map(Json.list(Json.parseObject(Json.str(r, "body")).get("data")).get(0));
                return Json.str(first, "id");
            }

            @Override
            public boolean has(String name) {
                String next = "/v1/me/library/playlists?limit=100";
                for (int page = 0; next != null && page < 100; page++) {
                    Map<String, Object> r = engine.get().api("GET", next, null);
                    int status = r.get("status") instanceof Number n ? n.intValue() : 0;
                    if (status != 200) throw new IllegalStateException("Apple Music didn't list the library (" + status + ")");
                    Map<String, Object> body = Json.parseObject(Json.str(r, "body"));
                    for (Object o : Json.list(body.get("data"))) {
                        if (isProof(Json.map(Json.map(o).get("attributes")), name)) return true;
                    }
                    next = Json.str(body, "next");
                    if (next != null && !next.startsWith("/v1/")) next = null;
                }
                return false;
            }

            @Override
            public void delete(String id) {
                if (id == null || !id.matches("[A-Za-z0-9._-]{1,80}")) return;
                Map<String, Object> r = engine.get().api("DELETE", "/v1/me/library/playlists/" + id, null);
                int status = r.get("status") instanceof Number n ? n.intValue() : 0;
                if (status >= 300 && status != 404) throw new IllegalStateException("HTTP " + status);
            }
        };
    }

    /** Plain HTTP to the other device's Orchard. */
    /**
     * A playlist that counts as the proof: the right name, and one this account made just now. Not someone else's
     * playlist that was once added to this library (a public or collaborative one, whose owner could rename it to
     * the proof's name), and not an old playlist renamed.
     */
    static boolean isProof(Map<String, Object> attributes, String name) {
        if (attributes == null || !name.equals(Json.str(attributes, "name"))) return false;
        if (Boolean.TRUE.equals(attributes.get("hasCatalog")) || Boolean.FALSE.equals(attributes.get("canEdit"))) return false;
        String added = Json.str(attributes, "dateAdded");
        if (added != null) {
            try {
                long at = java.time.Instant.parse(added).toEpochMilli();
                if (Math.abs(System.currentTimeMillis() - at) > PROOF_AGE_MS) return false;
            } catch (RuntimeException e) {
                return false;
            }
        }
        return true;
    }

    /** True if an Apple Music write (from {@code /api/am}) would create or rename a playlist to a pairing proof's name. */
    static boolean touchesProofName(String path, Object body) {
        String text = (String.valueOf(path) + " " + Json.write(body)).toLowerCase(java.util.Locale.ROOT);
        return text.contains("orchard pairing") || text.contains("orchard%20pairing") || text.contains("orchard+pairing");
    }

    static Transport httpTransport() {
        return (base, path, body, timeoutMs) -> {
            HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
            try {
                c.setConnectTimeout(5000);
                c.setReadTimeout((int) Math.min(Integer.MAX_VALUE, timeoutMs));
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(Json.write(body).getBytes(StandardCharsets.UTF_8));
                }
                int status = c.getResponseCode();
                String text = readAll(status >= 400 ? c.getErrorStream() : c.getInputStream());
                Map<String, Object> out;
                try {
                    out = Json.parseObject(text);
                } catch (RuntimeException e) {
                    throw new IllegalStateException("unexpected answer (HTTP " + status + ")");
                }
                if (status != 200) throw new IllegalStateException(String.valueOf(Json.str(out, "error")));
                return out;
            } finally {
                c.disconnect();
            }
        };
    }

    static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = s.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    // ------------------------------------------------------------------ crypto (identical to the desktop)

    private static KeyPair keyPair() throws Exception {
        try {
            return KeyPairGenerator.getInstance("X25519").generateKeyPair();
        } catch (java.security.NoSuchAlgorithmException e) {
            return KeyPairGenerator.getInstance("XDH").generateKeyPair();
        }
    }

    private static KeyFactory keyFactory() throws Exception {
        try {
            return KeyFactory.getInstance("X25519");
        } catch (java.security.NoSuchAlgorithmException e) {
            return KeyFactory.getInstance("XDH");
        }
    }

    private static KeyAgreement keyAgreement() throws Exception {
        try {
            return KeyAgreement.getInstance("X25519");
        } catch (java.security.NoSuchAlgorithmException e) {
            return KeyAgreement.getInstance("XDH");
        }
    }

    private static byte[] deriveK(KeyPair mine, String theirPub, String initiatorId, String responderId,
            String initiatorPub, String responderPub) throws Exception {
        PublicKey their = keyFactory().generatePublic(new X509EncodedKeySpec(unb64(theirPub)));
        KeyAgreement ka = keyAgreement();
        ka.init(mine.getPrivate());
        ka.doPhase(their, true);
        byte[] shared = ka.generateSecret();
        byte[] transcript = MessageDigest.getInstance("SHA-256").digest(String.join("|", CONTEXT, initiatorId,
                responderId, initiatorPub, responderPub).getBytes(StandardCharsets.UTF_8));
        return hmac(shared, transcript);
    }

    static String playlistName(byte[] k, String proverId) {
        byte[] h = hmac(k, ("proof:" + proverId).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < 6; i++) hex.append(String.format("%02x", h[i] & 0xff));
        return "Orchard pairing " + hex;
    }

    private String seal(byte[] k, Map<String, Object> payload) throws Exception {
        byte[] iv = bytes(12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(hmac(k, "box".getBytes(StandardCharsets.UTF_8)), "AES"),
                new GCMParameterSpec(128, iv));
        c.updateAAD(CONTEXT.getBytes(StandardCharsets.UTF_8));
        byte[] ct = c.doFinal(Json.write(payload).getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return b64(out);
    }

    private static String open(byte[] k, String box) throws Exception {
        byte[] in = unb64(box);
        if (in.length < 29) throw new IllegalStateException("bad key exchange");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(hmac(k, "box".getBytes(StandardCharsets.UTF_8)), "AES"),
                new GCMParameterSpec(128, in, 0, 12));
        c.updateAAD(CONTEXT.getBytes(StandardCharsets.UTF_8));
        return new String(c.doFinal(in, 12, in.length - 12), StandardCharsets.UTF_8);
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] bytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }

    private static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    private static byte[] unb64(String s) {
        if (s == null) throw new IllegalStateException("missing data");
        return Base64.getDecoder().decode(s);
    }

    private static String clean(String s) {
        if (s == null || s.trim().isEmpty()) return "another device";
        s = s.replaceAll("\\p{Cntrl}", "").trim();
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    private static String message(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }
}
