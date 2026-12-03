package com.ce.ide.ui.webview;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import android.webkit.WebResourceResponse;

import com.ce.ide.util.IoUtil;
import com.ce.ide.util.LoopbackHost;
import com.ce.ide.util.MimeTypes;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Hybrid loopback asset & capability-token injection layer for Codex on Android:
 *  1. Neutralizes any ServiceWorker registration so fresh native boot scripts always run.
 *  2. Serves Android helper assets (`/__ce_android_boot.js`, `/__ce_plugins_catalog.json`)
 *     directly from `filesDir/web/`.
 *  3. Passes `/ext/*`, `/api/*`, `/ws`, and `/pty` directly to the local Codex Host.
 *  4. Intercepts main-frame HTML (`/` or `/index.html`) to inject the frozen `window.Android`
 *     facade, `window.__CE_HOST_THEME__`, and the 256-bit `window.__CE_BRIDGE_TOKEN__`.
 */
public final class LocalAssetServer {

    private static final String TAG = "WebViewHost";
    private static volatile String hostThemeHint = "dark";
    private static volatile String hostLocaleHint = "en";

    public static void setHostThemeHint(String mode) {
        if (mode != null && !mode.isEmpty()) {
            hostThemeHint = mode;
        }
    }

    public static void setHostLocaleHint(String localeTag) {
        if (localeTag != null && !localeTag.trim().isEmpty()) {
            hostLocaleHint = localeTag.trim();
        }
    }

    public WebResourceResponse intercept(Context context, Uri uri, String method,
                                         int enginePort, boolean isForMainFrame,
                                         String bridgeAuthToken, String rawBindingName,
                                         String hostAuthToken) {
        if (uri == null || !"GET".equalsIgnoreCase(method)) {
            return null;
        }
        if (!LoopbackHost.isCoreOrigin(uri, enginePort)) {
            return null;
        }
        String path = uri.getPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }

        // 1. Neutralize PWA ServiceWorker if ever requested
        if ("/sw.js".equals(path)) {
            String unregSw = "self.addEventListener('install',function(){self.skipWaiting();});"
                    + "self.addEventListener('activate',function(e){e.waitUntil("
                    + "caches.keys().then(function(k){return Promise.all(k.map(function(n){return caches.delete(n);}));})"
                    + ".then(function(){return self.registration.unregister();}));});";
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            return new WebResourceResponse("application/javascript", "UTF-8", 200, "OK",
                    headers, new ByteArrayInputStream(unregSw.getBytes(StandardCharsets.UTF_8)));
        }

        // 2. Serve custom Android bridge assets under /__ce_* directly from filesDir/web
        if (path.startsWith("/__ce_")) {
            String relPath = path.substring(1);
            File webDir = new File(context.getFilesDir(), "web");
            File target = new File(webDir, relPath);
            try {
                String canonicalWeb = webDir.getCanonicalPath();
                String canonicalTarget = target.getCanonicalPath();
                if (!canonicalTarget.startsWith(canonicalWeb + File.separator)) {
                    return null;
                }
                if (target.isFile() && target.canRead()) {
                    String mime = MimeTypes.getMimeType(target.getName());
                    String encoding = MimeTypes.isTextMime(mime) ? "UTF-8" : null;
                    Map<String, String> headers = new HashMap<>();
                    headers.put("Cache-Control", "no-store");
                    headers.put("X-Content-Type-Options", "nosniff");
                    InputStream bis = new BufferedInputStream(new FileInputStream(target), 32 * 1024);
                    return new WebResourceResponse(mime, encoding, 200, "OK", headers, bis);
                }
            } catch (Exception e) {
                Log.w(TAG, "failed serving " + path, e);
            }
            return null;
        }

        // 3. Pass all extension bundles, APIs, WebSocket upgrades, and static media directly to Codex Host
        if (path.startsWith("/ext/") || path.startsWith("/api/")
                || path.startsWith("/assets/") || path.startsWith("/images/")
                || path.startsWith("/fonts/") || path.startsWith("/audio/")
                || path.startsWith("/ws") || path.startsWith("/pty")
                || path.endsWith(".js") || path.endsWith(".css")
                || path.endsWith(".wasm") || path.endsWith(".json") || path.endsWith(".webp")
                || path.endsWith(".woff2") || path.endsWith(".woff")
                || path.endsWith(".ttf") || path.endsWith(".svg")
                || path.endsWith(".png") || path.endsWith(".ico")) {
            return null;
        }

        // 4. Intercept main-frame document to inject capability token & frozen window.Android facade
        if (isForMainFrame) {
            return fetchAndInjectIndexHtml(uri, bridgeAuthToken, rawBindingName, hostAuthToken);
        }

        return null;
    }

    private WebResourceResponse fetchAndInjectIndexHtml(Uri uri, String bridgeAuthToken,
                                                        String rawBindingName, String hostAuthToken) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(uri.toString()).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(5000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml");
            if (hostLocaleHint != null && !hostLocaleHint.isEmpty()) {
                conn.setRequestProperty("Accept-Language", hostLocaleHint);
            }
            if (hostAuthToken != null && !hostAuthToken.isEmpty()) {
                conn.setRequestProperty("X-CE-Token", hostAuthToken);
            }
            int status = conn.getResponseCode();
            String contentType = conn.getContentType();
            if (status != 200 || contentType == null || !contentType.toLowerCase().contains("text/html")) {
                return null;
            }
            String html;
            try (InputStream in = conn.getInputStream()) {
                html = IoUtil.readAll(in, "UTF-8");
            }
            String tokenInit = (bridgeAuthToken != null && !bridgeAuthToken.isEmpty())
                    ? "window.__CE_BRIDGE_TOKEN__=" + JSONObject.quote(bridgeAuthToken) + ";"
                    : "";
            String rawBinding = (rawBindingName != null && !rawBindingName.isEmpty())
                    ? JSONObject.quote(rawBindingName)
                    : "\"Android\"";

            String facadeScript = "\n    <script>(function(){"
                    + "window.__CE_HOST_THEME__=" + JSONObject.quote(hostThemeHint) + ";"
                    + "window.__CE_HOST_LOCALE__=" + JSONObject.quote(hostLocaleHint) + ";"
                    + tokenInit
                    + "var rn=" + rawBinding + ";"
                    + "var raw=window[rn];"
                    + "if(raw){"
                    + "try{delete window[rn];}catch(e){window[rn]=undefined;}"
                    + "var facade={};"
                    + "for(var k in raw){"
                    + "(function(m){if(typeof raw[m]==='function'){facade[m]=function(){return raw[m].apply(raw,arguments);};}})(k);"
                    + "}"
                    + "try{"
                    + "Object.freeze(facade);"
                    + "Object.defineProperty(window,'Android',{value:facade,writable:false,configurable:false,enumerable:true});"
                    + "Object.defineProperty(window,'AndroidBridge',{value:facade,writable:false,configurable:false,enumerable:true});"
                    + "}catch(e){window.Android=facade;window.AndroidBridge=facade;}"
                    + "}"
                    + "})();</script>\n";

            int headIdx = html.indexOf("<head>");
            if (headIdx >= 0) {
                html = html.substring(0, headIdx + 6) + facadeScript + html.substring(headIdx + 6);
            } else {
                html = facadeScript + html;
            }

            if (!html.contains("/__ce_android_boot.js")) {
                String bootScript = "\n    <script src=\"/__ce_android_boot.js\" defer></script>\n";
                int headClose = html.indexOf("</head>");
                if (headClose >= 0) {
                    html = html.substring(0, headClose) + bootScript + html.substring(headClose);
                } else {
                    html = html + bootScript;
                }
            }

            byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            headers.put("X-Content-Type-Options", "nosniff");
            return new WebResourceResponse(
                    "text/html", "UTF-8", 200, "OK", headers, new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            Log.w(TAG, "fetchAndInjectIndexHtml fallback: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
