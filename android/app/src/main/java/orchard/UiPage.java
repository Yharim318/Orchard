package orchard;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Orchard UI: the shared web/ files, served from the app's assets at a private https origin
 * ({@value #ORIGIN}), so the page keeps the same storage (settings, cached library) from one start to the next.
 * assets/android/ui-bridge.js turns the page's {@code fetch('/api/…')} and {@code EventSource('/api/events')}
 * into messages to Java ({@link WebServer}, {@link Hub}); only this page's origin can send them.
 */
final class UiPage {

    static final String HOST = "appassets.androidplatform.net";
    static final String ORIGIN = "https://" + HOST;
    /** ?host=1: the UI behaves as the app on the speaker itself (artwork cache, "sign in here" texts…). */
    static final String START_URL = ORIGIN + "/assets/web/index.html?host=1";
    static final int FILE_REQUEST = 4101;

    private final Activity activity;
    private final Core core;
    private final Runnable onGone;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WebViewAssetLoader assets;
    private final Map<Long, Hub.Client> streams = new ConcurrentHashMap<>();
    private final WebView view;
    private ValueCallback<Uri[]> fileCallback;
    private volatile boolean destroyed;
    /** How to answer the current page (from its latest message); a reload brings a new one. */
    private volatile JavaScriptReplyProxy pageReply;

    @SuppressLint("SetJavaScriptEnabled")
    UiPage(Activity activity, Core core, Runnable onGone) {
        this.activity = activity;
        this.core = core;
        this.onGone = onGone;
        assets = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(activity))
                .build();
        view = new WebView(activity);
        WebSettings s = view.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setTextZoom(100); // the UI sizes its own text; the phone's font scale would break its layout
        // Smoothness: draw the page's tiles around the visible area ahead of time (scrolling and sliding panels
        // don't wait for them), and give the page's renderer foreground priority.
        s.setOffscreenPreRaster(true);
        view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        view.setBackgroundColor(0xFF0C0B0D);
        view.setOverScrollMode(WebView.OVER_SCROLL_NEVER);

        WebViewCompat.addWebMessageListener(view, "orchardHost", Collections.singleton(ORIGIN),
                (v, message, origin, isMainFrame, reply) -> {
                    String data = message.getData();
                    if (isMainFrame && data != null) onMessage(data, reply);
                });
        WebViewCompat.addDocumentStartJavaScript(view, core.asset("android/ui-bridge.js"), Collections.singleton(ORIGIN));
        view.setWebViewClient(new Client());
        view.setWebChromeClient(new Chrome());
    }

    WebView view() {
        return view;
    }

    void load() {
        view.loadUrl(START_URL);
    }

    /** Back button: close what's open in the page, else go back a page, else {@code atStart}. */
    void back(Runnable atStart) {
        view.evaluateJavascript("window.__orchardBack ? window.__orchardBack() : false", closed -> {
            if ("true".equals(closed)) return;
            if (view.canGoBack()) view.goBack();
            else atStart.run();
        });
    }

    void destroy() {
        destroyed = true;
        dropStreams();
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        view.destroy();
    }

    /** The picture picker (playlist artwork) answered. */
    void onFileChosen(int resultCode, Intent data) {
        ValueCallback<Uri[]> cb = fileCallback;
        fileCallback = null;
        if (cb != null) cb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
    }

    // ------------------------------------------------------------------ messages from the page (main thread)

    private void onMessage(String data, JavaScriptReplyProxy reply) {
        Map<String, Object> m;
        try {
            m = Json.parseObject(data);
        } catch (RuntimeException e) {
            Log.warn("Bad message from the UI: " + e.getMessage());
            return;
        }
        Object rawId = m.get("id");
        if (!(rawId instanceof Number)) return;
        long id = ((Number) rawId).longValue();
        switch (String.valueOf(Json.str(m, "t"))) {
            case "req" -> {
                pageReply = reply;
                String method = Json.str(m, "method");
                String path = Json.str(m, "path");
                String body = Json.str(m, "body");
                Map<String, String> headers = new HashMap<>();
                Map<String, Object> h = Json.map(m.get("headers"));
                if (h != null) h.forEach((k, v) -> { if (v != null) headers.put(k.toLowerCase(java.util.Locale.ROOT), String.valueOf(v)); });
                core.worker().execute(() -> {
                    WebServer.Response r;
                    if (path != null && path.startsWith("/__host/")) {
                        r = host(path, body);
                    } else if (path != null && path.startsWith("/api/")) {
                        r = core.server().local(method, path, headers, body);
                    } else {
                        r = WebServer.Response.json(400, Json.obj("error", "Bad path"));
                    }
                    String msg = "R" + id + "\n" + r.status() + "\n" + r.contentType() + "\n"
                            + new String(r.body(), StandardCharsets.UTF_8);
                    main.post(() -> {
                        if (!destroyed) reply.postMessage(msg);
                    });
                });
            }
            case "connect" -> { // EventSource('/api/events') from the page (the UI normally uses __host/connect)
                Hub.Client c = new Hub.Client(limit(Json.str(m, "deviceId"), "app", 64), limit(Json.str(m, "name"), "Orchard", 60),
                        limit(Json.str(m, "kind"), "app", 20)) {
                    @Override
                    boolean send(String event, String json) {
                        if (destroyed) return false;
                        String msg = "E" + id + "\n" + event + "\n" + json;
                        main.post(() -> {
                            if (!destroyed && streams.containsKey(id)) reply.postMessage(msg);
                        });
                        return true;
                    }
                };
                c.local = true;
                streams.put(id, c);
                core.worker().execute(() -> core.hub().register(c));
            }
            case "disconnect" -> {
                Hub.Client c = streams.remove(id);
                if (c != null) core.worker().execute(() -> core.hub().unregister(c));
            }
            default -> { }
        }
    }

    /** {@code /__host/connect} and friends: the page's link to the speaker it controls (see {@link HostLink}). */
    private WebServer.Response host(String pathAndQuery, String body) {
        String path = pathAndQuery.contains("?") ? pathAndQuery.substring(0, pathAndQuery.indexOf('?')) : pathAndQuery;
        try {
            Map<String, Object> in = body == null || body.trim().isEmpty() ? new java.util.LinkedHashMap<>() : Json.parseObject(body);
            if (path.equals("/__host/connect")) core.hostLink().setPusher(this::push);
            return WebServer.Response.json(200, core.hostLink().handle(path, in));
        } catch (WebServer.HttpError e) {
            return WebServer.Response.json(e.status, Json.obj("error", e.getMessage()));
        } catch (RuntimeException e) {
            return WebServer.Response.json(400, Json.obj("error", String.valueOf(e.getMessage())));
        }
    }

    /** One live event into the page: {@code __orchardPush(event, data)} (see ui-bridge.js). */
    private boolean push(String event, String json) {
        JavaScriptReplyProxy reply = pageReply;
        if (destroyed || reply == null) return false;
        String msg = "P0\n" + event + "\n" + json;
        main.post(() -> {
            if (!destroyed && pageReply == reply) reply.postMessage(msg);
        });
        return true;
    }

    /** The page reloaded or went away: its event streams are gone. */
    private void dropStreams() {
        core.hostLink().pageGone();
        for (Long id : streams.keySet()) {
            Hub.Client c = streams.remove(id);
            if (c != null) core.worker().execute(() -> core.hub().unregister(c));
        }
    }

    private static String limit(String s, String def, int max) {
        if (s == null || s.trim().isEmpty()) return def;
        return s.length() > max ? s.substring(0, max) : s;
    }

    // ------------------------------------------------------------------ page loading

    private final class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
            Uri u = request.getUrl();
            if (!HOST.equals(u.getHost()) || !"https".equals(u.getScheme())) return null; // e.g. Apple's images
            String path = u.getEncodedPath() == null ? "/" : u.getEncodedPath();
            if (!path.startsWith("/api/")) return assets.shouldInterceptRequest(u);
            // Pictures (<img src="/api/img?u=…">, custom playlist artwork) and other plain page loads of the API.
            if (!"GET".equalsIgnoreCase(request.getMethod())) return null;
            String query = u.getEncodedQuery();
            WebServer.Response r = core.server().local("GET", query == null ? path : path + "?" + query, new HashMap<>(), null);
            boolean picture = r.status() == 200 && r.contentType().startsWith("image/");
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", picture ? "public, max-age=31536000, immutable" : "no-store");
            headers.put("X-Content-Type-Options", "nosniff");
            String type = r.contentType();
            String mime = type.contains(";") ? type.substring(0, type.indexOf(';')).trim() : type;
            return new WebResourceResponse(mime, mime.startsWith("image/") ? null : "utf-8", r.status(),
                    r.status() < 400 ? "OK" : "Error", headers, new ByteArrayInputStream(r.body()));
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
            Uri u = request.getUrl();
            if (HOST.equals(u.getHost()) && "https".equals(u.getScheme())) return false;
            // Links out of Orchard (Apple Music pages, help…) open in the phone's browser.
            String scheme = u.getScheme();
            if ("https".equals(scheme) || "http".equals(scheme) || "mailto".equals(scheme)) core.openExternal(u);
            return true;
        }

        @Override
        public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
            dropStreams(); // a reload: the old page's event streams won't be closed by the page itself
        }

        @Override
        public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
            Log.warn("The Orchard page crashed; reloading it.");
            destroyed = true;
            dropStreams();
            main.post(onGone);
            return true;
        }
    }

    private final class Chrome extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            try {
                activity.startActivityForResult(params.createIntent(), FILE_REQUEST);
                return true;
            } catch (ActivityNotFoundException e) {
                fileCallback = null;
                return false;
            }
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                Log.warn("ui: " + m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
            }
            return true;
        }
    }
}
