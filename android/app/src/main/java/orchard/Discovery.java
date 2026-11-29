package orchard;

import java.io.File;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;

/**
 * Finds Orchard computers (and other Orchard phones), speaking the desktop's discovery: a UDP heartbeat
 * {@code {"app":"orchard","id","name","port"}} every 3 s on 239.255.77.77:8788. A computer forgets a speaker after
 * 10 s without one.
 *
 * <p>Multicast often doesn't make it between a phone and a computer, even at home: mesh routers commonly drop it
 * between Wi-Fi and wired devices, and campus/work networks block it. So, on top of multicast:
 * <ul>
 *   <li><b>Unicast heartbeats</b> to every Orchard heard from, and to where Orchards were found before (remembered
 *       across restarts, {@code known-speakers.txt}). A computer receiving those keeps the phone listed.</li>
 *   <li><b>Asking directly</b>: a known Orchard whose own heartbeat hasn't arrived lately is asked for its public
 *       {@code /api/info}; an answer counts as hearing from it.</li>
 *   <li><b>Looking around</b>: while no Orchard is known, the phone checks its own network for Orchard's port (8787)
 *       every few minutes and asks whatever answers for {@code /api/info}.</li>
 *   <li>Over Tailscale, a computer sends to every tailnet device, so it reaches the phone (which can't list the
 *       tailnet itself); the unicast heartbeats take it from there.</li>
 * </ul>
 * Interfaces are re-checked every few seconds: phones change and lose Wi-Fi.
 */
final class Discovery {
    private static final String GROUP = "239.255.77.77";
    static final int PORT = 8788;
    /** Where Orchard computers listen unless started with another --port. */
    private static final int ORCHARD_PORT = 8787;
    private static final long EXPIRY_MS = 10_000;
    private static final long PREFER_MS = 7_000;
    /** Ask a known Orchard directly when its heartbeat hasn't come for this long. */
    private static final long ASK_AFTER_MS = 4_000;
    private static final long FIRST_LOOK_MS = 10_000;
    private static final long LOOK_EVERY_MS = 3 * 60_000;
    /** Looking around covers at most this many addresses (a /22, e.g. eero's 192.168.4.0–192.168.7.255). */
    private static final int MAX_LOOK = 1024;
    private static final int MAX_REMEMBERED = 16;
    /** Anything on the network can send heartbeats under any id: these bound what it can make us keep. */
    private static final int MAX_IDS = 256;
    private static final int MAX_ADDRESSES_PER_ID = 8;

    record Peer(String id, String name, String url, long lastSeen) {}

    private final String selfId;
    private final String selfName;
    private final int httpPort;
    private final File rememberFile;
    private final Runnable onChange;
    /**
     * Every address each id was heard at lately. A heartbeat proves nothing (anyone can claim a linked computer's id),
     * so a new address never replaces a known one: all are kept, and the one used is picked by {@link #choose},
     * preferring an address that proved it is that computer ({@link PeerTrust}).
     */
    private final Map<String, Map<String, Peer>> heardAt = new ConcurrentHashMap<>();
    /** The address in use for each id (what {@link #peers} returns). */
    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private volatile BiPredicate<String, String> proven = (id, url) -> false;
    /** Proven addresses already moved to the front of {@link #remembered} in this run. */
    private final Set<String> promoted = ConcurrentHashMap.newKeySet();
    private final Set<String> joined = new HashSet<>();
    /** "host:port" where Orchards were found (newest first), also from earlier runs. */
    private final List<String> remembered = new ArrayList<>();
    private final ExecutorService asking = Executors.newFixedThreadPool(32, r -> {
        Thread t = new Thread(r, "discovery-ask");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> askingNow = ConcurrentHashMap.newKeySet();
    private final long startedAt = System.currentTimeMillis();
    private volatile long lastLook;
    private volatile boolean looking;
    private MulticastSocket socket;
    private InetAddress group;
    private volatile boolean running;

    Discovery(String selfId, String selfName, int httpPort, File rememberFile, Runnable onChange) {
        this.selfId = selfId;
        this.selfName = selfName;
        this.httpPort = httpPort;
        this.rememberFile = rememberFile;
        this.onChange = onChange;
        try {
            if (rememberFile != null && rememberFile.isFile()) {
                for (String line : new String(Files.readAllBytes(rememberFile.toPath()), StandardCharsets.UTF_8).split("\n")) {
                    String entry = normalize(line.trim());
                    if (entry != null && remembered.size() < MAX_REMEMBERED) remembered.add(entry);
                }
            }
        } catch (IOException e) {
            Log.debug("Can't read remembered speakers: " + e.getMessage());
        }
    }

    void start() {
        try {
            group = InetAddress.getByName(GROUP);
            socket = new MulticastSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(PORT));
            socket.setTimeToLive(1);
        } catch (IOException e) {
            Log.warn("Speaker discovery disabled: cannot open UDP port " + PORT + ": " + e.getMessage());
            return;
        }
        running = true;
        daemon("discovery-rx", this::receiveLoop);
        daemon("discovery-tx", () -> {
            while (running) {
                try {
                    joinInterfaces();
                    announce();
                    askKnown();
                    maybeLookAround();
                    expire();
                } catch (RuntimeException e) {
                    Log.debug("Discovery round failed: " + e);
                }
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    List<Peer> peers() {
        List<Peer> list = new ArrayList<>(peers.values());
        list.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        return list;
    }

    Peer peerByUrl(String url) {
        for (Peer p : peers.values()) if (p.url().equals(url)) return p;
        return null;
    }

    /** Every (id, address) heard lately, for {@link PeerTrust} to challenge. */
    List<PeerTrust.Candidate> candidates() {
        List<PeerTrust.Candidate> out = new ArrayList<>();
        heardAt.forEach((id, byUrl) -> byUrl.keySet().forEach(url -> out.add(new PeerTrust.Candidate(id, url))));
        return out;
    }

    /** Which addresses are proven (preferred over any other address heard for the same id). */
    void setProven(BiPredicate<String, String> p) {
        proven = p;
    }

    /** Picks the addresses again (call when what is proven changed). */
    void refresh() {
        if (choose()) onChange.run();
    }

    // ------------------------------------------------------------------ heartbeats

    private synchronized void joinInterfaces() {
        Set<String> now = new HashSet<>();
        for (NetworkInterface ni : Net.lanInterfaces()) {
            now.add(ni.getName());
            if (joined.contains(ni.getName())) continue;
            try {
                socket.joinGroup(new InetSocketAddress(group, PORT), ni);
                joined.add(ni.getName());
                Log.info("Looking for Orchard speakers on " + ni.getName());
            } catch (IOException e) {
                Log.debug("Can't join multicast on " + ni.getName() + ": " + e.getMessage());
            }
        }
        joined.retainAll(now);
    }

    private byte[] packet() {
        return Json.write(Json.obj("app", "orchard", "id", selfId, "name", selfName, "port", httpPort))
                .getBytes(StandardCharsets.UTF_8);
    }

    private void announce() {
        byte[] data = packet();
        for (NetworkInterface ni : Net.lanInterfaces()) {
            try {
                synchronized (this) {
                    socket.setNetworkInterface(ni);
                    socket.send(new DatagramPacket(data, data.length, group, PORT));
                }
            } catch (IOException ignored) {
                // this interface can't send multicast
            }
        }
        // Unicast: every Orchard heard from, and everywhere one was found before.
        Set<String> hosts = new LinkedHashSet<>();
        for (Peer p : peers.values()) hosts.add(host(p.url()));
        for (String entry : rememberedCopy()) hosts.add(entry.substring(0, entry.lastIndexOf(':')));
        for (String h : hosts) {
            try {
                sendTo(InetAddress.getByName(h), data);
            } catch (IOException e) {
                Log.debug("Bad speaker address " + h);
            }
        }
    }

    private void sendTo(InetAddress target, byte[] data) {
        try {
            socket.send(new DatagramPacket(data, data.length, target, PORT));
        } catch (IOException e) {
            Log.debug("Discovery packet to " + target.getHostAddress() + " failed: " + e.getMessage());
        }
    }

    private void expire() {
        long now = System.currentTimeMillis();
        boolean changed;
        synchronized (this) {
            for (Map<String, Peer> byUrl : heardAt.values()) byUrl.values().removeIf(p -> now - p.lastSeen() > EXPIRY_MS);
            heardAt.values().removeIf(Map::isEmpty);
            changed = choose();
        }
        if (changed) onChange.run();
    }

    /**
     * Picks one address per id: a proven one first, then a direct LAN address over Tailscale over anything else; on a
     * tie the one in use keeps its place while it's heard, else the most recently heard. True if anything changed.
     */
    private synchronized boolean choose() {
        long now = System.currentTimeMillis();
        boolean changed = peers.keySet().retainAll(heardAt.keySet());
        for (Map.Entry<String, Map<String, Peer>> e : heardAt.entrySet()) {
            Peer current = peers.get(e.getKey());
            Peer best = null;
            for (Peer p : e.getValue().values()) if (best == null || better(p, best, current, now)) best = p;
            if (best == null) {
                changed |= peers.remove(e.getKey()) != null;
                continue;
            }
            peers.put(e.getKey(), best);
            String entry = host(best.url()) + ":" + best.url().substring(best.url().lastIndexOf(':') + 1);
            if (proven.test(best.id(), best.url())) {
                if (promoted.add(entry)) remember(entry, true); // (once per run: not on every heartbeat)
            } else if (current == null || !current.url().equals(best.url())) {
                remember(entry, false);
            }
            if (current == null || !current.url().equals(best.url()) || !current.name().equals(best.name())) {
                changed = true;
                Log.info("Found speaker: " + best.name() + " at " + best.url());
            }
        }
        return changed;
    }

    private boolean better(Peer a, Peer b, Peer current, long now) {
        boolean pa = proven.test(a.id(), a.url()), pb = proven.test(b.id(), b.url());
        if (pa != pb) return pa;
        int ra = rank(a.url()), rb = rank(b.url());
        if (ra != rb) return ra < rb;
        boolean ca = current != null && current.url().equals(a.url()) && now - a.lastSeen() < PREFER_MS;
        boolean cb = current != null && current.url().equals(b.url()) && now - b.lastSeen() < PREFER_MS;
        if (ca != cb) return ca;
        return a.lastSeen() > b.lastSeen();
    }

    private void receiveLoop() {
        byte[] buf = new byte[2048];
        while (running && !socket.isClosed()) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                Map<String, Object> msg = Json.parseObject(
                        new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8));
                String appTag = Json.str(msg, "app");
                if (!("orchard".equals(appTag) || "juice".equals(appTag))) continue;
                long port = msg.get("port") instanceof Number n ? n.longValue() : 0;
                heard(Json.str(msg, "id"), Json.str(msg, "name"), packet.getAddress(), port);
            } catch (IOException e) {
                if (!running || socket.isClosed()) return;
            } catch (RuntimeException e) {
                Log.debug("Ignoring bad discovery packet: " + e.getMessage());
            }
        }
    }

    /** An Orchard made itself known (a heartbeat, or an answer when asked directly). */
    private void heard(String id, String rawName, InetAddress from, long port) {
        if (id == null || id.equals(selfId) || !Access.validDeviceId(id) || port <= 0 || port > 65535) return;
        String url = "http://" + from.getHostAddress() + ":" + port;
        rawName = rawName == null ? null : rawName.replaceAll("\\p{Cntrl}", "").trim();
        if (rawName != null && rawName.length() > 60) rawName = rawName.substring(0, 60);
        String name = rawName == null || rawName.isEmpty() ? from.getHostAddress() : rawName;
        long now = System.currentTimeMillis();
        boolean isNew;
        synchronized (this) {
            Map<String, Peer> byUrl = heardAt.get(id);
            if (byUrl == null) {
                if (heardAt.size() >= MAX_IDS) return;
                byUrl = new ConcurrentHashMap<>();
                heardAt.put(id, byUrl);
            }
            isNew = !byUrl.containsKey(url);
            if (isNew && byUrl.size() >= MAX_ADDRESSES_PER_ID) return;
            byUrl.put(url, new Peer(id, name, url, now));
        }
        if (choose()) onChange.run();
        if (isNew) sendTo(from, packet()); // introduce ourselves at once
    }

    // ------------------------------------------------------------------ asking directly

    /** Known Orchards whose heartbeat didn't come lately (multicast dropped somewhere): ask them. */
    private void askKnown() {
        long now = System.currentTimeMillis();
        Set<String> live = new HashSet<>();
        Set<String> targets = new LinkedHashSet<>();
        for (Peer p : peers.values()) {
            String hostPort = p.url().substring("http://".length());
            if (now - p.lastSeen() <= ASK_AFTER_MS) live.add(hostPort);
            else targets.add(hostPort);
        }
        for (String entry : rememberedCopy()) if (!live.contains(entry)) targets.add(entry);
        for (String t : targets) {
            int colon = t.lastIndexOf(':');
            ask(t.substring(0, colon), Integer.parseInt(t.substring(colon + 1)), 1500);
        }
    }

    /** GET http://host:port/api/info (public on every Orchard); an answer counts as a heartbeat. */
    private void ask(String host, int port, int timeoutMs) {
        String key = host + ":" + port;
        if (!askingNow.add(key)) return;
        try {
            asking.execute(() -> {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL("http://" + key + "/api/info").openConnection();
                    try {
                        c.setConnectTimeout(timeoutMs);
                        c.setReadTimeout(timeoutMs * 2);
                        c.setInstanceFollowRedirects(false);
                        if (c.getResponseCode() != 200) return;
                        Map<String, Object> info = Json.parseObject(AccountLink.readAll(c.getInputStream()));
                        long p = info.get("port") instanceof Number n && n.longValue() > 0 ? n.longValue() : port;
                        heard(Json.str(info, "id"), Json.str(info, "name"), InetAddress.getByName(host), p);
                    } finally {
                        c.disconnect();
                    }
                } catch (Exception e) {
                    Log.debug("No Orchard answering at " + key + ": " + e.getMessage());
                } finally {
                    askingNow.remove(key);
                }
            });
        } catch (RuntimeException e) {
            askingNow.remove(key);
        }
    }

    /** While no Orchard is known: check this network for Orchard's port, every few minutes. */
    private void maybeLookAround() {
        long now = System.currentTimeMillis();
        if (!peers.isEmpty() || looking || now - startedAt < FIRST_LOOK_MS || now - lastLook < LOOK_EVERY_MS) return;
        lastLook = now;
        looking = true;
        daemon("discovery-look", () -> {
            try {
                lookAround();
            } finally {
                looking = false;
            }
        });
    }

    private void lookAround() {
        List<String> targets = new ArrayList<>();
        Set<String> own = new HashSet<>();
        List<String> where = new ArrayList<>();
        for (NetworkInterface ni : Net.lanInterfaces()) {
            for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                InetAddress a = ia.getAddress();
                if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                own.add(a.getHostAddress());
                int prefix = Math.max(ia.getNetworkPrefixLength(), 22); // never more than 1024 addresses
                if (prefix > 30) continue;
                byte[] b = a.getAddress();
                int ip = ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
                int base = ip & (-1 << (32 - prefix));
                int count = 1 << (32 - prefix);
                where.add(ipString(base) + "/" + prefix);
                for (int i = 1; i < count - 1 && targets.size() < MAX_LOOK; i++) targets.add(ipString(base + i));
            }
        }
        targets.removeAll(own);
        if (targets.isEmpty()) return;
        Log.info("No Orchard heard yet; checking " + String.join(", ", where) + " for Orchard computers…");
        AtomicInteger open = new AtomicInteger();
        List<Future<?>> jobs = new ArrayList<>();
        for (String t : targets) {
            jobs.add(asking.submit(() -> {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(t, ORCHARD_PORT), 400);
                } catch (IOException e) {
                    return; // nothing there
                }
                open.incrementAndGet();
                ask(t, ORCHARD_PORT, 2000);
            }));
        }
        for (Future<?> j : jobs) {
            try {
                j.get();
            } catch (Exception ignored) {
                // one address failing doesn't matter
            }
        }
        Log.info("Checked " + String.join(", ", where) + ": " + open.get() + " device(s) answer on port " + ORCHARD_PORT + ".");
    }

    // ------------------------------------------------------------------ helpers

    private List<String> rememberedCopy() {
        synchronized (remembered) {
            return new ArrayList<>(remembered);
        }
    }

    /**
     * Keeps where an Orchard was found ("host:port"), on disk for the next start. A proven linked computer goes to the
     * front; an address nothing has proven only fills a free place, so made-up heartbeats can't push your computers
     * out of the list.
     */
    private void remember(String entry, boolean isProven) {
        synchronized (remembered) {
            if (isProven) {
                if (!remembered.isEmpty() && remembered.get(0).equals(entry)) return;
                remembered.remove(entry);
                remembered.add(0, entry);
            } else {
                if (remembered.contains(entry) || remembered.size() >= MAX_REMEMBERED) return;
                remembered.add(entry);
            }
            while (remembered.size() > MAX_REMEMBERED) remembered.remove(remembered.size() - 1);
            if (rememberFile == null) return;
            try {
                Files.write(rememberFile.toPath(), String.join("\n", remembered).getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                Log.debug("Can't save remembered speakers: " + e.getMessage());
            }
        }
    }

    /** "ip:port" (a bare ip, as the previous build saved them, means port 8787), or null if it isn't one. */
    private static String normalize(String s) {
        if (s.isEmpty()) return null;
        int colon = s.lastIndexOf(':');
        String host = colon > 0 ? s.substring(0, colon) : s;
        String port = colon > 0 ? s.substring(colon + 1) : String.valueOf(ORCHARD_PORT);
        if (!host.matches("\\d{1,3}(\\.\\d{1,3}){3}") || !port.matches("\\d{1,5}")) return null;
        return host + ":" + port;
    }

    private static String ipString(int ip) {
        return ((ip >>> 24) & 0xff) + "." + ((ip >>> 16) & 0xff) + "." + ((ip >>> 8) & 0xff) + "." + (ip & 0xff);
    }

    private static int rank(InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64) return 1; // Tailscale
        return a.isSiteLocalAddress() ? 0 : 2;
    }

    private static int rank(String url) {
        try {
            return rank(InetAddress.getByName(host(url)));
        } catch (Exception e) {
            return 2;
        }
    }

    private static String host(String url) {
        return url.substring("http://".length(), url.lastIndexOf(':'));
    }

    private static void daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }
}
