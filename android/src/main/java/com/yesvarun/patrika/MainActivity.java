package com.yesvarun.patrika;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Patrika as an Android app. The whole web app and the PDF engine (pdf.js) are packed inside the
 * APK (src/main/assets) and served from https://appassets.androidplatform.net, so it opens offline;
 * only Gemini (AI reflow) and web fonts need the internet.
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String START_URL = "https://" + HOST + "/assets/index.html";
    static final int REQ_FILE = 11, REQ_NOTIF = 12;

    private WebView web;
    private FrameLayout root;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private ValueCallback<Uri[]> fileCallback;
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean pageReady;
    private String pendingShareName;      // a PDF opened/shared from another app, waiting for the page
    private PowerManager.WakeLock cpuLock;
    private boolean busy, askedNotif;

    private static final Map<String, String> MIME = new HashMap<>();
    static {
        MIME.put("html", "text/html"); MIME.put("js", "text/javascript"); MIME.put("mjs", "text/javascript");
        MIME.put("css", "text/css"); MIME.put("json", "application/json"); MIME.put("webmanifest", "application/manifest+json");
        MIME.put("svg", "image/svg+xml"); MIME.put("png", "image/png"); MIME.put("jpg", "image/jpeg");
        MIME.put("wasm", "application/wasm"); MIME.put("pdf", "application/pdf");
        MIME.put("ttf", "font/ttf"); MIME.put("otf", "font/otf"); MIME.put("woff2", "font/woff2");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        // Newer Android draws apps behind the status and navigation bars: pad the page clear of them.
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFFF8F5EE);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                    v.setPadding(i.left, i.top, i.right, i.bottom);
                } else {
                    v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                            insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
                }
                return insets;
            }
        });

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(false);
        s.setAllowFileAccess(false);
        s.setTextZoom(100); // the app has its own text-size setting

        web.addJavascriptInterface(new AppBridge(), "AndroidApp");
        web.addJavascriptInterface(new TtsBridge(), "AndroidTTS");

        boolean injected = false;
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(web, POLYFILL, Collections.singleton("*"));
                injected = true;
            }
        } catch (Throwable ignored) {
        }
        final boolean lateInject = !injected;

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return serve(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (HOST.equals(uri.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri)); // e.g. aistudio.google.com opens in the browser
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                pageReady = false;
                if (lateInject) view.evaluateJavascript(POLYFILL, null);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                deliverShare();
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("application/pdf");
                try {
                    startActivityForResult(pick, REQ_FILE);
                } catch (Exception e) {
                    try {
                        startActivityForResult(params.createIntent(), REQ_FILE);
                    } catch (Exception e2) {
                        fileCallback = null;
                        callback.onReceiveValue(null);
                        return false;
                    }
                }
                return true;
            }
        });

        try {
            tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    ttsReady = status == TextToSpeech.SUCCESS;
                    if (ttsReady) tts.setOnUtteranceProgressListener(ttsListener);
                }
            });
        } catch (Exception ignored) {
        }

        handleIntent(getIntent());
        web.loadUrl(START_URL);
        if (getIntent() != null && getIntent().getBooleanExtra("selftest", false)) runSelfTest();
    }

    // ---------------------------------------------------------------
    // Serving the app from the APK (and a shared PDF from app storage)
    // ---------------------------------------------------------------

    private WebResourceResponse serve(Uri url) {
        if (!HOST.equals(url.getHost())) return null;
        String path = url.getPath();
        if (path == null) return null;
        try {
            InputStream in;
            if (path.startsWith("/assets/")) {
                in = getAssets().open(path.substring("/assets/".length()));
            } else if (path.equals("/shared/current.pdf")) {
                in = new FileInputStream(new File(sharedDir(), "current.pdf"));
            } else {
                return null;
            }
            String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            String mime = MIME.containsKey(ext) ? MIME.get(ext) : "application/octet-stream";
            WebResourceResponse r = new WebResourceResponse(mime, mime.startsWith("text/") ? "utf-8" : null, in);
            Map<String, String> h = new HashMap<>();
            h.put("Access-Control-Allow-Origin", "*");
            h.put("Cache-Control", "no-cache");
            r.setResponseHeaders(h);
            return r;
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null);
        }
    }

    private File sharedDir() {
        File d = new File(getCacheDir(), "shared");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    // ---------------------------------------------------------------
    // "Open with" / "Share to" Patrika
    // ---------------------------------------------------------------

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) uri = intent.getData();
        else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            if (Build.VERSION.SDK_INT >= 33) uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            else uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        String testName = intent.getStringExtra("selftest_share"); // emulator check: file already in place
        if (uri == null && testName != null) {
            pendingShareName = testName;
            deliverShare();
            return;
        }
        if (uri == null) return;
        final Uri src = uri;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String name = displayName(src);
                try (InputStream in = getContentResolver().openInputStream(src);
                     OutputStream out = new FileOutputStream(new File(sharedDir(), "current.pdf"))) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } catch (Exception e) {
                    Log.w("Patrika", "could not read shared PDF", e);
                    return;
                }
                final String fname = name;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        pendingShareName = fname;
                        deliverShare();
                    }
                });
            }
        }).start();
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) {
        }
        if (name == null) name = uri.getLastPathSegment();
        if (name == null || name.isEmpty()) name = "magazine.pdf";
        if (!name.toLowerCase(Locale.ROOT).endsWith(".pdf")) name += ".pdf";
        return name;
    }

    // Hands the PDF to the page exactly as if it had been picked with "Choose PDF".
    private void deliverShare() {
        if (!pageReady || pendingShareName == null) return;
        String name = JSONObject.quote(pendingShareName);
        pendingShareName = null;
        web.evaluateJavascript("(function(n){var t=0;(function go(){"
                + "var inp=document.getElementById('file');"
                + "if(!window.__patrika||!inp){if(++t<80)setTimeout(go,250);return;}"
                + "fetch('/shared/current.pdf?t='+Date.now()).then(function(r){if(!r.ok)throw new Error('HTTP '+r.status);return r.blob();})"
                + ".then(function(b){var f=new File([b],n,{type:'application/pdf'});var d=new DataTransfer();d.items.add(f);"
                + "inp.files=d.files;inp.dispatchEvent(new Event('change',{bubbles:true}));})"
                + ".catch(function(e){console.error('Patrika share: '+e);});})();})(" + name + ")", null);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILE || fileCallback == null) return;
        fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
        fileCallback = null;
    }

    // ---------------------------------------------------------------
    // Page <-> app bridge: keep working while converting, status bar colour
    // ---------------------------------------------------------------

    private class AppBridge {
        @JavascriptInterface
        public void busy(final boolean on) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    setBusy(on);
                }
            });
        }

        @JavascriptInterface
        public void setBar(final String color) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    applyBar(color);
                }
            });
        }
    }

    private void setBusy(boolean on) {
        if (on == busy) return;
        busy = on;
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (cpuLock == null) cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Patrika:convert");
                if (!cpuLock.isHeld()) cpuLock.acquire(4 * 60 * 60 * 1000L);
            } catch (Exception ignored) {
            }
            if (Build.VERSION.SDK_INT >= 33 && !askedNotif
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                askedNotif = true;
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
            try {
                startForegroundService(new Intent(this, ConvertService.class));
            } catch (Exception ignored) { // not allowed from the background: conversion still runs while the app is open
            }
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            try {
                if (cpuLock != null && cpuLock.isHeld()) cpuLock.release();
            } catch (Exception ignored) {
            }
            try {
                stopService(new Intent(this, ConvertService.class));
            } catch (Exception ignored) {
            }
        }
    }

    private void applyBar(String color) {
        int c;
        try {
            c = Color.parseColor(color.trim());
        } catch (Exception e) {
            return;
        }
        root.setBackgroundColor(c);
        boolean light = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) > 150;
        if (Build.VERSION.SDK_INT < 35) {
            getWindow().setStatusBarColor(c);
            getWindow().setNavigationBarColor(c);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ic = getWindow().getInsetsController();
            if (ic != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ic.setSystemBarsAppearance(light ? mask : 0, mask);
            }
        } else {
            View d = getWindow().getDecorView();
            int f = d.getSystemUiVisibility();
            f = light ? (f | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
                    : (f & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            d.setSystemUiVisibility(f);
        }
    }

    // ---------------------------------------------------------------
    // Read aloud: the page's speechSynthesis -> Android text-to-speech
    // ---------------------------------------------------------------

    private class TtsBridge {
        @JavascriptInterface
        public void speak(final String text, final String language, final double rate, final String id) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (tts == null || !ttsReady || text == null || text.isEmpty()) {
                        emitTts("error", id);
                        return;
                    }
                    try {
                        if (language != null && !language.isEmpty()) {
                            int r = tts.setLanguage(Locale.forLanguageTag(language));
                            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                                String base = language.split("-")[0];
                                tts.setLanguage(new Locale(base));
                            }
                        }
                        tts.setSpeechRate(rate > 0 ? (float) rate : 1f);
                        if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) emitTts("error", id);
                    } catch (Exception e) {
                        emitTts("error", id);
                    }
                }
            });
        }

        @JavascriptInterface
        public void stop() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (tts != null && ttsReady) tts.stop();
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }

    private final UtteranceProgressListener ttsListener = new UtteranceProgressListener() {
        @Override
        public void onStart(String id) {
            emitTts("start", id);
        }

        @Override
        public void onDone(String id) {
            emitTts("end", id);
        }

        @Override
        public void onError(String id) {
            emitTts("error", id);
        }
    };

    private void emitTts(final String type, final String id) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (web != null) web.evaluateJavascript("window.__pkTTS&&window.__pkTTS('" + type + "',"
                        + JSONObject.quote(id == null ? "" : id) + ")", null);
            }
        });
    }

    // ---------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    // Note: the web view is deliberately NOT paused in onPause, so a conversion keeps going
    // while you use other apps (the foreground service keeps the app alive meanwhile).

    @Override
    protected void onDestroy() {
        setBusy(false);
        handler.removeCallbacksAndMessages(null);
        if (tts != null) {
            try {
                tts.shutdown();
            } catch (Exception ignored) {
            }
        }
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    // Automated build check in the emulator (never used in normal runs).
    private void runSelfTest() {
        Log.i("PatrikaSelfTest", "APP_STARTED");
        final String probe = "(function(){try{var R=window.__patrika&&window.__patrika.R;"
                + "return 'boot='+(!!window.__patrika)+' sheet='+!!document.querySelector('#shImp.on')"
                + "+' arts='+(R?R.arts.length:-1)+' done='+(R&&R.mag?R.mag.done:-1)"
                + "+' text='+(document.querySelector('#pane .art')?document.querySelector('#pane .art').textContent.length:0)"
                + "+' err='+(document.getElementById('toast')?document.getElementById('toast').textContent:'');}catch(e){return 'ERR '+e;}})()";
        final android.webkit.ValueCallback<String> log = new android.webkit.ValueCallback<String>() {
            @Override
            public void onReceiveValue(String v) {
                Log.i("PatrikaSelfTest", "PAGE " + v);
            }
        };
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript(probe, log);
                web.evaluateJavascript("(function(){var q=document.querySelector('input[name=imode][value=quick]');"
                        + "if(q)q.checked=true;var g=document.getElementById('iGo');if(g)g.click();return 'clicked='+!!g;})()", log);
            }
        }, 30000);
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript(probe, log);
            }
        }, 75000);
    }

    private static final String POLYFILL =
            "(function(){"
                    + "if(window.__pkApp)return;window.__pkApp=1;"
                    // pdf.js is packed inside the APK
                    + "window.PDFJS_BASE='https://" + HOST + "/assets/pdfjs/';"
                    // no service worker inside the app (everything is already local)
                    + "try{Object.defineProperty(navigator,'serviceWorker',{configurable:true,value:{register:function(){return Promise.reject(new Error('not needed in the app'));}}});}catch(e){}"
                    + "if(window.AndroidApp){"
                    // screen wake lock -> keep converting (screen on while open, foreground service when not)
                    + "var wl={request:function(){AndroidApp.busy(true);var s={released:false,addEventListener:function(){},removeEventListener:function(){},"
                    + "release:function(){if(!s.released){s.released=true;AndroidApp.busy(false);}return Promise.resolve();}};return Promise.resolve(s);}};"
                    + "try{Object.defineProperty(navigator,'wakeLock',{configurable:true,value:wl});}catch(e){}"
                    // status/navigation bar follow the reading theme
                    + "var last='';function bar(){var m=document.querySelector('meta[name=theme-color]');if(m&&m.content&&m.content!==last){last=m.content;AndroidApp.setBar(m.content);}}"
                    + "document.addEventListener('DOMContentLoaded',function(){bar();try{new MutationObserver(bar).observe(document.head,{subtree:true,attributes:true,attributeFilter:['content']});}catch(e){}});"
                    + "}"
                    // read aloud
                    + "if(window.AndroidTTS){"
                    + "var cur=null,seq=0;"
                    + "function U(t){this.text=t||'';this.lang='';this.rate=1;this.pitch=1;this.volume=1;this.voice=null;"
                    + "this.onstart=null;this.onend=null;this.onerror=null;}"
                    + "var synth={speaking:false,pending:false,paused:false,"
                    + "speak:function(u){cur=u;u._id='u'+(++seq);synth.speaking=true;"
                    + "AndroidTTS.speak(String(u.text||''),String(u.lang||''),+u.rate||1,u._id);},"
                    + "cancel:function(){cur=null;synth.speaking=false;AndroidTTS.stop();},"
                    + "pause:function(){},resume:function(){},getVoices:function(){return [];},"
                    + "addEventListener:function(){},removeEventListener:function(){}};"
                    + "window.__pkTTS=function(type,id){var u=cur;if(!u||u._id!==id)return;"
                    + "if(type==='start'){if(typeof u.onstart==='function')u.onstart({type:'start',utterance:u});return;}"
                    + "cur=null;synth.speaking=false;"
                    + "var h=type==='error'?u.onerror:u.onend;"
                    + "if(typeof h==='function')h({type:type,utterance:u,error:'synthesis-failed'});};"
                    + "try{Object.defineProperty(window,'speechSynthesis',{value:synth,configurable:true,writable:true});}"
                    + "catch(e){try{window.speechSynthesis=synth;}catch(e2){}}"
                    + "window.SpeechSynthesisUtterance=U;"
                    + "}"
                    + "})();";
}
