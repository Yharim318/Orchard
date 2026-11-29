package orchard;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Which network address really is a linked computer. Discovery only tells us "something at 192.168.1.20 says it is
 * computer X": anyone on the network can send that, including for a linked computer's id (it is in every heartbeat).
 * So before an address is used for a linked computer (listed as a speaker, sent commands, relayed), that computer
 * must answer a challenge with proof that it holds the keyring the two swapped when they linked
 * ({@link Access#peerProofs}). Linked addresses are re-checked every few minutes; a computer that no longer has our
 * keyring (it signed out of Apple Music, which resets its keys) is unlinked, as before, and linking starts again.
 *
 * <p>Shared with the Android app (copied at build time).
 */
final class PeerTrust {

    record Candidate(String id, String url) {}

    /** POSTs JSON to a URL and returns its JSON answer; throws unless the answer is 200 with a JSON object. */
    interface Transport {
        Map<String, Object> post(String url, Map<String, Object> body) throws Exception;
    }

    private static final long RECHECK_TRUSTED_MS = 2 * 60_000;
    private static final long RETRY_UNTRUSTED_MS = 20_000;

    private final String selfId;
    private final Access access;
    private final Transport transport;
    private final Executor executor;
    private volatile Runnable onChange = () -> {};
    /** Computer id -> its proven addresses (one computer is often heard on several: Wi-Fi, Tailscale…). */
    private final Map<String, Set<String>> trusted = new ConcurrentHashMap<>();
    private final Map<String, Long> lastCheck = new ConcurrentHashMap<>();   // "id url" -> last challenge
    private final Set<String> checking = ConcurrentHashMap.newKeySet();

    PeerTrust(String selfId, Access access, Transport transport, Executor executor) {
        this.selfId = selfId;
        this.access = access;
        this.transport = transport;
        this.executor = executor;
    }

    /** Called when an address becomes (or stops being) trusted, so speaker lists can be sent again. */
    void onChange(Runnable r) {
        onChange = r;
    }

    /** True if {@code url} has proved to be linked computer {@code id}. */
    boolean trusted(String id, String url) {
        if (id == null || url == null) return false;
        Set<String> urls = trusted.get(id);
        return urls != null && urls.contains(url);
    }

    /** Challenges every address heard for a linked computer that isn't proven yet, and re-checks proven ones. */
    void tick(List<Candidate> candidates) {
        long now = System.currentTimeMillis();
        boolean changed = trusted.keySet().removeIf(id -> !access.isLinked(id));
        Set<String> present = new HashSet<>();
        for (Candidate c : candidates) {
            if (c.id() == null || c.url() == null) continue;
            String key = c.id() + " " + c.url();
            present.add(key);
            if (!access.isLinked(c.id())) continue;
            long every = trusted(c.id(), c.url()) ? RECHECK_TRUSTED_MS : RETRY_UNTRUSTED_MS;
            Long last = lastCheck.get(key);
            if (last != null && now - last < every) continue;
            if (!checking.add(key)) continue;
            lastCheck.put(key, now);
            try {
                executor.execute(() -> {
                    try {
                        check(c);
                    } finally {
                        checking.remove(key);
                    }
                });
            } catch (RuntimeException e) {
                checking.remove(key);
            }
        }
        lastCheck.keySet().retainAll(present);
        // An address not heard any more must prove itself again if it comes back (it may be someone else's by then).
        for (Map.Entry<String, Set<String>> e : trusted.entrySet()) {
            changed |= e.getValue().removeIf(url -> !present.contains(e.getKey() + " " + url));
        }
        trusted.values().removeIf(Set::isEmpty);
        if (changed) onChange.run();
    }

    private void check(Candidate c) {
        String nonce = access.token(18);
        Map<String, Object> answer;
        try {
            answer = transport.post(c.url() + "/api/peer/verify", Json.obj("from", selfId, "nonce", nonce));
        } catch (Exception e) {
            // Unreachable just now, or an Orchard too old to answer: nothing changes (discovery drops gone ones).
            Log.debug("No proof from " + c.url() + " (" + e.getMessage() + ")");
            return;
        }
        boolean answeredAsIt = c.id().equals(Json.str(answer, "id"));
        if (answeredAsIt && access.checkPeerProofs(selfId, c.id(), nonce, Json.list(answer.get("proofs")))) {
            if (trusted.computeIfAbsent(c.id(), k -> ConcurrentHashMap.newKeySet()).add(c.url())) {
                Log.info("Confirmed the linked Orchard at " + c.url() + ".");
                onChange.run();
            }
            return;
        }
        if (answeredAsIt && trusted(c.id(), c.url())) {
            // The computer proven at this very address no longer holds our keyring: it signed out of Apple Music.
            trusted.remove(c.id());
            Log.info("The Orchard at " + c.url() + " no longer accepts this one (signed out of Apple Music?); "
                    + "checking the account again.");
            access.unlink(c.id());
            onChange.run();
        } else {
            Log.debug("Ignoring " + c.url() + ": it claims to be a linked Orchard but can't prove it.");
        }
    }
}
