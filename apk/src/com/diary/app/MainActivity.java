package com.diary.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.database.Cursor;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {

    private static final int REQ_PICK_DIR = 1001;
    private static final int REQ_SAVE_EXPORT = 1002;
    private static final int REQ_IMPORT_FILE = 1003;

    private static final String REPO_API = "https://api.github.com/repos/liry928/diary-app/releases/latest";
    private static final String REPO_ATOM = "https://github.com/liry928/diary-app/releases.atom";
    private static final String REPO_DOWNLOAD_BASE = "https://github.com/liry928/diary-app/releases/download/";
    private static final String APK_ASSET_NAME = "diary.apk";
    private static final long MANUAL_CHECK_COOLDOWN_MS = 2500L;
    private long lastManualCheckAt = 0L;

    private WebView webView;
    private String pendingExport = null;
    private SharedPreferences prefs;
    private ValueCallback<Uri[]> fileChooserCallback;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private boolean isCheckingUpdate = false;
    private boolean pendingManualCheck = false;
    private boolean isDownloading = false;
    private boolean pendingInstallAfterPermission = false;
    private boolean pendingCleanup = false;
    private AlertDialog updateDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("diary", MODE_PRIVATE);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setDatabaseEnabled(true);
        s.setTextZoom(100);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri == null ? "" : uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    // 链接一律交给系统浏览器，不在 WebView 里加载（否则失败页没有返回键）
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, uri);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Exception e) {
                        toast("无法打开链接");
                    }
                    return true;
                }
                return false;
            }
        });
        // 让 target="_blank" 链接也走 shouldOverrideUrlLoading，不在 WebView 内开新窗口
        s.setSupportMultipleWindows(false);
        webView.addJavascriptInterface(new Bridge(), "AndroidDiary");
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (fileChooserCallback != null) {
                    fileChooserCallback.onReceiveValue(null);
                }
                fileChooserCallback = filePathCallback;
                try {
                    // 直接用系统文件选择器，*/* 避免 .md 被 MIME 过滤掉
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(Intent.createChooser(i, "选择文件"), REQ_IMPORT_FILE);
                } catch (Exception e) {
                    fileChooserCallback = null;
                    return false;
                }
                return true;
            }
        });
        webView.loadUrl("file:///android_asset/index.html");

        // 启动时清理上次更新残留的 apk
        cleanupUpdateCache();
        // 启动时静默检查一次更新
        uiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                checkForUpdate(true);
            }
        }, 1500);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingCleanup) {
            pendingCleanup = false;
            cleanupUpdateCache();
        }
        if (pendingInstallAfterPermission) {
            pendingInstallAfterPermission = false;
            if (canInstallUnknownApps()) {
                File f = updateApkFile();
                if (f.exists()) installApk(f);
            }
        }
    }

    // ==================== 更新：检查 ====================
    private void checkForUpdate(final boolean silent) {
        if (isCheckingUpdate) return;
        isCheckingUpdate = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                JSONObject rel = null;
                Exception error = null;
                try {
                    rel = fetchLatestRelease();
                } catch (Exception e) {
                    error = e;
                }
                isCheckingUpdate = false;
                // 静默检查进行中用户点了“检查更新”：这次请求的结果就按手动检查来反馈，不再重发请求
                boolean isManual = !silent || pendingManualCheck;
                pendingManualCheck = false;
                if (error != null) {
                    if (isManual) {
                        final String msg = describeCheckError(error);
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                toast(msg);
                                notifyUpdateFinished();
                            }
                        });
                    }
                    return;
                }
                final String tag = optString(rel, "tag_name");
                final String body = optString(rel, "body");
                String version = normalizeVersion(tag);
                final boolean newer = isNewerVersion(version, currentVersionName());
                String apkUrl = null;
                long size = 0;
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a != null && APK_ASSET_NAME.equals(a.optString("name"))) {
                            apkUrl = a.optString("browser_download_url");
                            size = a.optLong("size");
                            break;
                        }
                    }
                }
                final String urlFinal = apkUrl;
                final long sizeFinal = size;
                if (newer && urlFinal != null && !urlFinal.isEmpty()) {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            showUpdateDialog(tag, body, urlFinal, sizeFinal);
                            if (isManual) notifyUpdateFinished();
                        }
                    });
                } else if (isManual) {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            toast("已是最新版本（" + currentVersionName() + "）");
                            notifyUpdateFinished();
                        }
                    });
                }
            }
        }).start();
    }

    private void notifyUpdateFinished() {
        try {
            webView.evaluateJavascript("window.__onUpdateChecked && window.__onUpdateChecked();", null);
        } catch (Exception ignored) {
        }
    }

    private static class HttpStatusException extends Exception {
        final int code;
        HttpStatusException(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    private static String describeCheckError(Exception e) {
        if (e instanceof HttpStatusException) {
            int code = ((HttpStatusException) e).code;
            if (code == 403) return "检查更新失败：GitHub 接口限流（403），请稍后再试";
            if (code == 404) return "检查更新失败：未找到发布信息（404）";
            return "检查更新失败：服务器返回 " + code;
        }
        if (e instanceof SocketTimeoutException) return "检查更新失败：请求超时，请检查网络";
        if (e instanceof UnknownHostException) return "检查更新失败：域名解析失败，请检查网络";
        if (e instanceof ConnectException) return "检查更新失败：连接失败，请检查网络";
        if (e instanceof javax.net.ssl.SSLException) return "检查更新失败：HTTPS 握手失败，请检查网络代理";
        if (e instanceof JSONException) return "检查更新失败：返回数据解析失败";
        String m = e.getMessage();
        return "检查更新失败：" + ((m == null || m.isEmpty()) ? e.getClass().getSimpleName() : m);
    }

    private void showUpdateDialog(String tag, String body, final String apkUrl, final long size) {
        if (updateDialog != null && updateDialog.isShowing()) return;
        StringBuilder msg = new StringBuilder();
        msg.append("当前版本 ").append(currentVersionName())
                .append(" → 新版本 ").append(tag).append("\n\n");
        if (body != null && !body.trim().isEmpty()) msg.append(body.trim()).append("\n\n");
        if (size > 0) msg.append("安装包大小：").append(Math.round(size / 1024.0 / 10.0) / 100.0).append(" MB");
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("发现新版本")
                .setMessage(msg.toString())
                .setPositiveButton("下载并安装", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        downloadAndInstall(apkUrl);
                    }
                })
                .setNegativeButton("以后再说", null)
                .create();
        updateDialog = d;
        d.show();
    }

    private void downloadAndInstall(final String apkUrl) {
        if (isDownloading) return;
        isDownloading = true;
        if (!hasNetworkHint()) {
            toast("似乎没有网络");
        }
        final AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle("正在下载更新")
                .setMessage("0%")
                .setCancelable(false)
                .create();
        progress.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    URL u = new URL(apkUrl);
                    conn = (HttpURLConnection) u.openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    conn.setInstanceFollowRedirects(true);
                    conn.setRequestProperty("User-Agent", "DiaryApp");
                    conn.connect();
                    int code = conn.getResponseCode();
                    if (code != 200) throw new Exception("HTTP " + code);
                    int total = conn.getContentLength();
                    File dir = updateDir();
                    if (!dir.exists()) dir.mkdirs();
                    File out = updateApkFile();
                    InputStream in = conn.getInputStream();
                    FileOutputStream fos = new FileOutputStream(out);
                    byte[] buf = new byte[8192];
                    long done = 0;
                    int n;
                    int lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            final int pct = (int) (done * 100 / total);
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct;
                                uiHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        progress.setMessage(pct + "%");
                                    }
                                });
                            }
                        }
                    }
                    fos.close();
                    in.close();
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            progress.dismiss();
                            isDownloading = false;
                            startInstall();
                        }
                    });
                } catch (final Exception e) {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            progress.dismiss();
                            isDownloading = false;
                            toast("下载失败：" + e.getMessage());
                        }
                    });
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }).start();
    }

    private void startInstall() {
        File f = updateApkFile();
        if (!f.exists()) { toast("安装包不存在"); return; }
        if (!canInstallUnknownApps()) {
            // Android 8.0+ 需要用户允许“安装未知应用”
            pendingInstallAfterPermission = true;
            toast("请允许本应用安装未知应用");
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            try { startActivity(i); } catch (Exception e) { toast("无法打开设置"); }
            return;
        }
        installApk(f);
    }

    private boolean canInstallUnknownApps() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return getPackageManager().canRequestPackageInstalls();
        }
        return true;
    }

    private void installApk(File apk) {
        try {
            Uri uri = Uri.parse("content://" + UpdateFileProvider.AUTHORITY + "/" + apk.getName());
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            pendingCleanup = true;
        } catch (Exception e) {
            toast("无法启动安装：" + e.getMessage());
        }
    }

    private File updateDir() {
        return new File(getCacheDir(), "update");
    }

    private File updateApkFile() {
        return new File(updateDir(), APK_ASSET_NAME);
    }

    private void cleanupUpdateCache() {
        try {
            File dir = updateDir();
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) f.delete();
            }
            dir.delete();
        } catch (Exception ignored) {
        }
    }

    private String currentVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.0";
        }
    }

    private static String normalizeVersion(String tag) {
        if (tag == null) return "";
        String v = tag.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        return v;
    }

    private static boolean isNewerVersion(String remote, String local) {
        try {
            String[] a = remote.split("\\.");
            String[] b = local.split("\\.");
            int len = Math.max(a.length, b.length);
            for (int i = 0; i < len; i++) {
                int x = i < a.length ? Integer.parseInt(a[i].replaceAll("[^0-9]", "")) : 0;
                int y = i < b.length ? Integer.parseInt(b[i].replaceAll("[^0-9]", "")) : 0;
                if (x != y) return x > y;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasNetworkHint() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) {
            return true;
        }
    }

    private static JSONObject httpGetJson(String url) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "DiaryApp");
            conn.connect();
            int code = conn.getResponseCode();
            if (code != 200) throw new HttpStatusException(code);
            InputStream in = conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new JSONObject(bos.toString("UTF-8"));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String httpGetText(String url, String accept) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "DiaryApp");
            conn.connect();
            int code = conn.getResponseCode();
            if (code != 200) throw new HttpStatusException(code);
            InputStream in = conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toString("UTF-8");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 获取最新 Release：先走 GitHub API；被限流（403）或失败时改用 releases.atom 订阅源，
     * 该地址走 github.com 网页，不占 API 的 60 次/小时匿名配额。
     */
    private static JSONObject fetchLatestRelease() throws Exception {
        Exception apiError;
        try {
            return httpGetJson(REPO_API);
        } catch (Exception e) {
            apiError = e;
        }
        try {
            String xml = httpGetText(REPO_ATOM, "application/atom+xml");
            JSONObject rel = parseLatestFromAtom(xml);
            if (rel != null) return rel;
        } catch (Exception ignored) {
        }
        throw apiError;
    }

    private static JSONObject parseLatestFromAtom(String xml) {
        try {
            int entryStart = xml.indexOf("<entry>");
            int entryEnd = xml.indexOf("</entry>");
            if (entryStart < 0 || entryEnd < 0) return null;
            String entry = xml.substring(entryStart + 7, entryEnd);
            String tag = between(entry, "<title>", "</title>");
            if (tag == null) return null;
            tag = tag.trim();
            if (tag.isEmpty()) return null;
            String bodyHtml = between(entry, "<content", "</content>");
            if (bodyHtml != null) {
                bodyHtml = bodyHtml.substring(bodyHtml.indexOf('>') + 1);
            }
            String body = bodyHtml == null ? "" : htmlToText(unescapeXml(bodyHtml)).trim();
            JSONObject rel = new JSONObject();
            rel.put("tag_name", tag);
            rel.put("body", body);
            JSONObject asset = new JSONObject();
            asset.put("name", APK_ASSET_NAME);
            asset.put("browser_download_url", REPO_DOWNLOAD_BASE + tag + "/" + APK_ASSET_NAME);
            asset.put("size", 0);
            JSONArray assets = new JSONArray();
            assets.put(asset);
            rel.put("assets", assets);
            return rel;
        } catch (Exception e) {
            return null;
        }
    }

    private static String between(String s, String startToken, String endToken) {
        int a = s.indexOf(startToken);
        if (a < 0) return null;
        int b = s.indexOf(endToken, a + startToken.length());
        if (b < 0) return null;
        return s.substring(a + startToken.length(), b);
    }

    private static String unescapeXml(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&");
    }

    private static String htmlToText(String html) {
        String s = html.replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</p>", "\n")
                .replaceAll("(?i)</li>", "\n")
                .replaceAll("(?i)<li[^>]*>", "")
                .replaceAll("<[^>]+>", "");
        s = s.replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n").trim();
        return s;
    }

    private static String optString(JSONObject o, String key) {
        try { return o == null ? "" : o.optString(key, ""); } catch (Exception e) { return ""; }
    }

    private void toast(final String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ==================== JS Bridge ====================
    private class Bridge {

        @JavascriptInterface
        public void pickDirectory() {
            runOnUiThread(new Runnable() {
                public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(i, REQ_PICK_DIR);
                }
            });
        }

        @JavascriptInterface
        public String getDirName() {
            return prefs.getString("dir_name", "");
        }

        @JavascriptInterface
        public void checkUpdate() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    long now = System.currentTimeMillis();
                    if (isCheckingUpdate) {
                        // 启动静默检查进行中用户点了手动检查：等这次结束按手动结果反馈
                        pendingManualCheck = true;
                        return;
                    }
                    if (now - lastManualCheckAt < MANUAL_CHECK_COOLDOWN_MS) {
                        // 冷却期内忽略（原生层兜底，防止重复触发）
                        return;
                    }
                    lastManualCheckAt = now;
                    checkForUpdate(false);
                }
            });
        }

        @JavascriptInterface
        public String getVersion() {
            return currentVersionName();
        }

        @JavascriptInterface
        public String readClipboard() {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) return "";
                CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(MainActivity.this);
                return text == null ? "" : text.toString();
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String writeFile(String fileName, String content) {
            String uriStr = prefs.getString("dir_uri", "");
            if (uriStr.isEmpty()) return "未选择存储位置";
            try {
                Uri treeUri = Uri.parse(uriStr);
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri,
                        DocumentsContract.getTreeDocumentId(treeUri));
                Uri doc = findChild(parent, fileName);
                if (doc == null) {
                    doc = DocumentsContract.createDocument(getContentResolver(), parent,
                            "text/markdown", fileName);
                }
                if (doc == null) return "无法创建文件";
                OutputStream os = getContentResolver().openOutputStream(doc, "wt");
                os.write(content.getBytes(StandardCharsets.UTF_8));
                os.close();
                return "";
            } catch (Exception e) {
                return e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }

        @JavascriptInterface
        public void deleteFile(String fileName) {
            String uriStr = prefs.getString("dir_uri", "");
            if (uriStr.isEmpty()) return;
            try {
                Uri treeUri = Uri.parse(uriStr);
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri,
                        DocumentsContract.getTreeDocumentId(treeUri));
                Uri doc = findChild(parent, fileName);
                if (doc != null) DocumentsContract.deleteDocument(getContentResolver(), doc);
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void saveExport(String content) {
            pendingExport = content;
            runOnUiThread(new Runnable() {
                public void run() {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("text/markdown");
                    i.putExtra(Intent.EXTRA_TITLE, "我的日记.md");
                    startActivityForResult(i, REQ_SAVE_EXPORT);
                }
            });
        }
    }

    private Uri findChild(Uri parent, String name) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent,
                DocumentsContract.getDocumentId(parent));
        Cursor c = null;
        try {
            c = getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null);
            while (c != null && c.moveToNext()) {
                if (name.equals(c.getString(1))) {
                    return DocumentsContract.buildDocumentUriUsingTree(parent, c.getString(0));
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT_FILE) {
            if (fileChooserCallback != null) {
                Uri[] results = null;
                if (resultCode == RESULT_OK && data != null) {
                    if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    } else if (data.getClipData() != null) {
                        int n = data.getClipData().getItemCount();
                        results = new Uri[n];
                        for (int i = 0; i < n; i++) results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                }
                fileChooserCallback.onReceiveValue(results);
                fileChooserCallback = null;
            }
            return;
        }
        if (resultCode != RESULT_OK || data == null) return;

        if (requestCode == REQ_PICK_DIR && data.getData() != null) {
            Uri uri = data.getData();
            final int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            try {
                getContentResolver().takePersistableUriPermission(uri, flags);
            } catch (Exception ignored) {
            }
            String name = "已选文件夹";
            String[] cols = {DocumentsContract.Document.COLUMN_DISPLAY_NAME};
            Cursor c = null;
            try {
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(uri,
                        DocumentsContract.getTreeDocumentId(uri));
                c = getContentResolver().query(doc, cols, null, null, null);
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.close();
            }
            prefs.edit().putString("dir_uri", uri.toString())
                    .putString("dir_name", name).apply();
            webView.evaluateJavascript("window.__onDirChosen(" + jsQuote(name) + ");", null);
        } else if (requestCode == REQ_SAVE_EXPORT && data.getData() != null) {
            try {
                OutputStream os = getContentResolver().openOutputStream(data.getData(), "wt");
                os.write((pendingExport == null ? "" : pendingExport).getBytes(StandardCharsets.UTF_8));
                os.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String jsQuote(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"' || ch == '\\') sb.append('\\').append(ch);
            else if (ch == '\n') sb.append("\\n");
            else if (ch == '\r') sb.append("\\r");
            else sb.append(ch);
        }
        return sb.append('"').toString();
    }

    @Override
    public void onBackPressed() {
        webView.evaluateJavascript(
                "(function(){var d=document.getElementById('modalDelete');" +
                "if(d&&d.className.indexOf('show')>=0){closeDeleteConfirm();return '1';}" +
                "var h=document.getElementById('modalMdHelp');" +
                "if(h&&h.className.indexOf('show')>=0){closeMdHelp();return '1';}" +
                "var r=document.getElementById('readerPage');" +
                "if(r&&r.className.indexOf('fullscreen-page')>=0&&r.className.indexOf('hidden')<0){readerBack();return '1';}" +
                "var e=document.getElementById('editorPage');" +
                "if(e&&e.className.indexOf('fullscreen-page')>=0&&e.className.indexOf('hidden')<0){handleBack();return '1';}" +
                "return '0';})()",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if ("\"1\"".equals(value)) return;
                        // 兜底：若 WebView 里意外发生过跳转，先退回上一页
                        if (webView.canGoBack()) {
                            webView.goBack();
                        } else {
                            MainActivity.super.onBackPressed();
                        }
                    }
                });
    }
}
