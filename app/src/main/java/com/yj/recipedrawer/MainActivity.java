package com.yj.recipedrawer;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Locale;

/**
 * 화면은 assets/index.html(WebView)로 그리고,
 * 네트워크·저장·사진·음성·공유는 이 네이티브 코드가 맡는다.
 */
public class MainActivity extends Activity {

    private static final int REQ_FILE = 101;
    private static final int REQ_VOICE = 102;

    private WebView web;
    private SharedPreferences prefs;
    private volatile String pendingShare = null;
    private volatile boolean pageReady = false;
    private volatile boolean watchClipboard = false;
    private ValueCallback<Uri[]> fileCallback = null;
    private String certSha1 = null;
    private OnDeviceAi ai;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("recipe_drawer", Context.MODE_PRIVATE);
        getWindow().setStatusBarColor(Color.parseColor("#FAF7F2"));
        if (Build.VERSION.SDK_INT >= 23) {
            getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setTextZoom(100);
        web.addJavascriptInterface(new Bridge(), "Android");
        ai = new OnDeviceAi(new OnDeviceAi.Listener() {
            @Override
            public void onStatus(String status) {
                js("window.onAiStatus && window.onAiStatus(" + JSONObject.quote(status) + ")");
            }

            @Override
            public void onDownload(String state, long bytes) {
                js("window.onAiDownload && window.onAiDownload(" + JSONObject.quote(state) + "," + bytes + ")");
            }

            @Override
            public void onResult(String id, boolean ok, String text) {
                js("window.onAi && window.onAi(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(text) + ")");
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("image/*");
                    startActivityForResult(Intent.createChooser(i, "사진 선택"), REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String u = request.getUrl().toString();
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    openExternal(u);
                    return true;
                }
                return false;
            }
        });
        // 상태바·내비게이션바·키보드 영역을 피해서 화면을 그린다 (Android 15 전체 화면 대응)
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#FAF7F2"));
        root.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.ime());
                top = i.top;
                bottom = i.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(0, top, 0, bottom);
            return insets;
        });
        setContentView(root);

        captureShare(getIntent());
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        captureShare(intent);
        if (pageReady) deliverShare();
    }

    private void captureShare(Intent intent) {
        if (intent == null) return;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (text != null && !text.trim().isEmpty()) pendingShare = text;
        }
    }

    private void deliverShare() {
        final String s = pendingShare;
        if (s == null) return;
        pendingShare = null;
        js("window.onShared && window.onShared(" + JSONObject.quote(s) + ")");
    }

    private void js(final String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    private void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception ignored) {
        }
    }

    /** 키 발급 페이지에 다녀온 뒤 앱으로 돌아오면 클립보드를 확인한다 */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && watchClipboard) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                    if (t != null) js("window.onClipboard && window.onClipboard(" + JSONObject.quote(t.toString()) + ")");
                }
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE) {
            if (fileCallback != null) {
                Uri[] result = null;
                if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
                fileCallback.onReceiveValue(result);
                fileCallback = null;
            }
        } else if (requestCode == REQ_VOICE) {
            String text = "";
            if (resultCode == RESULT_OK && data != null) {
                ArrayList<String> list = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (list != null && !list.isEmpty()) text = list.get(0);
            }
            js("window.onVoice && window.onVoice(" + JSONObject.quote(text) + ")");
        }
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.onBack ? window.onBack() : false", value -> {
            if (!"true".equals(value)) MainActivity.super.onBackPressed();
        });
    }

    /** 앱 서명의 SHA-1 (안드로이드 앱으로 제한한 구글 API 키에 필요) */
    private String getCertSha1() {
        if (certSha1 != null) return certSha1;
        try {
            Signature[] sigs;
            if (Build.VERSION.SDK_INT >= 28) {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
                sigs = pi.signingInfo.getApkContentsSigners();
            } else {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_SIGNATURES);
                sigs = pi.signatures;
            }
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(sigs[0].toByteArray());
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.US, "%02X", b));
            certSha1 = sb.toString();
        } catch (Exception e) {
            certSha1 = "";
        }
        return certSha1;
    }

    private File imgDir() {
        File d = new File(getFilesDir(), "img");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String safeName(String s) {
        return s == null ? "x" : s.replaceAll("[^A-Za-z0-9_-]", "");
    }

    /** 화면(JavaScript)에서 window.Android.xxx() 로 부르는 함수들 */
    private class Bridge {

        @JavascriptInterface
        public String takeShared() {
            pageReady = true;
            String s = pendingShare;
            pendingShare = null;
            return s == null ? "" : s;
        }

        @JavascriptInterface
        public String load(String key) {
            return prefs.getString(key, "");
        }

        @JavascriptInterface
        public void save(String key, String value) {
            prefs.edit().putString(key, value).apply();
        }

        @JavascriptInterface
        public void openUrl(String url) {
            if (url != null && url.startsWith("https://")) openExternal(url);
        }

        @JavascriptInterface
        public void copy(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("레시피", text));
            });
        }

        @JavascriptInterface
        public void shareText(String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(i, "보내기"));
            });
        }

        /** PNG(base64)를 임시 파일로 만들어 이미지로 공유 */
        @JavascriptInterface
        public boolean shareImage(String base64png, String text) {
            try {
                File dir = new File(getCacheDir(), "share");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, "recipe.png");
                try (FileOutputStream fo = new FileOutputStream(f)) {
                    fo.write(Base64.decode(base64png, Base64.DEFAULT));
                }
                final Uri uri = Uri.parse("content://" + ShareProvider.AUTHORITY + "/recipe.png");
                runOnUiThread(() -> {
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType("image/png");
                    i.putExtra(Intent.EXTRA_STREAM, uri);
                    if (text != null && !text.isEmpty()) i.putExtra(Intent.EXTRA_TEXT, text);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "보내기"));
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 사진(base64 JPEG)을 앱 저장소에 저장하고 file:// 주소를 돌려준다 */
        @JavascriptInterface
        public String saveImage(String id, String base64jpg) {
            try {
                File f = new File(imgDir(), safeName(id) + "_" + System.currentTimeMillis() + ".jpg");
                try (FileOutputStream fo = new FileOutputStream(f)) {
                    fo.write(Base64.decode(base64jpg, Base64.DEFAULT));
                }
                return "file://" + f.getAbsolutePath();
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void deleteImage(String fileUrl) {
            try {
                if (fileUrl != null && fileUrl.startsWith("file://")) {
                    File f = new File(fileUrl.substring(7));
                    if (f.getAbsolutePath().startsWith(imgDir().getAbsolutePath())) f.delete();
                }
            } catch (Exception ignored) {
            }
        }

        /** 저장된 사진을 base64로 읽기 (AI에 보낼 때) */
        @JavascriptInterface
        public String readImage(String fileUrl) {
            try {
                File f = new File(fileUrl.substring(7));
                try (InputStream in = new java.io.FileInputStream(f)) {
                    return Base64.encodeToString(readBytes(in), Base64.NO_WRAP);
                }
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void startVoice() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR");
                    i.putExtra(RecognizerIntent.EXTRA_PROMPT, "말씀하세요");
                    startActivityForResult(i, REQ_VOICE);
                } catch (Exception e) {
                    js("window.onVoice && window.onVoice(null)");
                }
            });
        }

        /** 클립보드 글자 읽기 (+ 메뉴의 링크 자동 감지, 붙여넣기 버튼) */
        @JavascriptInterface
        public String readClipboard() {
            final String[] out = {""};
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                        CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(MainActivity.this);
                        if (t != null) out[0] = t.toString();
                    }
                } catch (Exception ignored) {
                }
                latch.countDown();
            });
            try {
                latch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
            }
            return out[0];
        }

        /** 폰 내장 AI: 상태 확인 → window.onAiStatus(status) */
        @JavascriptInterface
        public void aiCheck() {
            ai.checkStatus();
        }

        /** 폰 내장 AI 모델 내려받기 → window.onAiDownload(state, bytes) */
        @JavascriptInterface
        public void aiDownload() {
            ai.download();
        }

        /** 폰 내장 AI로 정리 → window.onAi(id, ok, text). image 는 base64 JPEG 또는 빈 문자열 */
        @JavascriptInterface
        public void aiGenerate(String id, String prompt, String image) {
            ai.generate(id, prompt, image);
        }

        /** 키 발급 페이지에서 돌아올 때 클립보드 확인을 켜고 끈다 */
        @JavascriptInterface
        public void watchClipboard(boolean on) {
            watchClipboard = on;
        }

        /**
         * HTTP 요청. 결과는 window.onHttp(id, status, body) 로 돌려준다. status 0 = 네트워크 오류.
         */
        @JavascriptInterface
        public void http(final String id, final String method, final String url, final String body, final String apiKey) {
            new Thread(() -> {
                int status = 0;
                String result;
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setRequestMethod(method);
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(300000); // 영상 분석은 오래 걸릴 수 있음
                    c.setRequestProperty("Accept", "application/json");
                    // 새 형식(AQ.)·옛 형식(AIza) 키 모두 헤더로 보낸다
                    if (apiKey != null && !apiKey.isEmpty()) c.setRequestProperty("x-goog-api-key", apiKey);
                    // 안드로이드 앱으로 제한한 키를 위해 앱 정보도 함께 보낸다
                    if (url.startsWith("https://www.youtube.com/")) {
                        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
                        c.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9");
                        c.setRequestProperty("Accept", "text/html,application/json;q=0.9,*/*;q=0.8");
                        c.setRequestProperty("Cookie", "CONSENT=YES+1");
                    }
                    if (url.startsWith("https://www.googleapis.com/")) {
                        c.setRequestProperty("X-Android-Package", getPackageName());
                        c.setRequestProperty("X-Android-Cert", getCertSha1());
                    }
                    if (body != null && !body.isEmpty()) {
                        c.setDoOutput(true);
                        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                        try (OutputStream os = c.getOutputStream()) {
                            os.write(body.getBytes(StandardCharsets.UTF_8));
                        }
                    }
                    status = c.getResponseCode();
                    InputStream is = status >= 400 ? c.getErrorStream() : c.getInputStream();
                    result = is == null ? "" : new String(readBytes(is), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    result = String.valueOf(e.getMessage());
                } finally {
                    if (c != null) c.disconnect();
                }
                js("window.onHttp(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(result) + ")");
            }).start();
        }
    }

    private static byte[] readBytes(InputStream is) throws Exception {
        try (InputStream in = is) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }
}
