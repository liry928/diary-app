package com.diary.app;

import android.app.Activity;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.database.Cursor;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {

    private static final int REQ_PICK_DIR = 1001;
    private static final int REQ_SAVE_EXPORT = 1002;
    private static final int REQ_IMPORT_FILE = 1003;

    private WebView webView;
    private String pendingExport = null;
    private SharedPreferences prefs;
    private ValueCallback<Uri[]> fileChooserCallback;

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

        webView.setWebViewClient(new WebViewClient());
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
                "(function(){var e=document.getElementById('editorPage');" +
                "if(e&&e.className.indexOf('fullscreen-page')>=0&&e.className.indexOf('hidden')<0){handleBack();return '1';}" +
                "return '0';})()",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if (!"\"1\"".equals(value)) MainActivity.super.onBackPressed();
                    }
                });
    }
}
