package orchard;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Live events for every open Orchard UI using this phone as its speaker, like the desktop Hub: the app's own page
 * (events pushed over its message channel, see {@link HostLink}) and browsers or Orchard computers on the network
 * (Server-Sent Events from {@link LanServer}).
 */
final class Hub {

    abstract static class Client {
        final String deviceId;
        final String name;
        final String kind;
        final long since = System.currentTimeMillis();
        /** The app's own page on this phone: keeps its connection when keys are reset. */
        volatile boolean local;

        Client(String deviceId, String name, String kind) {
            this.deviceId = deviceId;
            this.name = name;
            this.kind = kind;
        }

        void close() {
        }

        abstract boolean send(String event, String json);

        void ping() {
        }
    }

    /** A device on the network holding an open event stream. */
    static final class SseClient extends Client {
        private final OutputStream out;
        private final CountDownLatch done = new CountDownLatch(1);

        SseClient(String deviceId, String name, String kind, OutputStream out) {
            super(deviceId, name, kind);
            this.out = out;
        }

        private synchronized boolean write(String text) {
            if (done.getCount() == 0) return false;
            try {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.flush();
                return true;
            } catch (IOException e) {
                done.countDown();
                return false;
            }
        }

        @Override
        boolean send(String event, String json) {
            return write("event: " + event + "\ndata: " + json + "\n\n");
        }

        @Override
        void ping() {
            write(": ping\n\n");
        }

        @Override
        void close() {
            done.countDown();
        }
    }

    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final Supplier<Map<String, Object>> hello;
    private final Supplier<Map<String, Object>> state;
    private final Supplier<List<Map<String, Object>>> speakers;
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    Hub(Supplier<Map<String, Object>> hello, Supplier<Map<String, Object>> state,
            Supplier<List<Map<String, Object>>> speakers) {
        this.hello = hello;
        this.state = state;
        this.speakers = speakers;
        heartbeat.scheduleAtFixedRate(() -> clients.forEach(Client::ping), 15, 15, TimeUnit.SECONDS);
    }

    void register(Client c) {
        clients.add(c);
        Log.info("Device connected: " + c.name + " (" + c.kind + ")");
        c.send("hello", Json.write(hello.get()));
        c.send("state", Json.write(state.get()));
        c.send("speakers", Json.write(speakers.get()));
        broadcast("devices", devices());
    }

    void unregister(Client c) {
        if (clients.remove(c)) {
            Log.info("Device disconnected: " + c.name);
            broadcast("devices", devices());
        }
    }

    /** Serves one event stream until the device goes away (blocks the calling thread). */
    void serve(SseClient c) throws InterruptedException {
        register(c);
        c.done.await();
        unregister(c);
    }

    void broadcast(String event, Object data) {
        String json = Json.write(data);
        for (Client c : clients) {
            if (!c.send(event, json) && !(c instanceof SseClient)) unregister(c);
        }
    }

    /** Only to the app's own page (e.g. "Allow this device?"). */
    void broadcastLocal(String event, Object data) {
        String json = Json.write(data);
        for (Client c : clients) if (c.local && "app".equals(c.kind)) c.send(event, json);
    }

    /** Disconnects every device that isn't this phone's own page (after access was taken away). */
    void dropRemote() {
        for (Client c : clients) if (!c.local) c.close();
    }

    List<Map<String, Object>> devices() {
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Client c : clients) {
            byId.putIfAbsent(c.deviceId, Json.obj("id", c.deviceId, "name", c.name, "kind", c.kind, "since", c.since));
        }
        return new ArrayList<>(byId.values());
    }
}
