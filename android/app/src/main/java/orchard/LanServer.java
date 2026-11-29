package orchard;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * A small HTTP/1.1 server for the network side of the phone: Orchard computers and browsers use it when the phone
 * is the speaker (the same API as the desktop's port 8787). One request per connection; event streams stay open.
 * Android has no built-in HTTP server, and this keeps the app free of dependencies.
 *
 * <p>Nothing here is trusted for coming from the phone itself: other apps can connect to it too. Access rules live
 * in {@link WebServer#lan}.
 */
final class LanServer {

    interface Handler {
        void handle(Exchange ex) throws Exception;
    }

    /** One request and its response. */
    static final class Exchange {
        final String method;
        final String path;
        final String rawQuery;
        final Map<String, String> headers; // lower-case names
        final byte[] body;
        final InetAddress remote;
        final Map<String, String> responseHeaders = new LinkedHashMap<>();
        private final OutputStream out;
        private boolean started;

        Exchange(String method, String path, String rawQuery, Map<String, String> headers, byte[] body,
                InetAddress remote, OutputStream out) {
            this.method = method;
            this.path = path;
            this.rawQuery = rawQuery;
            this.headers = headers;
            this.body = body;
            this.remote = remote;
            this.out = out;
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }

        boolean responded() {
            return started;
        }

        void send(int status, String contentType, byte[] data) throws IOException {
            if (started) return;
            started = true;
            boolean empty = data == null || data.length == 0 || status == 204 || status == 304;
            StringBuilder h = statusLine(status);
            if (contentType != null && !empty) h.append("Content-Type: ").append(contentType).append("\r\n");
            h.append("Content-Length: ").append(empty ? 0 : data.length).append("\r\n");
            headers(h);
            out.write(h.toString().getBytes(StandardCharsets.UTF_8));
            if (!empty && !"HEAD".equals(method)) out.write(data);
            out.flush();
        }

        /** Starts an open-ended response (event streams): the body is written until the client goes away. */
        OutputStream stream(int status, String contentType) throws IOException {
            started = true;
            StringBuilder h = statusLine(status);
            h.append("Content-Type: ").append(contentType).append("\r\n");
            headers(h);
            out.write(h.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            return out;
        }

        private StringBuilder statusLine(int status) {
            return new StringBuilder("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        }

        private void headers(StringBuilder h) {
            responseHeaders.forEach((k, v) -> h.append(k).append(": ").append(v).append("\r\n"));
            h.append("Connection: close\r\n\r\n");
        }
    }

    private static final int MAX_HEADER = 16 << 10;
    private static final int MAX_CONNECTIONS = 64;
    /** A request (headers and body) must arrive within this long: a client trickling bytes can't hold a slot. */
    private static final long REQUEST_DEADLINE_MS = 20_000;
    /** Bodies being received at once may take this much memory in total (they are read before any key is checked). */
    private static final int BODY_BUDGET = 24 << 20;

    private final Handler handler;
    private final int maxBody;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "lan-http");
        t.setDaemon(true);
        return t;
    });
    private final Semaphore slots = new Semaphore(MAX_CONNECTIONS);
    private final Semaphore bodyBudget = new Semaphore(BODY_BUDGET);
    private ServerSocket server;

    LanServer(Handler handler, int maxBody) {
        this.handler = handler;
        this.maxBody = maxBody;
    }

    /** Listens on the first free port from {@code port} (a few tries); returns it, or -1 if none was free. */
    int start(int port) {
        for (int p = port; p < port + 10; p++) {
            if (p == Discovery.PORT) continue;
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(p), 50);
                server = s;
                Thread t = new Thread(this::acceptLoop, "lan-http-accept");
                t.setDaemon(true);
                t.start();
                return p;
            } catch (BindException e) {
                Log.debug("Port " + p + " is taken");
            } catch (IOException e) {
                Log.warn("Can't listen on port " + p + ": " + e.getMessage());
            }
        }
        return -1;
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            Socket s;
            try {
                s = server.accept();
            } catch (IOException e) {
                if (server.isClosed()) return;
                continue;
            }
            // Only devices on a home/office network or a VPN like Tailscale: the server listens on every interface,
            // which on mobile data can include a public IPv6 address anyone on the internet could reach.
            if (!Net.isPrivate(s.getInetAddress())) {
                closeQuietly(s);
                continue;
            }
            if (!slots.tryAcquire()) {
                closeQuietly(s);
                continue;
            }
            pool.execute(() -> {
                try {
                    serve(s);
                } catch (Throwable t) {
                    // Nothing a client sends may take the app down (an uncaught Error here would end the process).
                    Log.warn("LAN request failed: " + t);
                } finally {
                    slots.release();
                    closeQuietly(s);
                }
            });
        }
    }

    private void serve(Socket s) {
        int permits = 0;
        try {
            s.setSoTimeout(15_000);
            long deadline = System.currentTimeMillis() + REQUEST_DEADLINE_MS;
            InputStream in = s.getInputStream();
            String head = readHead(in, deadline);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String[] first = lines[0].split(" ");
            if (first.length < 3) return;
            String method = first[0].toUpperCase(Locale.ROOT);
            String target = first[1];
            Map<String, String> headers = new LinkedHashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
            }
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            if (headers.containsKey("transfer-encoding")) { // browsers send fetch bodies with a length
                new Exchange(method, "/", null, headers, new byte[0], s.getInetAddress(), out)
                        .send(411, "text/plain", "Length required".getBytes(StandardCharsets.UTF_8));
                return;
            }
            int length = 0;
            try {
                length = Integer.parseInt(headers.getOrDefault("content-length", "0").trim());
            } catch (NumberFormatException ignored) {
                // treated as no body
            }
            if (length < 0 || length > maxBody) {
                new Exchange(method, "/", null, headers, new byte[0], s.getInetAddress(), out)
                        .send(413, "application/json", "{\"error\":\"Request too large\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (!bodyBudget.tryAcquire(length)) {
                new Exchange(method, "/", null, headers, new byte[0], s.getInetAddress(), out)
                        .send(503, "application/json", "{\"error\":\"Busy; try again in a moment.\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            permits = length;
            byte[] body = readN(in, length, deadline);
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            String query = q < 0 ? null : target.substring(q + 1);
            if (!path.startsWith("/")) return;
            s.setSoTimeout(0); // event streams stay open
            Exchange ex = new Exchange(method, path, query, headers, body, s.getInetAddress(), out);
            try {
                handler.handle(ex);
            } catch (Exception e) {
                Log.debug("LAN request failed " + path + ": " + e);
                if (!ex.responded()) {
                    ex.send(500, "application/json", ("{\"error\":" + Json.write(String.valueOf(e.getMessage())) + "}")
                            .getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (SocketTimeoutException e) {
            Log.debug("LAN client too slow");
        } catch (IOException e) {
            Log.debug("LAN client went away: " + e.getMessage());
        } finally {
            bodyBudget.release(permits);
        }
    }

    private static void checkDeadline(long deadline) throws SocketTimeoutException {
        if (System.currentTimeMillis() > deadline) throw new SocketTimeoutException("request took too long");
    }

    private static String readHead(InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        while (buf.size() < MAX_HEADER) {
            if ((buf.size() & 63) == 0) checkDeadline(deadline);
            int b = in.read();
            if (b < 0) return null;
            buf.write(b);
            matched = (b == '\r' && (matched == 0 || matched == 2)) || (b == '\n' && (matched == 1 || matched == 3)) ? matched + 1 : 0;
            if (matched == 4) return buf.toString(StandardCharsets.ISO_8859_1.name()).trim();
        }
        return null;
    }

    private static byte[] readN(InputStream in, int n, long deadline) throws IOException {
        byte[] out = new byte[n]; // (n is within the body budget taken for it)
        int off = 0;
        while (off < n) {
            checkDeadline(deadline);
            int r = in.read(out, off, Math.min(n - off, 64 << 10));
            if (r < 0) throw new IOException("body cut short");
            off += r;
        }
        return out;
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 409: return "Conflict";
            case 411: return "Length Required";
            case 413: return "Payload Too Large";
            case 429: return "Too Many Requests";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return status < 400 ? "OK" : "Error";
        }
    }
}
