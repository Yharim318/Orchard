package orchard;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.MutableContextWrapper;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The playback engine: Apple's own music.apple.com web player (MusicKit: sign-in, DRM, audio) in a WebView that
 * stays hidden behind the Orchard UI. Android's WebView ships Widevine, like desktop Chrome, so Apple's player
 * runs here as it does in the desktop app's "window mode": as a normal top-level page, so its cookies and
 * sign-in are first-party and nothing has to be unblocked.
 *
 * <p>The shared bridge (engine/engine.js) is injected at document start, after assets/android/engine-bridge.js,
 * which connects it to Java over a WebView message channel instead of DevTools.
 *
 * <p>The WebView is created with the application context (swapped for the activity's while one is showing it),
 * so music keeps playing when the Orchard screen is closed, as long as {@link PlaybackService} keeps the app alive.
 * All WebView calls happen on the main thread; the public methods here are called from worker threads.
 */
final class Engine {

    static final class EngineException extends RuntimeException {
        final int status;

        EngineException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** What the Orchard screen does when Apple's page should be shown or hidden. */
    interface Display {
        void showEngine(boolean show);
    }

    static final String ENGINE_URL = "https://music.apple.com/";
    private static final String ORIGIN = "https://music.apple.com";
    private static final long CALL_TIMEOUT_S = 30;
    /** Apple's page didn't report a working player this long after it started loading: load it again. */
    private static final long START_TIMEOUT_MS = 60_000;

    private final Context appContext;
    private final ExecutorService worker;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String script;
    private final Consumer<Map<String, Object>> onState;
    private final Map<String, Object> state = new LinkedHashMap<>();
    private final Map<Long, CompletableFuture<Object>> calls = new ConcurrentHashMap<>();
    private final AtomicLong callIds = new AtomicLong();
    /** Orchard's volume is the phone's media volume (Apple's player kept at 100%); null on fixed-volume devices. */
    private final SystemVolume systemVolume;
    private final AtomicBoolean pinningPageVolume = new AtomicBoolean();

    // main thread only
    private WebView view;
    private Activity host;
    private Display display;
    private Dialog popup;
    private boolean visible;
    private int startAttempt;
    private int loadErrors;
    private long loadGeneration;

    private volatile boolean signInRequested;

    Engine(Context appContext, ExecutorService worker, String script, Consumer<Map<String, Object>> onState) {
        this.appContext = appContext;
        this.worker = worker;
        this.script = script;
        this.onState = onState;
        state.put("ready", false);
        state.put("authorized", false);
        state.put("message", "Starting Apple Music…");
        systemVolume = SystemVolume.create(appContext, main, v -> worker.execute(() -> mergeState(Json.obj())));
        if (systemVolume != null) state.put("volume", systemVolume.get());
    }

    /** True if this WebView can run the engine (it needs message channels and document-start scripts). */
    static boolean supported() {
        return WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT);
    }

    // ------------------------------------------------------------------ the WebView (main thread)

    /** Puts Apple's page into {@code container} of {@code activity} (behind the UI), creating it on first use. */
    void attach(Activity activity, ViewGroup container, Display d) {
        host = activity;
        display = d;
        if (view == null) create();
        ((MutableContextWrapper) view.getContext()).setBaseContext(activity);
        if (view.getParent() != container) {
            if (view.getParent() instanceof ViewGroup old) old.removeView(view);
            container.addView(view, 0, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        setVisible(visible);
    }

    /** The activity is going away; the page (and the music) stays, on the application context. */
    void detach(Activity activity) {
        if (host != activity) return;
        dismissPopup();
        host = null;
        display = null;
        if (view == null) return;
        if (view.getParent() instanceof ViewGroup parent) parent.removeView(view);
        ((MutableContextWrapper) view.getContext()).setBaseContext(appContext);
    }

    boolean isVisible() {
        return visible;
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void create() {
        WebView w = new WebView(new MutableContextWrapper(appContext));
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false); // Orchard starts songs from its own UI, not Apple's page
        s.setSupportMultipleWindows(true);            // Apple's sign-in may open a window
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setUserAgentString(desktopUserAgent(s.getUserAgentString()));
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(w, true); // Apple's sign-in runs in frames from other apple.com hosts
        w.setBackgroundColor(0xFF0C0B0D);
        w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false); // keeps playing in the background

        // Messages only from Apple's top frame: nothing else in the page (ads, other frames) can talk to Java.
        WebViewCompat.addWebMessageListener(w, "orchardBridge", Collections.singleton(ORIGIN),
                (v, message, origin, isMainFrame, reply) -> {
                    String data = message.getData();
                    if (isMainFrame && data != null) worker.execute(() -> handleEmit(data));
                });
        WebViewCompat.addDocumentStartJavaScript(w, script, Collections.singleton(ORIGIN));
        w.setWebViewClient(new EngineClient());
        w.setWebChromeClient(new EngineChrome());
        view = w;
        load();
    }

    private void load() {
        long generation = ++loadGeneration;
        mergeState(Json.obj("ready", false, "message", startAttempt == 0 ? "Starting Apple Music…" : "Reloading Apple Music…"));
        view.loadUrl(ENGINE_URL);
        Log.info("Loading Apple Music (attempt " + (startAttempt + 1) + ")");
        // Apple's player never came up (a changed site, a page that stalled): load it again, waiting longer each time.
        long wait = Math.min(START_TIMEOUT_MS << Math.min(startAttempt, 3), 5 * 60_000L);
        main.postDelayed(() -> {
            if (generation == loadGeneration && view != null && !isReady()) {
                Log.warn("Apple Music did not start within " + wait / 1000 + " s; reloading it.");
                startAttempt++;
                mergeState(Json.obj("message", "Apple Music is taking long to start. Trying again…"));
                load();
            }
        }, wait);
    }

    /** Re-creates the page after its renderer died (out of memory, crash). */
    private void recreate() {
        WebView old = view;
        view = null;
        failAllCalls("Apple Music stopped; it's restarting");
        mergeState(Json.obj("ready", false, "message", "Apple Music stopped; restarting it…"));
        ViewGroup parent = old != null && old.getParent() instanceof ViewGroup p ? p : null;
        if (old != null) {
            if (parent != null) parent.removeView(old);
            old.destroy();
        }
        main.postDelayed(() -> {
            if (view != null) return;
            create();
            if (host != null && parent != null) attach(host, parent, display);
        }, 1000);
    }

    /**
     * Shows Apple's page (sign-in) or hides it. The page always stays where it is, underneath the UI: the screen
     * hides the UI to reveal it (moving or detaching the WebView could interrupt the music).
     */
    private void setVisible(boolean show) {
        visible = show;
        if (view == null) return;
        view.evaluateJavascript("window.__orchardIdle && window.__orchardIdle(" + !show + ")", null);
        // Hidden: moved out of the screen instead of left underneath the UI. Android then skips drawing it, so
        // only one full-screen WebView is composited per frame (smoother animations), while Chromium still counts
        // the page as visible (View.VISIBLE, attached): no timer throttling, the player keeps reacting at once.
        view.setTranslationX(show ? 0 : -100_000f);
        Display d = display;
        if (d != null) d.showEngine(show);
        if (show) view.requestFocus();
    }

    private final class EngineClient extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
            Uri url = request.getUrl();
            if (appleHost(url)) return false;
            // Links out of Apple's player (app-store links, "open in the app" intents…): never inside the engine.
            Log.debug("Engine: blocked navigation to " + url.getScheme() + "://" + url.getHost());
            if (request.isForMainFrame() && request.hasGesture() && "https".equals(url.getScheme())) {
                Core.get().openExternal(url);
            }
            return true;
        }

        @Override
        public void onPageFinished(WebView v, String url) {
            // The page's idle switch starts off; make it match whether the page is shown right now.
            v.evaluateJavascript("window.__orchardIdle && window.__orchardIdle(" + !visible + ")", null);
            CookieManager.getInstance().flush(); // keep the sign-in even if the app is killed soon after
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest request, WebResourceError error) {
            if (!request.isForMainFrame()) return;
            String why = String.valueOf(error.getDescription());
            Log.warn("Apple Music failed to load: " + why);
            mergeState(Json.obj("ready", false, "message", "Can't reach Apple Music (" + why + "). Retrying…"));
            // Keeps trying (offline, say), every 5 s at first, then at most once a minute to spare the battery.
            long delay = Math.min(5000L << Math.min(loadErrors++, 4), 60_000L);
            long generation = loadGeneration;
            main.postDelayed(() -> {
                if (view != null && generation == loadGeneration) load();
            }, delay);
        }

        @Override
        public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
            Log.warn("Apple Music's page crashed (" + (detail.didCrash() ? "crash" : "killed for memory") + "); restarting it.");
            if (v == view) recreate();
            else v.destroy();
            return true; // handled: don't take the whole app down
        }
    }

    private final class EngineChrome extends WebChromeClient {
        @Override
        public void onPermissionRequest(PermissionRequest request) {
            // Apple's player needs Widevine ("protected media") to decrypt songs; nothing else is granted.
            boolean apple = appleHost(request.getOrigin());
            boolean drm = Arrays.asList(request.getResources()).contains(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID);
            if (apple && drm) request.grant(new String[] {PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID});
            else request.deny();
        }

        @Override
        public boolean onCreateWindow(WebView v, boolean isDialog, boolean isUserGesture, Message resultMsg) {
            return openPopup(resultMsg);
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            String text = m.message();
            if (text != null && text.startsWith("[orchard]")) Log.info("engine: " + text.substring(9).trim());
            return true;
        }
    }

    /** A window Apple's page opens (its sign-in may use one): shown as a full-screen dialog over Orchard. */
    @SuppressLint("SetJavaScriptEnabled")
    private boolean openPopup(Message resultMsg) {
        Activity a = host;
        if (a == null || a.isFinishing()) return false;
        dismissPopup();
        WebView child = new WebView(a);
        WebSettings s = child.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setUserAgentString(view.getSettings().getUserAgentString());
        CookieManager.getInstance().setAcceptThirdPartyCookies(child, true);
        Dialog d = new Dialog(a, android.R.style.Theme_Material_NoActionBar);
        // The window has no address bar, so it may only ever show Apple's own pages (its sign-in): a script on Apple's
        // page can't use it to show some other site's look-alike "Apple ID" form full-screen.
        child.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                if (!"https".equals(request.getUrl().getScheme())) return true; // no app intents from the sign-in window
                return request.isForMainFrame() && !appleHost(request.getUrl());
            }

            @Override
            public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
                Uri u = url == null ? null : Uri.parse(url);
                if (u != null && !"about".equals(u.getScheme()) && !appleHost(u)) {
                    Log.warn("Closed a window Apple's page opened for " + u.getHost() + " (only Apple's own pages may open).");
                    v.stopLoading();
                    if (popup == d) dismissPopup();
                }
            }
        });
        child.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onCloseWindow(WebView w) {
                if (popup == d) dismissPopup();
            }
        });
        d.setContentView(child);
        Window win = d.getWindow();
        if (win != null) win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        d.setOnDismissListener(x -> {
            if (popup == d) popup = null;
            child.destroy();
        });
        popup = d;
        d.show();
        ((WebView.WebViewTransport) resultMsg.obj).setWebView(child);
        resultMsg.sendToTarget();
        return true;
    }

    private void dismissPopup() {
        Dialog d = popup;
        popup = null;
        if (d != null && d.isShowing()) d.dismiss();
    }

    // ------------------------------------------------------------------ public operations (any thread)

    synchronized Map<String, Object> snapshot() {
        return new LinkedHashMap<>(state);
    }

    boolean isReady() {
        return Boolean.TRUE.equals(snapshot().get("ready"));
    }

    boolean isAuthorized() {
        return Boolean.TRUE.equals(snapshot().get("authorized"));
    }

    /** Runs a player command (play, pause, seek…) and returns the resulting state. */
    Map<String, Object> command(Map<String, Object> cmd) {
        if (systemVolume != null && "volume".equals(Json.str(cmd, "type"))) {
            if (!(cmd.get("value") instanceof Number n)) throw new EngineException(400, "volume needs a value");
            systemVolume.set(n.doubleValue());
            mergeState(Json.obj());
            return snapshot();
        }
        requireReady();
        Map<String, Object> s = Json.map(invoke("cmd", cmd));
        if (s != null) mergeState(s);
        return snapshot();
    }

    /** Calls the Apple Music API from inside Apple's page (so Apple's own tokens and headers apply). */
    Map<String, Object> api(String method, String path, Object body) {
        requireReady();
        Map<String, Object> r = Json.map(invoke("api", method, path, body));
        if (r == null) throw new EngineException(502, "Empty response from Apple Music");
        return r;
    }

    /** A page of the queue ({@code rev, position, total, start, items}); the state only carries a window of it. */
    Map<String, Object> queueItems(int start, int count) {
        requireReady();
        Map<String, Object> r = Json.map(invoke("queueItems", start, count));
        if (r == null) throw new EngineException(500, "Could not read the queue");
        return r;
    }

    /** The queue as catalog ids plus position, to hand playback to another Orchard speaker. */
    Map<String, Object> exportQueue() {
        requireReady();
        Map<String, Object> r = Json.map(invoke("exportQueue"));
        if (r == null) throw new EngineException(500, "Could not read the queue");
        return r;
    }

    /** Shows Apple's page over the Orchard UI so the user can sign in there; it hides again once signed in. */
    void signIn() {
        signInRequested = true;
        showEngine(true);
    }

    void signOut() {
        requireReady();
        invoke("unauthorize");
    }

    /** Shows or hides Apple's page (null = toggle). */
    void showEngine(Boolean show) {
        main.post(() -> {
            if (view == null) return;
            boolean target = show == null ? !visible : show;
            if (!target) signInRequested = false;
            setVisible(target);
        });
    }

    // ------------------------------------------------------------------ messages from the page

    private void handleEmit(String payload) {
        Map<String, Object> msg;
        try {
            msg = Json.parseObject(payload);
        } catch (RuntimeException e) {
            Log.warn("Bad engine message: " + e.getMessage());
            return;
        }
        switch (String.valueOf(Json.str(msg, "type"))) {
            case "reply" -> {
                Object id = msg.get("id");
                CompletableFuture<Object> f = id instanceof Number n ? calls.remove(n.longValue()) : null;
                if (f == null) return;
                if (Json.bool(msg, "ok")) f.complete(msg.get("value"));
                else f.completeExceptionally(new EngineException(500, cleanError(Json.str(msg, "error"))));
            }
            case "state" -> {
                Map<String, Object> s = Json.map(msg.get("state"));
                if (s == null) return;
                boolean wasAuthorized = isAuthorized();
                if (Boolean.TRUE.equals(s.get("ready"))) {
                    main.post(() -> {
                        startAttempt = 0;
                        loadErrors = 0;
                    });
                }
                if (systemVolume != null && s.get("volume") instanceof Number v && v.doubleValue() != 1) pinPageVolume();
                mergeState(s);
                if (Boolean.TRUE.equals(s.get("authorized")) && !wasAuthorized) {
                    Log.info("Signed in to Apple Music.");
                    main.post(() -> CookieManager.getInstance().flush());
                    if (signInRequested) {
                        signInRequested = false;
                        showEngine(false);
                    }
                }
            }
            case "bye" -> {
                mergeState(Json.obj("ready", false, "message", "Reloading Apple Music…"));
                failAllCalls("Apple Music is reloading");
            }
            case "ui" -> showEngine(null); // Ctrl+Shift+A on a keyboard while Apple's page has focus
            case "boot" -> Log.debug("Engine script running on " + Json.str(msg, "url"));
            default -> { }
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Apple's player is kept at 100%: the phone's volume is Orchard's volume. Apple's page remembers its own volume
     * (from before this, or set on Apple's page during sign-in), so it's put back whenever it reports otherwise.
     */
    private void pinPageVolume() {
        if (!pinningPageVolume.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                invoke("cmd", Json.obj("type", "volume", "value", 1));
            } catch (RuntimeException e) {
                Log.debug("Could not set Apple's player to full volume: " + e.getMessage());
            } finally {
                pinningPageVolume.set(false);
            }
        });
    }

    private void requireReady() {
        if (!isReady()) throw new EngineException(503, "Apple Music is still loading");
    }

    private Object invoke(String fn, Object... args) {
        long id = callIds.incrementAndGet();
        CompletableFuture<Object> f = new CompletableFuture<>();
        calls.put(id, f);
        String js = "window.__orchardCall ? window.__orchardCall(" + id + "," + Json.write(fn) + ","
                + Json.write(Arrays.asList(args)) + ") : false";
        main.post(() -> {
            WebView w = view;
            if (w == null) {
                fail(id, 503, "Apple Music is not running");
                return;
            }
            w.evaluateJavascript(js, started -> {
                if (!"true".equals(started)) fail(id, 503, "Apple Music is still loading");
            });
        });
        try {
            Object value = f.get(CALL_TIMEOUT_S, TimeUnit.SECONDS);
            return value instanceof String s ? Json.parse(s) : value;
        } catch (TimeoutException e) {
            throw new EngineException(504, "Apple Music didn't answer in time");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof EngineException ee) throw ee;
            throw new EngineException(500, String.valueOf(e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException(503, "Interrupted");
        } finally {
            calls.remove(id);
        }
    }

    private void fail(long id, int status, String message) {
        CompletableFuture<Object> f = calls.remove(id);
        if (f != null) f.completeExceptionally(new EngineException(status, message));
    }

    private void failAllCalls(String message) {
        for (Long id : calls.keySet()) fail(id, 503, message);
    }

    private static String cleanError(String message) {
        if (message == null || message.isEmpty()) return "Unknown error";
        String first = message.split("\n", 2)[0];
        return first.replaceFirst("^(Uncaught )?(Error: )?", "");
    }

    private void mergeState(Map<String, Object> partial) {
        Map<String, Object> copy;
        synchronized (this) {
            state.putAll(partial);
            if (systemVolume != null) state.put("volume", systemVolume.get()); // not Apple's, which stays at 100%
            if (Boolean.TRUE.equals(partial.get("ready"))) state.remove("message");
            copy = new LinkedHashMap<>(state);
        }
        onState.accept(copy);
    }

    /** apple.com and its subdomains (music, idmsa, authorize…), over https. */
    private static boolean appleHost(Uri url) {
        if (url == null || !"https".equals(url.getScheme()) || url.getHost() == null) return false;
        String h = url.getHost().toLowerCase(Locale.ROOT);
        return h.equals("apple.com") || h.endsWith(".apple.com");
    }

    private static final Pattern CHROME_VERSION = Pattern.compile("Chrome/(\\d+)");

    /**
     * Apple's web player is made for desktop browsers, and Orchard's bridge for its desktop page. With the
     * WebView's own (mobile, "wv") user agent Apple may show its phone site or point to its Android app instead,
     * so the engine presents itself as desktop Chrome of the same version. DRM doesn't depend on this.
     */
    static String desktopUserAgent(String webViewUa) {
        Matcher m = CHROME_VERSION.matcher(webViewUa == null ? "" : webViewUa);
        String major = m.find() ? m.group(1) : "131";
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + major
                + ".0.0.0 Safari/537.36";
    }
}
