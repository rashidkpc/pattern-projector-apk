package com.magcubic.patternprojector;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Iterator;

public class MainActivity extends Activity {
    private static final String TAG = "PatternProjector";
    private static final int REQ_FILE = 100;
    private static final int MAX_INJECT_ATTEMPTS = 15;
    private static final long MIRROR_INTERVAL_MS = 2000;

    private static final String MIRROR_JS =
            "(function(){try{var o={};for(var i=0;i<localStorage.length;i++){"
                    + "var k=localStorage.key(i);o[k]=localStorage.getItem(k);}"
                    + "return JSON.stringify(o);}catch(e){return '';}})()";

    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private AssetServer server;
    private String calibrateUrl;
    private String pendingUploadUrl;
    private int injectAttempts;

    private SharedPreferences storePrefs;
    private volatile String lastStoreJson = "{}";
    private volatile long mirrorPauseUntil = 0;
    private Handler mirrorHandler;
    private Button autoButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUi();

        // Durable, origin-independent copy of the app's localStorage.
        storePrefs = getSharedPreferences("pp_storage", MODE_PRIVATE);
        lastStoreJson = storePrefs.getString("data", "{}");

        String startUrl;
        try {
            server = new AssetServer(getAssets(), new File(getFilesDir(), "uploads"));
            server.setOnUpload(new AssetServer.OnUpload() {
                @Override
                public void onUpload(final String urlPath) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            handleUploaded(urlPath);
                        }
                    });
                }
            });
            server.setOnAction(new AssetServer.OnAction() {
                @Override
                public void onAction(final String action, final String payload) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            handleAction(action, payload);
                        }
                    });
                }
            });
            server.setRestoreJson(lastStoreJson);
            int port = server.start();
            calibrateUrl = "http://127.0.0.1:" + port + "/en/calibrate/";
            startUrl = calibrateUrl;
            Log.i(TAG, "serving app at " + startUrl + " (LAN uploads on :" + port + "/upload)");
        } catch (Exception e) {
            Log.e(TAG, "asset server failed to start", e);
            startUrl = "https://www.patternprojector.com/calibrate";
        }

        web = new WebView(this);
        FrameLayout root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        autoButton = new Button(this);
        autoButton.setText("Auto-calibrate");
        autoButton.setAlpha(0.75f);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        blp.setMargins(0, 0, 24, 24);
        root.addView(autoButton, blp);
        autoButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                autoButton.setEnabled(false);
                autoButton.setText("Calibrating…");
                new AutoCalibrator(MainActivity.this).start();
            }
        });
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (pendingUploadUrl != null) {
                    injectAttempts = 0;
                    injectPending();
                }
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = cb;

                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType(params.getAcceptTypes() != null
                        && params.getAcceptTypes().length == 1
                        && params.getAcceptTypes()[0].length() > 0
                        ? params.getAcceptTypes()[0] : "*/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
                try {
                    startActivityForResult(Intent.createChooser(intent, "Select pattern"), REQ_FILE);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.loadUrl(startUrl);
        startMirror();
    }

    private void handleAction(String action, String payload) {
        if (web == null || server == null) {
            return;
        }
        if ("show-autocal".equals(action)) {
            String q = (payload == null || payload.isEmpty()) ? "" : ("?" + payload);
            web.loadUrl("http://127.0.0.1:" + server.getPort() + "/autocal" + q);
        } else if ("set-calibration".equals(action)
                && payload != null && payload.trim().startsWith("{")) {
            // Update the native mirror FIRST; on reload the bootstrap restores this
            // snapshot into localStorage, so it must already contain the new points.
            try {
                JSONObject s = new JSONObject(payload);
                JSONObject mirror;
                try {
                    mirror = new JSONObject(lastStoreJson);
                } catch (Exception e) {
                    mirror = new JSONObject();
                }
                if (s.has("points")) {
                    mirror.put("points", s.get("points").toString());
                }
                if (s.has("canvasSettings")) {
                    mirror.put("canvasSettings", s.get("canvasSettings").toString());
                }
                if (s.has("calibrationContext")) {
                    mirror.put("calibrationContext", s.get("calibrationContext").toString());
                }
                String merged = mirror.toString();
                lastStoreJson = merged;
                storePrefs.edit().putString("data", merged).commit();
                if (server != null) {
                    server.setRestoreJson(merged);
                }
                mirrorPauseUntil = System.currentTimeMillis() + 6000;
                Log.i(TAG, "set-calibration: mirror updated");
            } catch (Exception e) {
                Log.e(TAG, "set-calibration parse failed", e);
            }
            if (web != null && calibrateUrl != null) {
                web.loadUrl(calibrateUrl);
            }
        }
    }

    public String getStoreJson() {
        return lastStoreJson;
    }

    public void loadAutocal(String query) {
        if (web == null || server == null) {
            return;
        }
        final String url = "http://127.0.0.1:" + server.getPort() + "/autocal"
                + (query == null || query.isEmpty() ? "" : "?" + query);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null) {
                    web.loadUrl(url);
                }
            }
        });
    }

    public void applyCalibration(final String pointsJson) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("points", new JSONArray(pointsJson));
                    JSONObject cs;
                    try {
                        JSONObject mirror = new JSONObject(lastStoreJson);
                        cs = new JSONObject(mirror.optString("canvasSettings", "{}"));
                    } catch (Exception e) {
                        cs = new JSONObject();
                    }
                    cs.put("width", "12");
                    cs.put("height", "12");
                    cs.put("unitOfMeasure", "in");
                    payload.put("canvasSettings", cs);
                    JSONObject ctx = new JSONObject();
                    ctx.put("windowInnerWidth", 960);
                    ctx.put("windowInnerHeight", 540);
                    ctx.put("windowScreenTop", 0);
                    ctx.put("windowScreenLeft", 0);
                    ctx.put("devicePixelRatio", 2);
                    ctx.put("clientScreenTop", JSONObject.NULL);
                    ctx.put("clientScreenLeft", JSONObject.NULL);
                    ctx.put("fullScreen", false);
                    payload.put("calibrationContext", ctx);
                    handleAction("set-calibration", payload.toString());
                } catch (Exception e) {
                    Log.e(TAG, "applyCalibration failed", e);
                }
            }
        });
    }

    public void toast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    public void autoCalDone(final boolean ok) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (autoButton != null) {
                    autoButton.setEnabled(true);
                    autoButton.setText("Auto-calibrate");
                }
                if (!ok && web != null && calibrateUrl != null) {
                    // Don't leave the projector stuck on the white/black calibration page.
                    web.loadUrl(calibrateUrl);
                }
                Toast.makeText(MainActivity.this,
                        ok ? "Auto-calibrated" : "Auto-calibration failed", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void handleUploaded(String urlPath) {
        if (web == null || server == null) {
            return;
        }
        pendingUploadUrl = "http://127.0.0.1:" + server.getPort() + urlPath;
        injectAttempts = 0;
        String cur = web.getUrl();
        if (cur == null || !cur.contains("/calibrate")) {
            web.loadUrl(calibrateUrl);
        } else {
            injectPending();
        }
    }

    private void injectPending() {
        final String url = pendingUploadUrl;
        if (url == null || web == null) {
            return;
        }
        String cur = web.getUrl();
        if (cur == null || !cur.contains("/calibrate")) {
            // A navigation is in flight; onPageFinished will call us again.
            return;
        }

        String js = "(function(){"
                + "if(!window.__ppOpenUrl)return 'noapi';"
                + "if(!document.getElementById('pdfFile'))return 'noinput';"
                + "window.__ppOpenUrl(" + jsString(url) + ");"
                + "return 'started';"
                + "})()";

        web.evaluateJavascript(js, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                String r = value == null ? "" : value.replace("\"", "");
                if ("started".equals(r)) {
                    pendingUploadUrl = null;
                    injectAttempts = 0;
                    Log.i(TAG, "projecting uploaded file");
                } else if (injectAttempts++ < MAX_INJECT_ATTEMPTS) {
                    web.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            injectPending();
                        }
                    }, 800);
                } else {
                    Log.w(TAG, "gave up injecting upload (result=" + r + ")");
                    pendingUploadUrl = null;
                }
            }
        });
    }

    // ---- calibration persistence ---------------------------------------

    private void startMirror() {
        mirrorHandler = new Handler(Looper.getMainLooper());
        mirrorHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                mirrorOnce();
                if (mirrorHandler != null) {
                    mirrorHandler.postDelayed(this, MIRROR_INTERVAL_MS);
                }
            }
        }, 1500);
    }

    private void mirrorOnce() {
        // During an explicit set-calibration reload the WebView still briefly holds the
        // previous localStorage; don't let the poll overwrite the freshly-committed mirror.
        if (System.currentTimeMillis() < mirrorPauseUntil) {
            return;
        }
        if (web == null || !isLocalPage()) {
            return;
        }
        web.evaluateJavascript(MIRROR_JS, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                if (value == null || "null".equals(value) || "\"\"".equals(value)) {
                    return;
                }
                String json;
                try {
                    json = new JSONObject("{\"v\":" + value + "}").getString("v");
                } catch (Exception e) {
                    return;
                }
                if (json == null || json.isEmpty() || json.equals(lastStoreJson)) {
                    return;
                }
                lastStoreJson = json;
                // commit() (not apply) so it survives an abrupt reboot.
                storePrefs.edit().putString("data", json).commit();
                if (server != null) {
                    server.setRestoreJson(json);
                }
                logKeys(json);
            }
        });
    }

    private void logKeys(String json) {
        String keys = "";
        try {
            JSONObject o = new JSONObject(json);
            StringBuilder sb = new StringBuilder();
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(it.next());
            }
            keys = sb.toString();
        } catch (Exception ignored) {
        }
        Log.i(TAG, "saved calibration: " + json.length() + " bytes keys=[" + keys + "]");
    }

    private boolean isLocalPage() {
        String u = web == null ? null : web.getUrl();
        return u != null && u.startsWith("http://127.0.0.1:");
    }

    private static String jsString(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUi();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE) {
            if (filePathCallback == null) {
                return;
            }
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null && data.getDataString() != null) {
                results = new Uri[]{Uri.parse(data.getDataString())};
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (mirrorHandler != null) {
            mirrorHandler.removeCallbacksAndMessages(null);
            mirrorHandler = null;
        }
        if (server != null) {
            server.stop();
            server = null;
        }
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
