package com.ce.ide.ui.download;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.webkit.WebView;
import android.widget.Toast;

import com.ce.ide.core.CoreRuntimeState;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Handles file downloads initiated from the WebView with runtime storage permission checks,
 * one-time blob capability tokens, canonical Downloads path confinement, and ES/EN/AR messages.
 */
public final class FileDownloader {

    private static final String TAG = "FileDownloader";
    public static final int REQUEST_STORAGE_DOWNLOAD = 2001;
    private static final Set<String> PENDING_BLOB_TOKENS =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Pattern UTF8_FILENAME_PATTERN =
            Pattern.compile("filename\\*\\s*=\\s*UTF-8''([^;\\r\\n]+)", Pattern.CASE_INSENSITIVE);

    private static String getLang() {
        try {
            String lang = Locale.getDefault().getLanguage();
            return lang != null ? lang.toLowerCase(Locale.ROOT) : "en";
        } catch (Throwable t) {
            return "en";
        }
    }

    private static String tr(String es, String en) {
        return getLang().startsWith("es") ? es : en;
    }

    private static String tr(String es, String en, String ar) {
        String lang = getLang();
        if (lang.startsWith("ar")) {
            return ar;
        }
        return lang.startsWith("es") ? es : en;
    }

    public static boolean consumeBlobToken(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        return PENDING_BLOB_TOKENS.remove(token);
    }

    private static String sanitizeDownloadName(String rawName) {
        String base = rawName != null ? new File(rawName.trim().replace('\\', '/')).getName() : "";
        base = base.replaceAll("[\\x00-\\x1f\\x7f/\\\\]", "_").trim();
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            return "download_" + System.currentTimeMillis();
        }
        return base;
    }

    private static String resolveDownloadFilename(String fileUrl, String contentDisposition,
                                                  String mimeType, String suggestedFilename) {
        if (suggestedFilename != null && !suggestedFilename.trim().isEmpty()) {
            return sanitizeDownloadName(suggestedFilename);
        }
        if (contentDisposition != null && !contentDisposition.isEmpty()) {
            Matcher m = UTF8_FILENAME_PATTERN.matcher(contentDisposition);
            if (m.find()) {
                String encoded = m.group(1).trim();
                if (encoded.length() >= 2 && encoded.startsWith("\"") && encoded.endsWith("\"")) {
                    encoded = encoded.substring(1, encoded.length() - 1);
                }
                try {
                    String decoded = URLDecoder.decode(encoded, "UTF-8");
                    if (decoded != null && !decoded.trim().isEmpty()) {
                        return sanitizeDownloadName(decoded);
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return sanitizeDownloadName(URLUtil.guessFileName(fileUrl, contentDisposition, mimeType));
    }

    private static File safeTargetInDownloads(File downloadsDir, String rawName) throws Exception {
        String cleanName = sanitizeDownloadName(rawName);
        File target = getUniqueFile(new File(downloadsDir, cleanName));
        String canonDir = downloadsDir.getCanonicalPath();
        String canonTarget = target.getCanonicalPath();
        if (!canonTarget.startsWith(canonDir + File.separator)) {
            throw new SecurityException("Blocked download path outside Downloads");
        }
        return target;
    }

    public static class DownloadTask {
        public final String url;
        public final String userAgent;
        public final String contentDisposition;
        public final String mimeType;
        public final long contentLength;
        public final String base64Data;
        public final String suggestedFilename;

        public DownloadTask(String url, String userAgent, String contentDisposition,
                            String mimeType, long contentLength, String base64Data) {
            this(url, userAgent, contentDisposition, mimeType, contentLength, base64Data, null);
        }

        public DownloadTask(String url, String userAgent, String contentDisposition,
                            String mimeType, long contentLength, String base64Data,
                            String suggestedFilename) {
            this.url = url;
            this.userAgent = userAgent;
            this.contentDisposition = contentDisposition;
            this.mimeType = mimeType;
            this.contentLength = contentLength;
            this.base64Data = base64Data;
            this.suggestedFilename = suggestedFilename;
        }
    }

    private static DownloadTask pendingTask;

    private FileDownloader() {
    }

    public static boolean hasStoragePermission(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    public static void requestStoragePermission(Activity activity, DownloadTask task) {
        pendingTask = task;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Toast.makeText(activity,
                    tr("Se requiere permiso de archivos para descargar", "Storage permission required to download"),
                    Toast.LENGTH_SHORT).show();
            activity.requestPermissions(new String[]{
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
            }, REQUEST_STORAGE_DOWNLOAD);
        } else {
            executeTask(activity, null, task);
        }
    }

    public static void onPermissionResult(Activity activity, WebView webView, int requestCode, int[] grantResults) {
        if (requestCode != REQUEST_STORAGE_DOWNLOAD) {
            return;
        }
        boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            if (pendingTask != null) {
                DownloadTask task = pendingTask;
                pendingTask = null;
                executeTask(activity, webView, task);
            }
        } else {
            pendingTask = null;
            Toast.makeText(activity,
                    tr("Permiso de archivos denegado", "Storage permission denied"),
                    Toast.LENGTH_LONG).show();
        }
    }

    public static void handleDownload(Activity activity, WebView webView, String url,
                                      String userAgent, String contentDisposition,
                                      String mimeType, long contentLength) {
        DownloadTask task = new DownloadTask(url, userAgent, contentDisposition, mimeType, contentLength, null, null);
        if (!hasStoragePermission(activity)) {
            requestStoragePermission(activity, task);
        } else {
            executeTask(activity, webView, task);
        }
    }

    public static void handleDirectCoreDownload(Activity activity, String url,
                                                String suggestedFilename, String mimeType) {
        if (activity == null || url == null || url.trim().isEmpty()) {
            return;
        }
        DownloadTask task = new DownloadTask(url.trim(), null, null, mimeType, -1, null, suggestedFilename);
        if (!hasStoragePermission(activity)) {
            requestStoragePermission(activity, task);
        } else {
            executeTask(activity, null, task);
        }
    }

    public static void handleBlobData(Activity activity, String base64Data, String filename, String mimeType) {
        DownloadTask task = new DownloadTask(null, null, filename, mimeType, 0, base64Data, filename);
        if (!hasStoragePermission(activity)) {
            requestStoragePermission(activity, task);
        } else {
            executeTask(activity, null, task);
        }
    }

    private static void executeTask(final Activity activity, final WebView webView, final DownloadTask task) {
        if (task == null || activity == null) {
            return;
        }

        if (task.base64Data != null) {
            saveBase64ToDownloads(activity, task.base64Data, task.contentDisposition, task.mimeType);
            return;
        }

        if (task.url == null || task.url.trim().isEmpty()) {
            return;
        }

        final String rawUrl = task.url.trim();

        if (rawUrl.startsWith("blob:") || rawUrl.startsWith("data:")) {
            if (webView != null) {
                String safeName = sanitizeDownloadName(URLUtil.guessFileName(rawUrl, task.contentDisposition, task.mimeType));
                extractBlobViaJs(webView, rawUrl, safeName, task.mimeType);
            } else {
                Toast.makeText(activity,
                        tr("No se pudo descargar el archivo temporal", "Cannot download blob without WebView"),
                        Toast.LENGTH_SHORT).show();
            }
            return;
        }

        Uri uri = Uri.parse(rawUrl);
        String host = uri.getHost();
        if (com.ce.ide.util.LoopbackHost.isLoopback(host)) {
            downloadDirect(activity, rawUrl, task.contentDisposition, task.mimeType, task.suggestedFilename);
            return;
        }

        try {
            DownloadManager.Request request = new DownloadManager.Request(uri);
            if (task.mimeType != null && !task.mimeType.isEmpty()) {
                request.setMimeType(task.mimeType);
            }
            String fileName = sanitizeDownloadName(URLUtil.guessFileName(rawUrl, task.contentDisposition, task.mimeType));
            request.setTitle(fileName);
            request.setDescription(tr("Descargando archivo", "Downloading file"));
            request.allowScanningByMediaScanner();
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);

            if (task.userAgent != null && !task.userAgent.isEmpty()) {
                request.addRequestHeader("User-Agent", task.userAgent);
            }
            String cookies = CookieManager.getInstance().getCookie(rawUrl);
            if (cookies != null && !cookies.isEmpty()) {
                request.addRequestHeader("Cookie", cookies);
            }

            DownloadManager dm = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(request);
                Toast.makeText(activity, tr("Descargando: ", "Downloading: ") + fileName, Toast.LENGTH_SHORT).show();
                Log.i(TAG, "Download enqueued: " + fileName);
            }
        } catch (Exception e) {
            Log.w(TAG, "DownloadManager fallback to direct download: " + e.getMessage());
            downloadDirect(activity, rawUrl, task.contentDisposition, task.mimeType, task.suggestedFilename);
        }
    }

    private static void extractBlobViaJs(WebView webView, String blobUrl, String filename, String mimeType) {
        if (PENDING_BLOB_TOKENS.size() > 32) {
            PENDING_BLOB_TOKENS.clear();
        }
        String oneTimeToken = UUID.randomUUID().toString();
        PENDING_BLOB_TOKENS.add(oneTimeToken);

        String qTok = org.json.JSONObject.quote(oneTimeToken);
        String qUrl = org.json.JSONObject.quote(blobUrl != null ? blobUrl : "");
        String qFile = org.json.JSONObject.quote(filename != null ? filename : "download");
        String qMime = org.json.JSONObject.quote(mimeType != null ? mimeType : "");
        String js = "(function() {" +
                "  try {" +
                "    var xhr = new XMLHttpRequest();" +
                "    xhr.open('GET', " + qUrl + ", true);" +
                "    xhr.responseType = 'blob';" +
                "    xhr.onload = function() {" +
                "      if (xhr.status === 200 || xhr.status === 0) {" +
                "        var reader = new FileReader();" +
                "        reader.onloadend = function() {" +
                "          if (window.Android && window.Android.saveBlobAuth) {" +
                "            window.Android.saveBlobAuth(" + qTok + ", reader.result, " + qFile + ", " + qMime + ");" +
                "          }" +
                "        };" +
                "        reader.readAsDataURL(xhr.response);" +
                "      }" +
                "    };" +
                "    xhr.send();" +
                "  } catch(e) {" +
                "    console.error('Failed to extract blob', e);" +
                "  }" +
                "})();";
        webView.evaluateJavascript(js, null);
    }

    public static void saveBase64ToDownloads(final Context context, final String dataUrlOrBase64,
                                             final String filename, final String mimeType) {
        final Context appCtx = context.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String base64 = dataUrlOrBase64;
                    int comma = base64.indexOf(',');
                    if (comma >= 0) {
                        base64 = base64.substring(comma + 1);
                    }
                    byte[] bytes = Base64.decode(base64, Base64.DEFAULT);

                    File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (!downloadsDir.exists()) {
                        downloadsDir.mkdirs();
                    }

                    final File savedFile = safeTargetInDownloads(downloadsDir, filename);
                    try (FileOutputStream fos = new FileOutputStream(savedFile)) {
                        fos.write(bytes);
                        fos.flush();
                    }

                    MediaScannerConnection.scanFile(appCtx, new String[]{savedFile.getAbsolutePath()}, null, null);

                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(appCtx,
                                    tr("Guardado en Descargas: ", "Saved to Downloads: ") + savedFile.getName(),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                    Log.i(TAG, "Blob saved to: " + savedFile.getAbsolutePath());
                } catch (final Exception e) {
                    Log.e(TAG, "Failed to save blob", e);
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(appCtx,
                                    tr("Error al guardar archivo: ", "Failed to save file: ") + e.getMessage(),
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }, "CeBlobSave").start();
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[65536];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        out.flush();
    }

    private static void downloadDirect(final Activity activity, final String fileUrl,
                                       final String contentDisposition, final String mimeType,
                                       final String suggestedFilename) {
        final Context appCtx = activity.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                Uri mediaStoreUri = null;
                try {
                    URL u = new URL(fileUrl);
                    conn = (HttpURLConnection) u.openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(60000);
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 Codex-Android");
                    if (com.ce.ide.util.LoopbackHost.isLoopback(u.getHost())
                            && CoreRuntimeState.sessionToken != null
                            && !CoreRuntimeState.sessionToken.isEmpty()) {
                        conn.setRequestProperty("X-CE-Token", CoreRuntimeState.sessionToken);
                    }
                    conn.connect();

                    if (conn.getResponseCode() >= 400) {
                        throw new RuntimeException("HTTP " + conn.getResponseCode());
                    }

                    String disp = conn.getHeaderField("Content-Disposition");
                    if (disp == null || disp.isEmpty()) {
                        disp = contentDisposition;
                    }
                    String type = conn.getContentType();
                    if (type == null || type.isEmpty()) {
                        type = mimeType;
                    }

                    final String fileName = resolveDownloadFilename(fileUrl, disp, type, suggestedFilename);
                    String cleanMime = (type != null && !type.isEmpty())
                            ? type.split(";")[0].trim()
                            : "application/octet-stream";

                    String savedDisplayName = fileName;
                    OutputStream directOut = null;
                    File savedFile = null;
                    Exception directOpenErr = null;
                    try {
                        File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        if (!downloadsDir.exists()) {
                            downloadsDir.mkdirs();
                        }
                        savedFile = safeTargetInDownloads(downloadsDir, fileName);
                        directOut = new FileOutputStream(savedFile);
                    } catch (IOException | SecurityException e) {
                        directOpenErr = e;
                    }

                    if (directOut != null) {
                        try (InputStream in = conn.getInputStream();
                             OutputStream out = directOut) {
                            copyStream(in, out);
                        }
                        savedDisplayName = savedFile.getName();
                        MediaScannerConnection.scanFile(appCtx, new String[]{savedFile.getAbsolutePath()}, null, null);
                        Log.i(TAG, "Direct download saved: " + savedFile.getAbsolutePath());
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ContentResolver resolver = appCtx.getContentResolver();
                        ContentValues values = new ContentValues();
                        values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                        values.put(MediaStore.Downloads.MIME_TYPE, cleanMime);
                        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                        values.put(MediaStore.Downloads.IS_PENDING, 1);
                        mediaStoreUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                        if (mediaStoreUri == null) {
                            throw directOpenErr != null ? directOpenErr : new IOException("MediaStore insert failed");
                        }
                        OutputStream msOut = resolver.openOutputStream(mediaStoreUri);
                        if (msOut == null) {
                            throw new IOException("MediaStore openOutputStream returned null");
                        }
                        try (InputStream in = conn.getInputStream();
                             OutputStream out = msOut) {
                            copyStream(in, out);
                        }
                        ContentValues doneValues = new ContentValues();
                        doneValues.put(MediaStore.Downloads.IS_PENDING, 0);
                        resolver.update(mediaStoreUri, doneValues, null, null);
                        mediaStoreUri = null;
                        Log.i(TAG, "Direct download saved via MediaStore: " + fileName);
                    } else {
                        throw directOpenErr != null ? directOpenErr : new IOException("Unable to open Downloads file");
                    }

                    final String finalDisplayName = savedDisplayName;
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(appCtx,
                                    tr("Guardado en Descargas: ", "Saved to Downloads: ", "تم الحفظ في التنزيلات: ")
                                            + finalDisplayName,
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (final Exception e) {
                    if (mediaStoreUri != null) {
                        try {
                            appCtx.getContentResolver().delete(mediaStoreUri, null, null);
                        } catch (Exception ignored) {
                        }
                    }
                    Log.e(TAG, "Direct download failed", e);
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(appCtx,
                                    tr("Error de descarga: ", "Download failed: ", "فشل التنزيل: ")
                                            + e.getMessage(),
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                } finally {
                    if (conn != null) {
                        conn.disconnect();
                    }
                }
            }
        }, "CeDirectDownload").start();
    }

    private static File getUniqueFile(File file) {
        if (!file.exists()) {
            return file;
        }
        String parent = file.getParent();
        String name = file.getName();
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        int count = 1;
        while (file.exists()) {
            file = new File(parent, base + " (" + count + ")" + ext);
            count++;
        }
        return file;
    }
}
