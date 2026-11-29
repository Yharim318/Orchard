package orchard;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Who may use this Orchard. Only devices that belong to the Apple Music account signed in here get in:
 * <ul>
 *   <li>The Orchard window on this computer (the app's own page on Android) is always trusted. It is recognised by a
 *       secret only that window's requests carry, never by its address: any program on a computer can connect from
 *       127.0.0.1.</li>
 *   <li>Other Orchard computers prove they're signed in to the same Apple Music account (see {@link AccountLink});
 *       they then share their keyrings, so a device paired with one of them is paired with all of them.</li>
 *   <li>Phones and browsers can't sign in to Apple Music themselves, so they are paired: by scanning the QR code in
 *       the signed-in Orchard window (an invite), or by asking and being allowed in that window.</li>
 * </ul>
 *
 * <h2>Keys never travel</h2>
 * A paired device's key is HMAC-SHA256 of its device id under one of this account's secrets (the keyring). The key
 * itself is never sent: everything here is plain HTTP on a shared network, so anything sent can be read by others on
 * it. Each request is <em>signed</em> with the key instead ({@link #verify}): an HMAC over the method, the path and
 * query, the time, a one-off nonce and a hash of the body. A captured request can't be replayed (nonces are
 * remembered) or altered, and teaches nothing about the key. Pairing delivers the key encrypted, under a secret that
 * never crossed the network either: the QR code's invite (shown on screen, and kept in the address's #fragment,
 * which browsers don't send), or an X25519 exchange when a device asks to be let in.
 *
 * <p>Signing out of Apple Music here forgets every secret: all paired devices and linked computers lose access.
 *
 * <p>This file is shared with the Android app (copied at build time), so it sticks to APIs Android 8 has.
 */
final class Access {

    static final String DEVICE_HEADER = "X-Orchard-Device";
    /** "v2.&lt;time ms&gt;.&lt;nonce&gt;.&lt;signature&gt;" (see {@link #verify}). */
    static final String AUTH_HEADER = "X-Orchard-Auth";
    /** The same two, as query parameters, for requests that can't carry headers (EventSource). */
    static final String DEVICE_PARAM = "od";
    static final String AUTH_PARAM = "oa";
    /** How far a signed request's clock may be from ours. */
    static final long CLOCK_SLACK_MS = 10 * 60_000;

    private static final Pattern DEVICE_ID = Pattern.compile("[A-Za-z0-9:._-]{1,80}");
    private static final Pattern AUTH = Pattern.compile("v2\\.(\\d{1,15})\\.([A-Za-z0-9_-]{16,64})\\.([A-Za-z0-9_-]{43})");
    private static final Pattern B64URL = Pattern.compile("[A-Za-z0-9_-]{1,200}");
    private static final int MAX_KEYS = 16;
    private static final long INVITE_MS = 10 * 60_000;
    private static final long REQUEST_MS = 5 * 60_000;
    private static final int MAX_REQUESTS = 8;
    /** Pending requests from one address: an address can't take every slot and lock real devices out. */
    private static final int MAX_REQUESTS_PER_ADDRESS = 2;

    private final Path file;
    private final SecureRandom random = new SecureRandom();
    private final List<byte[]> keys = new ArrayList<>();          // [0] is the one new keys are made with
    private final Map<String, Long> linked = new LinkedHashMap<>(); // computer id -> when it proved the account
    private final Map<String, Long> invites = new LinkedHashMap<>(); // QR invite code -> expiry
    private final Map<String, Request> requests = new LinkedHashMap<>();
    /** "device nonce" of every signed request accepted lately -> when it can be forgotten. */
    private final Map<String, Long> seenNonces = new ConcurrentHashMap<>();
    private volatile long noncesSweptAt;
    private Runnable onChange = () -> {};

    /** A device asking to be let in. {@code secret} lets only that device collect the answer. */
    private static final class Request {
        String requestId;
        String secret;
        String deviceId;
        String name;
        String kind;
        String address;
        byte[] devicePub; // the device's X25519 public key: the answer's key is encrypted to it
        String code;      // shown on the device and in the Orchard window, to tell look-alike requests apart
        long expires;
        String status = "pending"; // pending, approved, denied
    }

    Access(Path dataDir) {
        this.file = dataDir.resolve("access.json");
        load();
        if (keys.isEmpty()) {
            keys.add(newKey());
            save();
        }
    }

    /** Called after anything other devices should hear about (linked computers, pairing requests). */
    void onChange(Runnable r) {
        onChange = r;
    }

    // ------------------------------------------------------------------ keys

    /** The key a device (or "pc:&lt;id&gt;" for an Orchard computer) uses with this account's computers. */
    synchronized String keyFor(String deviceId) {
        return b64url(deviceKey(keys.get(0), deviceId));
    }

    static boolean validDeviceId(String id) {
        return id != null && DEVICE_ID.matcher(id).matches();
    }

    /** A phone or browser id: Orchard computers call each other "pc:&lt;id&gt;", which a device may not pose as. */
    static boolean validPhoneId(String id) {
        return validDeviceId(id) && !id.startsWith("pc:");
    }

    /** The secrets, for a computer that just proved it's on the same account (sent encrypted). */
    synchronized List<String> exportKeys() {
        List<String> out = new ArrayList<>();
        for (byte[] k : keys) out.add(Base64.getEncoder().encodeToString(k));
        return out;
    }

    /** Adds a linked computer's secrets to ours, so devices paired with it are paired with us too. */
    synchronized void merge(List<Object> more) {
        boolean changed = false;
        for (Object o : more) {
            byte[] k;
            try {
                k = Base64.getDecoder().decode(String.valueOf(o));
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (k.length != 32 || containsKey(k)) continue;
            if (keys.size() >= MAX_KEYS) break;
            keys.add(k);
            changed = true;
        }
        if (changed) save();
    }

    private boolean containsKey(byte[] k) {
        for (byte[] x : keys) if (MessageDigest.isEqual(x, k)) return true;
        return false;
    }

    /**
     * Forgets everything: new secret, no linked computers, no invites or requests. Every paired phone and linked
     * computer loses access to this one (they'd have to pair again with the account signed in here).
     */
    void reset(String why) {
        synchronized (this) {
            keys.clear();
            keys.add(newKey());
            linked.clear();
            invites.clear();
            requests.clear();
            save();
        }
        Log.info("Forgot all paired devices and linked computers (" + why + ").");
        onChange.run();
    }

    // ------------------------------------------------------------------ signed requests

    /**
     * The request target that is signed: the path, plus the query without the signature's own parameters
     * ({@link #DEVICE_PARAM}, {@link #AUTH_PARAM}), both exactly as they appear on the wire (not decoded).
     */
    static String target(String rawPath, String rawQuery) {
        StringBuilder q = new StringBuilder();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            for (String part : rawQuery.split("&", -1)) {
                if (part.startsWith(DEVICE_PARAM + "=") || part.startsWith(AUTH_PARAM + "=")) continue;
                if (q.length() > 0) q.append('&');
                q.append(part);
            }
        }
        return (rawPath == null || rawPath.isEmpty() ? "/" : rawPath) + (q.length() > 0 ? "?" + q : "");
    }

    /** {@link #AUTH_HEADER} for a request this computer makes as {@code deviceId} (its own "pc:&lt;id&gt;"). */
    String authorization(String deviceId, String method, String target, byte[] body) {
        byte[] key;
        synchronized (this) {
            key = deviceKey(keys.get(0), deviceId);
        }
        long ts = System.currentTimeMillis();
        String nonce = token(18);
        return "v2." + ts + "." + nonce + "." + b64url(signature(key, method, target, ts, nonce, body));
    }

    /**
     * True if {@code auth} is a fresh signature of this request by {@code deviceId}'s key under any of this account's
     * secrets. Each signature is accepted once: a copy of a request (someone listening on the network) is refused.
     */
    boolean verify(String deviceId, String auth, String method, String target, byte[] body) {
        if (!validDeviceId(deviceId) || auth == null || method == null || target == null) return false;
        Matcher m = AUTH.matcher(auth);
        if (!m.matches()) return false;
        long ts;
        try {
            ts = Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (Math.abs(now - ts) > CLOCK_SLACK_MS) return false;
        String nonce = m.group(2);
        byte[] given = m.group(3).getBytes(StandardCharsets.US_ASCII);
        List<byte[]> secrets;
        synchronized (this) {
            secrets = new ArrayList<>(keys);
        }
        boolean ok = false;
        for (byte[] k : secrets) {
            byte[] expected = b64url(signature(deviceKey(k, deviceId), method, target, ts, nonce, body))
                    .getBytes(StandardCharsets.US_ASCII);
            if (MessageDigest.isEqual(given, expected)) ok = true; // (no early exit: same time for every key)
        }
        if (!ok) return false;
        sweepNonces(now);
        // The nonce is kept until the signature's time is out of the window anyway.
        return seenNonces.putIfAbsent(deviceId + " " + nonce, ts + 2 * CLOCK_SLACK_MS) == null;
    }

    private void sweepNonces(long now) {
        if (now - noncesSweptAt < 30_000 && seenNonces.size() < 50_000) return;
        noncesSweptAt = now;
        for (Iterator<Long> it = seenNonces.values().iterator(); it.hasNext(); ) {
            if (it.next() < now) it.remove();
        }
    }

    static byte[] signature(byte[] deviceKey, String method, String target, long ts, String nonce, byte[] body) {
        String msg = "orchard-req-v2\n" + method.toUpperCase(java.util.Locale.ROOT) + "\n" + target + "\n" + ts + "\n"
                + nonce + "\n" + hex(sha256(body == null ? new byte[0] : body));
        return hmac(deviceKey, msg.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ proving a computer is the linked one

    /**
     * Answers a linked computer's challenge (POST /api/peer/verify): proof that this computer holds the keyring the
     * two swapped when they linked, bound to both ids and the challenger's nonce. An address heard on the network
     * proves nothing (anyone can announce a linked computer's id), so nothing is sent to a computer until it has
     * answered one of these.
     */
    synchronized List<String> peerProofs(String verifierId, String responderId, String nonce) {
        byte[] msg = peerMessage(verifierId, responderId, nonce);
        List<String> out = new ArrayList<>();
        for (byte[] k : keys) out.add(b64url(hmac(k, msg)));
        return out;
    }

    /** True if one of {@code proofs} was made with a secret in our keyring (see {@link #peerProofs}). */
    boolean checkPeerProofs(String verifierId, String responderId, String nonce, List<Object> proofs) {
        if (proofs == null || proofs.size() > MAX_KEYS * 2) return false;
        byte[] msg = peerMessage(verifierId, responderId, nonce);
        List<byte[]> secrets;
        synchronized (this) {
            secrets = new ArrayList<>(keys);
        }
        boolean ok = false;
        for (byte[] k : secrets) {
            byte[] expected = b64url(hmac(k, msg)).getBytes(StandardCharsets.US_ASCII);
            for (Object p : proofs) {
                if (p instanceof String s && MessageDigest.isEqual(s.getBytes(StandardCharsets.US_ASCII), expected)) ok = true;
            }
        }
        return ok;
    }

    private static byte[] peerMessage(String verifierId, String responderId, String nonce) {
        return ("orchard-peer-v2|" + verifierId + "|" + responderId + "|" + nonce).getBytes(StandardCharsets.UTF_8);
    }

    static boolean validNonce(String nonce) {
        return nonce != null && nonce.length() >= 16 && nonce.length() <= 64 && B64URL.matcher(nonce).matches();
    }

    // ------------------------------------------------------------------ linked computers

    synchronized boolean isLinked(String computerId) {
        return linked.containsKey(computerId);
    }

    void markLinked(String computerId) {
        synchronized (this) {
            linked.put(computerId, System.currentTimeMillis());
            save();
        }
        onChange.run();
    }

    void unlink(String computerId) {
        boolean had;
        synchronized (this) {
            had = linked.remove(computerId) != null;
            if (had) save();
        }
        if (had) onChange.run();
    }

    // ------------------------------------------------------------------ phones: QR invites

    /**
     * A code for the QR code in the Orchard window: whoever opens the address with it is paired (10 minutes, once).
     * The code is never sent over the network: it sits in the address's #fragment, and the phone only proves it has it.
     */
    synchronized Map<String, Object> invite() {
        long now = System.currentTimeMillis();
        invites.values().removeIf(exp -> exp < now);
        // Reuse a fresh one, so reopening the panel doesn't change the QR code every time.
        for (Map.Entry<String, Long> e : invites.entrySet()) {
            if (e.getValue() - now > INVITE_MS / 2) return Json.obj("code", e.getKey(), "expires", e.getValue());
        }
        String code = token(18);
        invites.put(code, now + INVITE_MS);
        return Json.obj("code", code, "expires", now + INVITE_MS);
    }

    /**
     * Pairs a device that came with a QR invite. {@code proof} is HMAC(code, "orchard-claim-v2:" + deviceId), so the
     * code itself never crosses the network. Returns {deviceId, wrapped}: the device's key encrypted with
     * HMAC(code, "orchard-wrap-v2:" + deviceId), which only a holder of the code can undo. Null if no invite matches.
     * An invite works once: the next phone gets a fresh QR code.
     */
    synchronized Map<String, Object> claim(String proof, String deviceId) {
        if (proof == null || !validPhoneId(deviceId)) return null;
        long now = System.currentTimeMillis();
        invites.values().removeIf(exp -> exp < now);
        byte[] given = proof.getBytes(StandardCharsets.US_ASCII);
        String matched = null;
        for (String code : invites.keySet()) {
            byte[] expected = b64url(hmac(utf8(code), utf8("orchard-claim-v2:" + deviceId))).getBytes(StandardCharsets.US_ASCII);
            if (MessageDigest.isEqual(given, expected)) matched = code;
        }
        if (matched == null) return null;
        invites.remove(matched);
        byte[] wrap = hmac(utf8(matched), utf8("orchard-wrap-v2:" + deviceId));
        return Json.obj("deviceId", deviceId, "wrapped", b64url(xor(deviceKey(keys.get(0), deviceId), wrap)));
    }

    // ------------------------------------------------------------------ phones: asking to be let in

    /**
     * A device without a key asks to be let in; the Orchard window shows Allow / Deny with its address and a code the
     * device shows too. {@code pub} is the device's X25519 public key (base64url): the key is sent back encrypted to it.
     */
    Map<String, Object> request(String deviceId, String name, String kind, String pub, String address) {
        if (!validPhoneId(deviceId)) throw new WebServer.HttpError(400, "Bad device id");
        byte[] devicePub = decodeB64url(pub);
        if (devicePub == null || devicePub.length != 32) {
            throw new WebServer.HttpError(400, "This page is out of date: reload it and try again.");
        }
        Request r = new Request();
        synchronized (this) {
            expireRequests();
            requests.values().removeIf(x -> x.deviceId.equals(deviceId) && "pending".equals(x.status)
                    && x.address.equals(clean(address, "?")));
            int fromHere = 0;
            for (Request x : requests.values()) if ("pending".equals(x.status) && x.address.equals(clean(address, "?"))) fromHere++;
            if (requests.size() >= MAX_REQUESTS || fromHere >= MAX_REQUESTS_PER_ADDRESS) {
                throw new WebServer.HttpError(429, "Too many devices are asking at once; try again in a few minutes.");
            }
            r.requestId = token(9);
            r.secret = token(18);
            r.deviceId = deviceId;
            r.name = clean(name, "A device");
            r.kind = clean(kind, "browser");
            r.address = clean(address, "?");
            r.devicePub = devicePub;
            r.code = confirmCode(r.requestId, pub);
            r.expires = System.currentTimeMillis() + REQUEST_MS;
            requests.put(r.requestId, r);
        }
        Log.info("Device asking for access: " + r.name + " at " + r.address + " (code " + r.code + ")");
        onChange.run();
        return Json.obj("id", r.requestId, "secret", r.secret);
    }

    /**
     * The code a request shows on both screens: 6 digits of SHA-256 over its id and the device's public key. A
     * look-alike request from another device ("Your iPhone") shows a different code than the phone in your hand.
     */
    static String confirmCode(String requestId, String pub) {
        byte[] h = sha256(utf8("orchard-confirm-v2|" + requestId + "|" + pub));
        long n = ((h[0] & 0xffL) << 24) | ((h[1] & 0xffL) << 16) | ((h[2] & 0xffL) << 8) | (h[3] & 0xffL);
        String digits = String.valueOf(1_000_000 + n % 1_000_000).substring(1);
        return digits.substring(0, 3) + " " + digits.substring(3);
    }

    /**
     * What happened to a request (asked by the device that made it). Once allowed: {status: "approved", deviceId,
     * pub, wrapped}, where {@code pub} is a one-off X25519 key of ours and {@code wrapped} the device's key XOR
     * HMAC(shared secret, "orchard-wrap-v2:" + deviceId + "|" + request id).
     */
    synchronized Map<String, Object> requestStatus(String id, String secret) {
        expireRequests();
        Request r = id == null ? null : requests.get(id);
        if (r == null || secret == null || !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),
                r.secret.getBytes(StandardCharsets.UTF_8))) {
            return Json.obj("status", "expired");
        }
        if ("approved".equals(r.status)) {
            requests.remove(id);
            byte[] priv = new byte[32];
            random.nextBytes(priv);
            byte[] shared = x25519(priv, r.devicePub);
            if (isZero(shared)) return Json.obj("status", "denied"); // a degenerate key: nothing can be agreed with it
            byte[] wrap = hmac(shared, utf8("orchard-wrap-v2:" + r.deviceId + "|" + r.requestId));
            return Json.obj("status", "approved", "deviceId", r.deviceId, "pub", b64url(x25519(priv, X25519_BASE)),
                    "wrapped", b64url(xor(deviceKey(keys.get(0), r.deviceId), wrap)));
        }
        if ("denied".equals(r.status)) requests.remove(id);
        return Json.obj("status", r.status);
    }

    /** Requests waiting for an answer, for the Orchard window. */
    synchronized List<Map<String, Object>> pending() {
        expireRequests();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Request r : requests.values()) {
            if ("pending".equals(r.status)) {
                out.add(Json.obj("id", r.requestId, "name", r.name, "kind", r.kind, "address", r.address, "code", r.code));
            }
        }
        return out;
    }

    void decide(String id, boolean allow) {
        String name;
        synchronized (this) {
            Request r = id == null ? null : requests.get(id);
            if (r == null || !"pending".equals(r.status)) throw new WebServer.HttpError(404, "That request has expired.");
            r.status = allow ? "approved" : "denied";
            r.expires = System.currentTimeMillis() + 60_000; // time for the device to collect the answer
            name = r.name;
        }
        Log.info((allow ? "Allowed " : "Denied ") + name + ".");
        onChange.run();
    }

    private void expireRequests() {
        long now = System.currentTimeMillis();
        requests.values().removeIf(r -> r.expires < now);
    }

    // ------------------------------------------------------------------ crypto helpers

    private byte[] newKey() {
        byte[] k = new byte[32];
        random.nextBytes(k);
        return k;
    }

    String token(int bytes) {
        byte[] b = new byte[bytes];
        random.nextBytes(b);
        return b64url(b);
    }

    /** A device's key under one secret (raw bytes; devices hold it as base64url). */
    private static byte[] deviceKey(byte[] secret, String deviceId) {
        return hmac(secret, utf8("orchard-device-v1:" + deviceId));
    }

    static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] b) {
        char[] digits = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(digits[(x >> 4) & 15]).append(digits[x & 15]);
        return sb.toString();
    }

    static String b64url(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Base64url without padding, or null if it isn't. */
    static byte[] decodeB64url(String s) {
        if (s == null || !B64URL.matcher(s).matches()) return null;
        try {
            return Base64.getUrlDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] xor(byte[] a, byte[] b) {
        byte[] out = new byte[a.length];
        for (int i = 0; i < a.length; i++) out[i] = (byte) (a[i] ^ b[i]);
        return out;
    }

    private static boolean isZero(byte[] b) {
        int acc = 0;
        for (byte x : b) acc |= x;
        return acc == 0;
    }

    // X25519 (RFC 7748), in plain BigInteger arithmetic: the same on every Java and every Android version, and the
    // same as the browser side (web/js/sig.js). Only used for the one-off keys of a pairing request.
    private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger A24 = BigInteger.valueOf(121665);
    static final byte[] X25519_BASE = new byte[32];

    static {
        X25519_BASE[0] = 9;
    }

    static byte[] x25519(byte[] scalar, byte[] u) {
        byte[] k = scalar.clone();
        k[0] &= (byte) 248;
        k[31] &= 127;
        k[31] |= 64;
        byte[] ub = u.clone();
        ub[31] &= 127;
        BigInteger kn = littleEndian(k);
        BigInteger x1 = littleEndian(ub).mod(P);
        BigInteger x2 = BigInteger.ONE, z2 = BigInteger.ZERO, x3 = x1, z3 = BigInteger.ONE;
        int swap = 0;
        for (int t = 254; t >= 0; t--) {
            int kt = kn.testBit(t) ? 1 : 0;
            swap ^= kt;
            if (swap == 1) {
                BigInteger tmp = x2; x2 = x3; x3 = tmp;
                tmp = z2; z2 = z3; z3 = tmp;
            }
            swap = kt;
            BigInteger a = x2.add(z2).mod(P), aa = a.multiply(a).mod(P);
            BigInteger b = x2.subtract(z2).mod(P), bb = b.multiply(b).mod(P);
            BigInteger e = aa.subtract(bb).mod(P);
            BigInteger c = x3.add(z3).mod(P), d = x3.subtract(z3).mod(P);
            BigInteger da = d.multiply(a).mod(P), cb = c.multiply(b).mod(P);
            BigInteger sum = da.add(cb).mod(P), diff = da.subtract(cb).mod(P);
            x3 = sum.multiply(sum).mod(P);
            z3 = x1.multiply(diff.multiply(diff)).mod(P);
            x2 = aa.multiply(bb).mod(P);
            z2 = e.multiply(aa.add(A24.multiply(e))).mod(P);
        }
        if (swap == 1) {
            x2 = x3;
            z2 = z3;
        }
        BigInteger r = x2.multiply(z2.modPow(P.subtract(BigInteger.valueOf(2)), P)).mod(P); // (no BigInteger.TWO on old Android)
        byte[] out = new byte[32];
        for (int i = 0; i < 32; i++) {
            out[i] = (byte) r.intValue();
            r = r.shiftRight(8);
        }
        return out;
    }

    private static BigInteger littleEndian(byte[] b) {
        byte[] be = new byte[b.length + 1]; // leading 0: always positive
        for (int i = 0; i < b.length; i++) be[b.length - i] = b[i];
        return new BigInteger(be);
    }

    private static String clean(String s, String def) {
        if (s == null) return def;
        s = s.replaceAll("\\p{Cntrl}", "").trim();
        if (s.isEmpty()) return def;
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    // ------------------------------------------------------------------ storage

    private void load() {
        try {
            if (!Files.exists(file)) return;
            Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            for (Object o : Json.list(m.get("keys"))) {
                byte[] k = Base64.getDecoder().decode(String.valueOf(o));
                if (k.length == 32) keys.add(k);
            }
            Map<String, Object> l = Json.map(m.get("linked"));
            if (l != null) l.forEach((id, t) -> linked.put(id, t instanceof Number n ? n.longValue() : 0L));
        } catch (IOException | RuntimeException e) {
            // Unreadable: start over (devices pair again). Keep the broken file for a look.
            Log.warn("Could not read " + file + " (" + e.getMessage() + "); paired devices must pair again.");
            try {
                Files.move(file, file.resolveSibling("access.broken.json"), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // nothing more to do
            }
            keys.clear();
            linked.clear();
        }
    }

    private void save() {
        List<String> k = new ArrayList<>();
        for (byte[] b : keys) k.add(Base64.getEncoder().encodeToString(b));
        String json = Json.write(Json.obj("keys", k, "linked", new LinkedHashMap<>(linked)));
        try {
            Path tmp = file.resolveSibling("access.json.tmp");
            Files.write(tmp, json.getBytes(StandardCharsets.UTF_8)); // (not writeString: this file is shared with the Android app)
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Log.warn("Could not save " + file + ": " + e.getMessage());
        }
    }
}
