package orchard;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Apple's artwork as the Orchard UI shows it, kept in the app's cache folder: a picture seen once shows at once
 * afterwards, even offline. Android port of the desktop ArtCache (same rules, same {@code /api/img} and
 * {@code /api/img/warm} answers): only https images on Apple's image CDN ({@code *.mzstatic.com}), at most
 * {@link #LIMIT_MB} MB, least recently viewed pictures go first. Android may also clear this folder itself when
 * storage runs low; pictures are then simply downloaded again.
 */
final class ArtCache {

    record Hit(byte[] bytes, String contentType) {}

    static final long LIMIT_MB = 300;
    private static final int MAX_IMAGE = 20 << 20;
    private static final long TOUCH_EVERY_MS = 60 * 60_000L;
    private static final int WARM_WORKERS = 3;

    private final File dir;
    private final long limit = LIMIT_MB << 20;
    private final ExecutorService io = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "art-cache");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, CompletableFuture<Hit>> loading = new ConcurrentHashMap<>();
    private final AtomicLong total = new AtomicLong();
    private final AtomicBoolean trimming = new AtomicBoolean();
    private final LinkedBlockingQueue<String> warmQueue = new LinkedBlockingQueue<>();
    private final Set<String> warmWaiting = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean warmStarted = new AtomicBoolean();

    ArtCache(File cacheDir) {
        dir = new File(cacheDir, "artwork");
        io.execute(() -> {
            long sum = 0;
            for (FileInfo f : files()) sum += f.size();
            total.addAndGet(sum);
            trimIfNeeded();
        });
    }

    /** Whether {@code url} is Apple artwork this cache may fetch. */
    static boolean allowed(String url) {
        if (url == null || url.length() > 2048) return false;
        try {
            URI u = new URI(url);
            String host = u.getHost();
            return "https".equals(u.getScheme()) && u.getRawUserInfo() == null && u.getPort() == -1 && host != null
                    && host.toLowerCase(Locale.ROOT).endsWith(".mzstatic.com");
        } catch (Exception e) {
            return false;
        }
    }

    private File fileFor(String url) {
        String key = sha256(url);
        return new File(new File(dir, key.substring(0, 2)), key);
    }

    /** The picture, from disk or downloaded now (blocks; never call on the main thread). */
    Hit get(String url) {
        if (!allowed(url)) throw new WebServer.HttpError(400, "Not an Apple artwork address");
        File file = fileFor(url);
        String key = file.getName();
        Hit hit = read(file);
        if (hit != null) return hit;
        CompletableFuture<Hit> f = loading.computeIfAbsent(key,
                k -> CompletableFuture.supplyAsync(() -> download(url, file), io));
        try {
            return f.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof WebServer.HttpError he) throw he;
            throw new WebServer.HttpError(502, "Could not load the picture: " + e.getCause());
        } finally {
            loading.remove(key, f);
        }
    }

    private Hit read(File file) {
        try {
            if (!file.isFile()) return null;
            byte[] bytes = Files.readAllBytes(file.toPath());
            String type = imageType(bytes);
            if (type == null) return null; // damaged: fetch again
            long now = System.currentTimeMillis();
            if (now - file.lastModified() > TOUCH_EVERY_MS) file.setLastModified(now);
            return new Hit(bytes, type);
        } catch (IOException e) {
            return null;
        }
    }

    private Hit download(String url, File file) {
        byte[] bytes;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10_000);
            c.setReadTimeout(60_000);
            int status = c.getResponseCode();
            if (status != 200) {
                throw new WebServer.HttpError(status == 404 ? 404 : 502, "Apple's image server answered " + status);
            }
            try (InputStream in = c.getInputStream()) {
                bytes = readLimited(in);
            }
        } catch (IOException e) {
            throw new WebServer.HttpError(502, "Could not reach Apple's image server: " + e.getMessage());
        } finally {
            if (c != null) c.disconnect();
        }
        String type = imageType(bytes);
        if (type == null) throw new WebServer.HttpError(502, "Not a picture");
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("can't create " + parent);
            }
            File tmp = File.createTempFile("dl-", ".tmp", parent);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
            }
            long before = file.isFile() ? file.length() : 0;
            if (!tmp.renameTo(file)) {
                tmp.delete();
                throw new IOException("rename failed");
            }
            total.addAndGet(bytes.length - before);
            trimIfNeeded();
        } catch (IOException e) {
            Log.debug("Could not keep a picture in the artwork cache: " + e.getMessage()); // still show it
        }
        return new Hit(bytes, type);
    }

    private static byte[] readLimited(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
            if (out.size() > MAX_IMAGE) throw new WebServer.HttpError(502, "Picture too large");
        }
        return out.toByteArray();
    }

    /** Queues pictures to download in the background (see the desktop ArtCache.warm). */
    Map<String, Object> warm(List<String> urls) {
        boolean full = warmFull();
        int queued = 0;
        if (!full && urls != null) {
            for (String url : urls) {
                if (!allowed(url) || fileFor(url).isFile() || !warmWaiting.add(url)) continue;
                warmQueue.add(url);
                queued++;
            }
        }
        if (queued > 0 && warmStarted.compareAndSet(false, true)) {
            for (int i = 0; i < WARM_WORKERS; i++) io.execute(this::warmWorker);
        }
        return Json.obj("queued", queued, "pending", warmWaiting.size(), "full", full,
                "usedMB", total.get() >> 20, "limitMB", limit >> 20);
    }

    private boolean warmFull() {
        return total.get() > limit / 100 * 85;
    }

    private void warmWorker() {
        while (true) {
            String url;
            try {
                url = warmQueue.take();
            } catch (InterruptedException e) {
                return;
            }
            try {
                if (warmFull()) {
                    warmQueue.clear();
                    warmWaiting.clear();
                    continue;
                }
                if (!fileFor(url).isFile()) get(url);
            } catch (RuntimeException e) {
                Log.debug("Warm-up: could not load " + url + ": " + e.getMessage());
            } finally {
                warmWaiting.remove(url);
            }
        }
    }

    private void trimIfNeeded() {
        if (total.get() <= limit || !trimming.compareAndSet(false, true)) return;
        io.execute(() -> {
            try {
                List<FileInfo> all = files();
                all.sort((a, b) -> Long.compare(a.modified(), b.modified()));
                long used = 0;
                for (FileInfo f : all) used += f.size();
                long target = limit / 10 * 9;
                for (FileInfo f : all) {
                    if (used <= target) break;
                    if (f.file().delete()) used -= f.size();
                }
                total.set(used);
            } finally {
                trimming.set(false);
            }
        });
    }

    private record FileInfo(File file, long size, long modified) {}

    private List<FileInfo> files() {
        List<FileInfo> out = new ArrayList<>();
        File[] subdirs = dir.listFiles(File::isDirectory);
        if (subdirs == null) return out;
        for (File sub : subdirs) {
            File[] list = sub.listFiles(File::isFile);
            if (list == null) continue;
            for (File f : list) {
                if (f.getName().endsWith(".tmp")) { // left over from a crash mid-download
                    f.delete();
                    continue;
                }
                out.add(new FileInfo(f, f.length(), f.lastModified()));
            }
        }
        return out;
    }

    /** The picture's type from its first bytes, or null if it isn't a JPEG, PNG, WebP or GIF. */
    static String imageType(byte[] b) {
        if (b.length > 3 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8) return "image/jpeg";
        if (b.length > 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        if (b.length > 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return "image/gif";
        return null;
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte x : d) sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
