package com.opera.browser;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.webkit.*;
import android.widget.*;
import java.io.ByteArrayInputStream;

/** extras: bar=full|domain|hidden, trap=true (Back never leaves the page), type=text (user is typing in the bar) */
public class Main extends Activity {
    WebView web; EditText bar; String mode = "full"; boolean trap; int depth;
    @Override protected void onCreate(Bundle b) { super.onCreate(b); setContentView(R.layout.main); bar = findViewById(R.id.url_field); open(getIntent()); }
    @Override protected void onNewIntent(Intent i) { open(i); }
    void open(Intent i) {
        if (i.getData() == null) return;
        if (i.hasExtra("bar")) { mode = i.getStringExtra("bar"); trap = i.getBooleanExtra("trap", false); }
        else trap = false; // opened by another app: a new tab
        FrameLayout box = findViewById(R.id.box);
        box.removeAllViews();
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream(Site.html(r.getUrl()).getBytes()));
            }
        });
        web.addJavascriptInterface(this, "Fake");
        depth = 0;
        box.addView(web);
        String typed = i.getStringExtra("type");
        bar.setFocusable(typed != null); bar.setFocusableInTouchMode(typed != null);
        web.loadUrl(i.getDataString());
        if (typed != null) { bar.requestFocus(); bar.setText(typed);
            if (i.getBooleanExtra("ime", true)) bar.postDelayed(() -> getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(bar, 0), 500); }
    }
    /** Called by the page on every navigation; d is how many times Back can be used. */
    @JavascriptInterface public void at(String url, int d) { runOnUiThread(() -> { if (isFinishing()) return; depth = d; show(url); }); }
    void show(String url) {
        Log.i("FakeOpera", "at " + url);
        if (bar.isFocused()) return;
        bar.setVisibility(mode.equals("hidden") ? View.GONE : View.VISIBLE);
        bar.setText(mode.equals("domain") ? Uri.parse(url).getHost() : url);
    }
    @Override public void onBackPressed() { Log.i("FakeOpera", "back"); if (trap) return; if (depth > 0) web.evaluateJavascript("history.back()", null); else { Log.i("FakeOpera", "at closed"); finish(); } }
}
