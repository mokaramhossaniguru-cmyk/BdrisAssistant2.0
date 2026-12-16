package com.bdris.assistant;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

public class MainActivity extends AppCompatActivity {

    private static final String DEFAULT_URL = "https://bdris.gov.bd/br/correction";
    private static final String PREFS_NAME = "bdris_ext_prefs";
    private static final int MAX_DOC_BYTES = 5 * 1024 * 1024;

    private WebView webView;
    private WebView panel;
    private boolean busy;
    private volatile String currentUrl = "";
    private EditText etUrl;
    private ProgressBar progressBar;
    private ValueCallback<Uri[]> filePathCallback;
    private String extensionScriptCache = "";
    private SharedPreferences prefs;

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (filePathCallback == null) return;
                Uri[] results = null;
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    String dataString = result.getData().getDataString();
                    if (dataString != null) {
                        results = new Uri[]{Uri.parse(dataString)};
                    } else if (result.getData().getClipData() != null) {
                        int count = result.getData().getClipData().getItemCount();
                        results = new Uri[count];
                        for (int i = 0; i < count; i++) {
                            results[i] = result.getData().getClipData().getItemAt(i).getUri();
                        }
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            });

    private final ActivityResultLauncher<Intent> docPickerLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                Uri uri = result.getData().getData();
                if (uri == null) return;
                try {
                    getContentResolver().takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {
                }
                String name = getFileName(uri);
                String mime = getContentResolver().getType(uri);
                if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
                long size = copyUriToSavedDoc(uri);
                if (size > 0) {
                    prefs.edit()
                            .putString("doc_uri", uri.toString())
                            .putString("doc_name", name)
                            .putString("doc_mime", mime)
                            .putLong("doc_size", size)
                            .apply();
                    if (panel != null) {
                        panel.evaluateJavascript("window.__onDocChanged&&window.__onDocChanged()", null);
                    }
                    Toast.makeText(this, "ডকুমেন্ট সংরক্ষিত হয়েছে: " + name, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "ডকুমেন্ট পড়া যায়নি", Toast.LENGTH_SHORT).show();
                }
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        webView = findViewById(R.id.webView);
        etUrl = findViewById(R.id.etUrl);
        progressBar = findViewById(R.id.progressBar);
        Button btnBack = findViewById(R.id.btnBack);
        Button btnGo = findViewById(R.id.btnGo);
        Button btnExtension = findViewById(R.id.btnExtension);

        extensionScriptCache = readAssetFile("extension/content.js");

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportMultipleWindows(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) return false;
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    etUrl.setText(uri.toString());
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                etUrl.setText(url);
                progressBar.setVisibility(View.VISIBLE);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                etUrl.setText(url);
                progressBar.setVisibility(View.GONE);
                injectExtensionBridge();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progressBar.setProgress(newProgress);
                if (newProgress >= 100) {
                    progressBar.setVisibility(View.GONE);
                }
            }

            @Override
            public boolean onShowFileChooser(
                    WebView webView,
                    ValueCallback<Uri[]> filePathCallback,
                    FileChooserParams fileChooserParams) {
                if (MainActivity.this.filePathCallback != null) {
                    MainActivity.this.filePathCallback.onReceiveValue(null);
                }
                if (prefs.getBoolean("doc_auto_pick", false)) {
                    String savedUriStr = prefs.getString("doc_uri", "");
                    if (!savedUriStr.isEmpty()) {
                        Uri savedUri = Uri.parse(savedUriStr);
                        if (canReadUri(savedUri)) {
                            filePathCallback.onReceiveValue(new Uri[]{savedUri});
                            Toast.makeText(
                                    MainActivity.this,
                                    "সংরক্ষিত ডকুমেন্ট যুক্ত হয়েছে: " + prefs.getString("doc_name", ""),
                                    Toast.LENGTH_SHORT
                            ).show();
                            return true;
                        }
                    }
                }
                MainActivity.this.filePathCallback = filePathCallback;
                Intent intent = fileChooserParams.createIntent();
                try {
                    fileChooserLauncher.launch(intent);
                    return true;
                } catch (Exception e) {
                    MainActivity.this.filePathCallback = null;
                    Toast.makeText(MainActivity.this, "ফাইল পিকার খোলা যাচ্ছে না", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });

        btnBack.setOnClickListener(v -> {
            if (webView.canGoBack()) {
                webView.goBack();
            }
        });

        btnGo.setOnClickListener(v -> loadEnteredUrl());

        etUrl.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                loadEnteredUrl();
                return true;
            }
            return false;
        });

        btnExtension.setOnClickListener(v -> showExtensionDialog());

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (panel != null && panel.getVisibility() == View.VISIBLE) {
                    panel.setVisibility(View.GONE);
                } else if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });

        etUrl.setText(DEFAULT_URL);
        webView.loadUrl(DEFAULT_URL);
    }

    private String getFileName(Uri uri) {
        String name = "document";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null) {
                    name = c.getString(idx);
                }
            }
        } catch (Exception ignored) {
        }
        return name;
    }

    private long copyUriToSavedDoc(Uri uri) {
        File out = new File(getFilesDir(), "saved_doc");
        long total = 0;
        try (InputStream is = getContentResolver().openInputStream(uri);
             FileOutputStream fos = new FileOutputStream(out)) {
            if (is == null) return -1;
            byte[] buf = new byte[8192];
            int len;
            while ((len = is.read(buf)) != -1) {
                fos.write(buf, 0, len);
                total += len;
            }
            return total;
        } catch (Exception e) {
            return -1;
        }
    }

    private boolean canReadUri(Uri uri) {
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            return is != null;
        } catch (Exception e) {
            return false;
        }
    }

    private String buildDocAssignJs() {
        File f = new File(getFilesDir(), "saved_doc");
        if (!f.exists() || f.length() <= 0 || f.length() > MAX_DOC_BYTES) {
            return "window.__bdrisDoc=null;";
        }
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = fis.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            String name = prefs.getString("doc_name", "document");
            String mime = prefs.getString("doc_mime", "application/octet-stream");
            return "window.__bdrisDoc={name:" + JSONObject.quote(name)
                    + ",type:" + JSONObject.quote(mime)
                    + ",b64:" + JSONObject.quote(b64) + "};";
        } catch (Exception e) {
            return "window.__bdrisDoc=null;";
        }
    }

    private void loadEnteredUrl() {
        String raw = etUrl.getText().toString().trim();
        if (raw.isEmpty()) return;
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
            raw = "https://" + raw;
        }
        webView.loadUrl(raw);
    }

    private boolean isBdrisPage() {
        String url = webView.getUrl();
        if (url == null) return false;
        Uri uri = Uri.parse(url);
        return "https".equals(uri.getScheme())
                && ("bdris.gov.bd".equals(uri.getHost()) || "www.bdris.gov.bd".equals(uri.getHost()));
    }

    private void injectExtensionBridge() {
        if (!isBdrisPage()) return;
        webView.evaluateJavascript("if(!window.__l){" + extensionScriptCache + "}", null);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void showExtensionDialog() {
        currentUrl = webView.getUrl() == null ? "" : webView.getUrl();
        if (panel == null) {
            panel = new WebView(this);
            WebSettings pSettings = panel.getSettings();
            pSettings.setJavaScriptEnabled(true);
            pSettings.setDomStorageEnabled(true);
            pSettings.setAllowFileAccess(false);
            pSettings.setAllowContentAccess(false);
            panel.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    String u = request.getUrl().toString();
                    return !u.startsWith("file:///android_asset/extension/");
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    super.onPageFinished(view, url);
                    view.evaluateJavascript("window.__onShow&&window.__onShow()", null);
                }
            });
            panel.addJavascriptInterface(new Bridge(), "App");
            panel.loadUrl("file:///android_asset/extension/popup.html");
            addContentView(panel, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            ));
        } else {
            panel.setVisibility(View.VISIBLE);
            panel.evaluateJavascript("window.__onShow&&window.__onShow()", null);
        }
    }

    private class Bridge {
        @JavascriptInterface
        public String url() {
            return currentUrl;
        }

        @JavascriptInterface
        public String load() {
            return prefs.getString("store", "{}");
        }

        @JavascriptInterface
        public void save(String json) {
            prefs.edit().putString("store", json).apply();
        }

        @JavascriptInterface
        public void pickDoc() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try {
                    docPickerLauncher.launch(intent);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "ডকুমেন্ট পিকার খোলা যাচ্ছে না", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void clearDoc() {
            prefs.edit()
                    .remove("doc_uri")
                    .remove("doc_name")
                    .remove("doc_mime")
                    .remove("doc_size")
                    .apply();
            File f = new File(getFilesDir(), "saved_doc");
            if (f.exists()) f.delete();
        }

        @JavascriptInterface
        public String getDocInfo() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("name", prefs.getString("doc_name", ""));
                obj.put("size", prefs.getLong("doc_size", 0));
                obj.put("autoPick", prefs.getBoolean("doc_auto_pick", false));
            } catch (JSONException ignored) {
            }
            return obj.toString();
        }

        @JavascriptInterface
        public void setDocAutoPick(boolean enabled) {
            prefs.edit().putBoolean("doc_auto_pick", enabled).apply();
        }

        @JavascriptInterface
        public void close() {
            runOnUiThread(() -> {
                if (panel != null) {
                    panel.setVisibility(View.GONE);
                }
            });
        }

        @JavascriptInterface
        public void send(String message) {
            runOnUiThread(() -> {
                if (!isBdrisPage() || busy) {
                    reply("null");
                    return;
                }
                final String msg;
                final boolean wantDoc;
                try {
                    JSONObject req = new JSONObject(message);
                    msg = req.toString();
                    wantDoc = req.optBoolean("autoDoc", false)
                            || "attachDoc".equals(req.optString("action"));
                } catch (JSONException e) {
                    reply("null");
                    return;
                }
                busy = true;
                injectExtensionBridge();
                String docJs = wantDoc ? buildDocAssignJs() : "window.__bdrisDoc=null;";
                webView.evaluateJavascript(
                        docJs + "window.__r=null;"
                                + "(function(){if(typeof window.__l==='function'){"
                                + "window.__l(" + msg + ",null,function(r){window.__r=(r===undefined?null:r);});"
                                + "return 'ok';"
                                + "}return 'no_listener';})()",
                        res -> {
                            if ("\"ok\"".equals(res)) {
                                poll(0);
                            } else {
                                busy = false;
                                reply("null");
                            }
                        }
                );
            });
        }
    }

    private void reply(String value) {
        if (panel != null && !isFinishing() && !isDestroyed()) {
            panel.evaluateJavascript("window.__done&&window.__done(" + value + ")", null);
        }
    }

    private void poll(int tries) {
        if (isFinishing() || isDestroyed()) {
            busy = false;
            return;
        }
        webView.evaluateJavascript("window.__r", value -> {
            if ((value != null && !"null".equals(value)) || tries > 60) {
                busy = false;
                reply(value == null ? "null" : value);
            } else {
                webView.postDelayed(() -> poll(tries + 1), 500);
            }
        });
    }

    private String readAssetFile(String path) {
        StringBuilder sb = new StringBuilder();
        try (InputStream is = getAssets().open(path);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append("\n");
            }
        } catch (IOException ignored) {
        }
        return sb.toString();
    }

    @Override
    protected void onDestroy() {
        if (panel != null) {
            panel.removeJavascriptInterface("App");
            panel.destroy();
            panel = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
