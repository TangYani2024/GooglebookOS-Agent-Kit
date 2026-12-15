package org.gbos.canvas;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final String BASE_URL = "http://127.0.0.1:7688/";

    private WebView webView;
    private boolean pageLoaded = false;
    private String pendingItemId = null;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#111318"));
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.addJavascriptInterface(new AndroidHost(), "AndroidHost");
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && ("127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost()))) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {}
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null && url.startsWith(BASE_URL)) {
                    pageLoaded = true;
                    if (pendingItemId != null) {
                        String id = pendingItemId;
                        pendingItemId = null;
                        dispatchOpenItem(id);
                    }
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    pageLoaded = false;
                    showReconnectPage();
                }
            }
        });

        pendingItemId = extractItemId(getIntent());
        loadHome();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String itemId = extractItemId(intent);
        if (itemId != null && !itemId.isEmpty()) {
            if (pageLoaded) {
                dispatchOpenItem(itemId);
            } else {
                pendingItemId = itemId;
                loadHome();
            }
        }
    }

    private String extractItemId(Intent intent) {
        if (intent == null) return null;
        return intent.getStringExtra("item_id");
    }

    private void loadHome() {
        String url = BASE_URL;
        if (pendingItemId != null && !pendingItemId.isEmpty()) {
            url = BASE_URL + "?id=" + Uri.encode(pendingItemId);
        }
        webView.loadUrl(url);
    }

    private void dispatchOpenItem(String itemId) {
        String js = "window.openItem && window.openItem(" + JSONObject.quote(itemId) + ");";
        webView.evaluateJavascript(js, null);
    }

    private void showReconnectPage() {
        String target = BASE_URL + (pendingItemId != null ? "?id=" + Uri.encode(pendingItemId) : "");
        String html = "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                + "<style>body{margin:0;height:100vh;display:flex;flex-direction:column;align-items:center;"
                + "justify-content:center;background:#111318;color:#e6edf3;font-family:sans-serif;text-align:center;}"
                + ".spinner{width:34px;height:34px;border:3px solid rgba(56,189,248,.22);border-top-color:#38bdf8;"
                + "border-radius:50%;animation:spin .9s linear infinite;margin-bottom:16px;}"
                + "@keyframes spin{to{transform:rotate(360deg)}}p{color:#8b95a7;font-size:13px;}</style></head>"
                + "<body><div class='spinner'></div><div style='font-size:16px;font-weight:600;'>正在连接 Agent Canvas服务…</div>"
                + "<p>127.0.0.1:7688 · 服务启动后将自动进入</p>"
                + "<script>async function check(){try{const r=await fetch('" + BASE_URL + "api/health',{cache:'no-store'});"
                + "if(r.ok){location.replace(" + JSONObject.quote(target) + ");return;}}catch(e){}setTimeout(check,1200);}check();</script>"
                + "</body></html>";
        webView.loadDataWithBaseURL(BASE_URL, html, "text/html", "utf-8", null);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private class AndroidHost {
        @JavascriptInterface
        public void copyText(String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Agent Canvas", text));
            }
        }
    }
}
