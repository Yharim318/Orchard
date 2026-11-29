package orchard;

import orchard.app.BuildConfig;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import androidx.core.content.ContextCompat;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Updates of the Android app from the project's GitHub releases (the {@code orchard.apk} asset), in the desktop
 * Updater's shape so Settings > Updates works unchanged.
 *
 * <p>Release builds (made by the release workflow) check a few times a day and download a new version by
 * themselves; local builds only when "Check now" is pressed. A download is checked (size and SHA-256 from GitHub,
 * then: this app, a newer version, signed with the same key) and then waits: installing an app always asks you
 * on Android (and replaces the running app), so it happens when you tap the update button. The Apple Music sign-in
 * is kept: an update signed with the same key keeps the app's data.
 */
final class Updater {

    static final String REPO = "Yharim318/Orchard";
    private static final String ASSET = "orchard.apk";
    private static final long CHECK_EVERY_MS = 6 * 3600_000L;
    private static final String ACTION_STATUS = "orchard.app.UPDATE_STATUS";

    private final Context context;
    private final ExecutorService worker;
    private final BooleanSupplier playing;
    private final SharedPreferences prefs;
    private final boolean devBuild = !BuildConfig.RELEASE_BUILD;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "updater");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean enabled;
    private volatile String status = "idle";
    private volatile String message = "";
    private volatile String latest;
    private volatile String ready;
    private volatile File readyFile;
    private volatile long checkedAt;

    Updater(Context context, ExecutorService worker, BooleanSupplier playing) {
        this.context = context;
        this.worker = worker;
        this.playing = playing;
        this.prefs = context.getSharedPreferences("orchard", Context.MODE_PRIVATE);
        this.enabled = prefs.getBoolean("auto-update", true);
    }

    void start() {
        cleanOldDownloads();
        if (devBuild) Log.info("Local build: it doesn't update itself; Settings > Updates > Check now installs the latest release.");
        // Right away at startup (on the updater thread, so the app isn't held up). If that check fails (say, no
        // network yet), checkedAt stays 0 and the 10-minute tick below tries again.
        timer.execute(() -> {
            if (active()) check();
        });
        timer.scheduleWithFixedDelay(() -> {
            if (active() && System.currentTimeMillis() - checkedAt >= CHECK_EVERY_MS) check();
        }, 10, 10, TimeUnit.MINUTES);
    }

    private boolean active() {
        return enabled && !devBuild;
    }

    // ------------------------------------------------------------------ what the app sees

    synchronized Map<String, Object> status() {
        return Json.obj("supported", true, "enabled", enabled, "blocked", false, "dev", devBuild,
                "current", BuildConfig.VERSION_NAME, "latest", latest, "ready", ready,
                "status", !active() && "idle".equals(status) ? "off" : status, "message", message,
                "checkedAt", checkedAt == 0 ? null : checkedAt, "repo", REPO);
    }

    Map<String, Object> setEnabled(boolean on) {
        enabled = on;
        prefs.edit().putBoolean("auto-update", on).apply();
        if (active() && ready == null) timer.execute(this::check);
        return status();
    }

    Map<String, Object> checkNow() {
        timer.execute(this::check);
        synchronized (this) {
            if (!"downloading".equals(status) && ready == null) setStatus("checking", "Checking for updates…");
        }
        return status();
    }

    /** "Restart to update": hands the downloaded APK to Android's installer, which asks you to confirm. */
    Map<String, Object> installNow() {
        File f = readyFile;
        if (ready == null || f == null || !f.isFile()) throw new WebServer.HttpError(409, "No update is waiting.");
        if (!context.getPackageManager().canRequestPackageInstalls()) {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            setStatus("ready", "Allow Orchard to install apps (the switch that just opened), then tap the update button again.");
            return status();
        }
        worker.execute(() -> install(f));
        setStatus("ready", "Installing Orchard " + ready + "… Confirm when Android asks.");
        return status();
    }

    private synchronized void setStatus(String s, String msg) {
        status = s;
        message = msg == null ? "" : msg;
    }

    // ------------------------------------------------------------------ checking and downloading

    private void check() {
        if (ready != null && readyFile != null && readyFile.isFile()) {
            setStatus("ready", "Orchard " + ready + " is downloaded. Tap the update button to install it.");
            return;
        }
        setStatus("checking", "Checking for updates…");
        try {
            Map<String, Object> rel = latestRelease();
            checkedAt = System.currentTimeMillis();
            if (rel == null) {
                setStatus("current", "No releases have been published yet.");
                return;
            }
            String tag = Json.str(rel, "tag_name");
            String version = tag == null ? null : tag.replaceFirst("^[vV]", "");
            latest = version;
            if (version == null || compare(version, BuildConfig.VERSION_NAME) <= 0) {
                setStatus("current", "Orchard is up to date.");
                return;
            }
            Map<String, Object> asset = null;
            for (Object o : Json.list(rel.get("assets"))) {
                Map<String, Object> a = Json.map(o);
                if (a != null && ASSET.equalsIgnoreCase(Json.str(a, "name"))) asset = a;
            }
            if (asset == null) {
                setStatus("current", "Orchard " + version + " is out, but its release has no " + ASSET + " yet.");
                return;
            }
            download(version, asset);
        } catch (Exception e) {
            String why = e.getMessage() != null ? e.getMessage() : e.toString();
            setStatus("error", "Couldn't update: " + why);
            Log.warn("Update failed: " + why);
        }
    }

    private Map<String, Object> latestRelease() throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("https://api.github.com/repos/" + REPO + "/releases/latest").openConnection();
        try {
            c.setConnectTimeout(15_000);
            c.setReadTimeout(30_000);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            c.setRequestProperty("User-Agent", "Orchard-updater");
            int s = c.getResponseCode();
            if (s == 404) return null;
            if (s == 403 || s == 429) throw new IOException("GitHub is rate-limiting update checks; trying again later");
            if (s != 200) throw new IOException("GitHub answered HTTP " + s);
            return Json.parseObject(AccountLink.readAll(c.getInputStream()));
        } finally {
            c.disconnect();
        }
    }

    private void download(String version, Map<String, Object> asset) throws Exception {
        String url = Json.str(asset, "browser_download_url");
        if (url == null || !url.startsWith("https://")) throw new IOException("the release has no download link");
        setStatus("downloading", "Downloading Orchard " + version + "…");
        Log.info("Downloading Orchard " + version + " from " + url);
        File dir = new File(context.getCacheDir(), "updates");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("can't create " + dir);
        File file = new File(dir, "orchard-" + version.replaceAll("[^0-9A-Za-z.-]", "") + ".apk");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(15_000);
            c.setReadTimeout(60_000);
            c.setInstanceFollowRedirects(true); // release files redirect to GitHub's file host (https to https)
            c.setRequestProperty("Accept", "application/octet-stream");
            c.setRequestProperty("User-Agent", "Orchard-updater");
            if (c.getResponseCode() != 200) throw new IOException("download failed (HTTP " + c.getResponseCode() + ")");
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(file)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
        } finally {
            c.disconnect();
        }
        try {
            verify(file, asset);
        } catch (Exception e) {
            file.delete();
            throw e;
        }
        readyFile = file;
        ready = version;
        setStatus("ready", "Orchard " + version + " is downloaded. Tap the update button to install it.");
        Log.info("Orchard " + version + " downloaded; waiting to be installed.");
    }

    /** Size and SHA-256 as GitHub reports them; then this app, newer, same signing key (else Android would refuse). */
    private void verify(File file, Map<String, Object> asset) throws Exception {
        Object size = asset.get("size");
        if (size instanceof Number n && n.longValue() != file.length()) {
            throw new IOException("the download is incomplete (" + file.length() + " of " + n + " bytes)");
        }
        String digest = Json.str(asset, "digest");
        if (digest != null && digest.startsWith("sha256:")) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(file)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : md.digest()) hex.append(String.format("%02x", b & 0xff));
            if (!hex.toString().equalsIgnoreCase(digest.substring(7))) throw new IOException("the download is damaged (checksum mismatch)");
        }
        PackageManager pm = context.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo apk = pm.getPackageArchiveInfo(file.getPath(), flags);
        PackageInfo self = pm.getPackageInfo(context.getPackageName(), flags);
        if (apk == null || !context.getPackageName().equals(apk.packageName)) throw new IOException("the download isn't the Orchard app");
        if (versionCode(apk) <= versionCode(self)) throw new IOException("the download isn't newer than this version");
        if (!Arrays.equals(signatures(apk), signatures(self))) {
            throw new IOException("the release is signed with a different key than this app, so Android can't install it "
                    + "over this one (this app was probably built on your computer; see docs/8-android.md)");
        }
    }

    @SuppressWarnings("deprecation")
    private static long versionCode(PackageInfo p) {
        return Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
    }

    @SuppressWarnings("deprecation")
    private static Signature[] signatures(PackageInfo p) {
        if (Build.VERSION.SDK_INT >= 28 && p.signingInfo != null) {
            return p.signingInfo.hasMultipleSigners() ? p.signingInfo.getApkContentsSigners() : p.signingInfo.getSigningCertificateHistory();
        }
        return p.signatures;
    }

    // ------------------------------------------------------------------ installing

    private void install(File apk) {
        try {
            PackageInstaller installer = context.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(context.getPackageName());
            // Always let Android ask before installing: silent self-updates are what Play Protect flags as a dropper.
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
            int id = installer.createSession(params);
            try (PackageInstaller.Session session = installer.openSession(id)) {
                try (InputStream in = new FileInputStream(apk); OutputStream out = session.openWrite("orchard.apk", 0, apk.length())) {
                    byte[] buf = new byte[1 << 16];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    session.fsync(out);
                }
                listenForResult();
                Intent result = new Intent(ACTION_STATUS).setPackage(context.getPackageName());
                PendingIntent pi = PendingIntent.getBroadcast(context, id, result,
                        PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));
                session.commit(pi.getIntentSender());
            }
        } catch (Exception e) {
            setStatus("error", "Couldn't install the update: " + e.getMessage());
            Log.warn("Install failed: " + e);
        }
    }

    private boolean listening;

    private synchronized void listenForResult() {
        if (listening) return;
        listening = true;
        ContextCompat.registerReceiver(context, new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                int s = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (s == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirm != null) c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } else if (s == PackageInstaller.STATUS_SUCCESS) {
                    setStatus("current", "Updated."); // (Android restarts the app into the new version)
                } else {
                    String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    setStatus("ready", "The update wasn't installed" + (msg == null ? "." : ": " + msg + "."));
                    Log.warn("Update not installed: " + s + " " + msg);
                }
            }
        }, new IntentFilter(ACTION_STATUS), ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    private void cleanOldDownloads() {
        File[] old = new File(context.getCacheDir(), "updates").listFiles();
        if (old != null) for (File f : old) f.delete();
    }

    static int compare(String a, String b) {
        String[] x = a.split("[.]"), y = b.split("[.]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int c = Long.compare(num(x, i), num(y, i));
            if (c != 0) return c;
        }
        return 0;
    }

    private static long num(String[] parts, int i) {
        if (i >= parts.length) return 0;
        String digits = parts[i].replaceFirst("^(\\d*).*$", "$1");
        return digits.isEmpty() ? 0 : Long.parseLong(digits);
    }
}
