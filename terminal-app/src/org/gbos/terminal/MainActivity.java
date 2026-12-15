package org.gbos.terminal;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Lightweight 3-tab Android Desktop Terminal wrapping local loopback ttyd ports:
 *   - Tab 0: Agent  (http://127.0.0.1:7682 -> /usr/local/bin/agent-session)
 *   - Tab 1: Ubuntu (http://127.0.0.1:7681 -> /bin/bash -l)
 *   - Tab 2: Root   (http://127.0.0.1:7683 -> /usr/local/bin/host-sh)
 *
 * Can be pre-compiled on an external PC (Linux/macOS/Windows) and installed via adb/pm.
 */
public final class MainActivity extends Activity {

    private static final String[] LABELS = {"Agent", "Ubuntu", "Root"};
    private static final String[] URLS = {
            "http://127.0.0.1:7682",
            "http://127.0.0.1:7681",
            "http://127.0.0.1:7683"
    };
    private static final String[] HINTS = {
            "Runs /usr/local/bin/agent-session (configure AGENT_CMD in /etc/gbos-agent.conf)",
            "Runs Ubuntu 24.04 login shell (/bin/bash -l) inside /data/local/gbos-linux",
            "Runs Android host Root shell (/usr/local/bin/host-sh via nsenter)"
    };

    private final WebView[] views = new WebView[3];
    private final TextView[] tabs = new TextView[3];
    private int currentTab = 0;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#111318"));

        // Minimal top tab bar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(Color.parseColor("#161b22"));
        bar.setPadding(dp(8), dp(4), dp(8), dp(4));

        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView tv = new TextView(this);
            tv.setText(LABELS[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(14), dp(6), dp(14), dp(6));
            tv.setOnClickListener(v -> selectTab(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
            );
            lp.rightMargin = dp(6);
            bar.addView(tv, lp);
            tabs[i] = tv;
        }

        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView reloadBtn = new TextView(this);
        reloadBtn.setText("Reload");
        reloadBtn.setTextColor(Color.parseColor("#8b949e"));
        reloadBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        reloadBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        reloadBtn.setOnClickListener(v -> {
            if (views[currentTab] != null) views[currentTab].loadUrl(URLS[currentTab]);
        });
        bar.addView(reloadBtn);

        root.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        ));

        FrameLayout stage = new FrameLayout(this);
        for (int i = 0; i < 3; i++) {
            WebView wv = createTerminalWebView(i);
            wv.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            stage.addView(wv, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
            ));
            views[i] = wv;
        }
        root.addView(stage, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
        ));

        setContentView(root);
        selectTab(0);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView createTerminalWebView(final int idx) {
        final String label = LABELS[idx];
        final String url = URLS[idx];
        final String hint = HINTS[idx];

        WebView wv = new WebView(this);
        wv.setBackgroundColor(Color.parseColor("#111318"));
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        wv.setWebChromeClient(new WebChromeClient());
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (req != null && req.isForMainFrame()) {
                    String errDesc = (err != null && err.getDescription() != null)
                            ? err.getDescription().toString() : "CONNECTION_REFUSED";
                    int errCode = (err != null) ? err.getErrorCode() : -1;
                    view.loadDataWithBaseURL(url, buildErrorHtml(label, url, hint, errDesc, errCode), "text/html", "utf-8", null);
                }
            }
        });
        wv.loadUrl(url);
        return wv;
    }

    private static String buildErrorHtml(String label, String url, String hint, String errDesc, int errCode) {
        return "<!doctype html><html><head><meta charset='utf-8'><style>"
                + "body{margin:0;padding:28px;background:#111318;color:#e6edf3;font-family:system-ui,monospace;line-height:1.6}"
                + ".card{max-width:720px;background:#161b22;border:1px solid #30363d;border-radius:10px;padding:20px 24px}"
                + "h2{margin:0 0 8px;color:#f85149;font-size:18px}"
                + ".meta{color:#8b949e;font-size:13px;margin-bottom:14px}"
                + "code,pre{background:#0d1117;color:#79c0ff;border:1px solid #21262d;border-radius:6px;font-family:monospace}"
                + "code{padding:2px 6px}pre{padding:10px 12px;overflow-x:auto;font-size:12px}"
                + "ul{padding-left:20px;color:#c9d1d9;font-size:13px}"
                + ".row{margin-top:16px;display:flex;align-items:center;gap:12px}"
                + "button{background:#238636;color:#fff;border:0;border-radius:6px;padding:8px 18px;font-size:14px;cursor:pointer}"
                + ".sub{color:#8b949e;font-size:12px}"
                + "</style></head><body><div class='card'>"
                + "<h2>Unable to connect to [" + label + "] terminal</h2>"
                + "<div class='meta'>Target: <code>" + url + "</code> &middot; Error: <code>" + errDesc + " (" + errCode + ")</code></div>"
                + "<div class='meta'>" + hint + "</div>"
                + "<ul>"
                + "<li>Check if <code>ttyd</code> is running inside Ubuntu chroot (<code>start-ttyd.sh</code>).</li>"
                + "<li>Check if <code>/dev/pts</code> is bind-mounted (run <code>mount-rootfs.sh</code>; missing <code>dev/pts</code> causes <code>openpty: ENOENT</code>).</li>"
                + "<li>Check logs at <code>/data/local/gbos-linux/run/ttyd-*.log</code>.</li>"
                + "</ul>"
                + "<pre>adb shell su -c '/system/bin/sh /data/local/gbos-linux/start-ttyd.sh --restart'</pre>"
                + "<div class='row'><button onclick=\"location.href='" + url + "'\">Reconnect Now</button>"
                + "<span class='sub' id='cd'>Auto-retrying in 4s...</span></div>"
                + "</div><script>let t=4;const el=document.getElementById('cd');"
                + "setInterval(()=>{t--;if(t<=0){location.href='" + url + "';}else{el.textContent='Auto-retrying in '+t+'s...';}},1000);"
                + "</script></body></html>";
    }

    private void selectTab(int idx) {
        currentTab = idx;
        for (int i = 0; i < 3; i++) {
            views[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
            if (i == idx) {
                tabs[i].setTextColor(Color.WHITE);
                tabs[i].setBackgroundColor(Color.parseColor("#238636"));
                views[i].requestFocus();
            } else {
                tabs[i].setTextColor(Color.parseColor("#8b949e"));
                tabs[i].setBackgroundColor(Color.TRANSPARENT);
            }
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
