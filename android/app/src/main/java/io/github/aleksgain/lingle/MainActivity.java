package io.github.aleksgain.lingle;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.util.Locale;
import java.util.TimeZone;

import mobile.Mobile;

/**
 * Runs the Lingle Go server on loopback (see mobile/mobile.go) and shows the
 * web client full-screen. The game, word lists and statistics all stay on the
 * device; it works with no network.
 */
public class MainActivity extends Activity {

    private static final String LOOPBACK = "127.0.0.1";
    private static final int BACKGROUND = 0xFF121213;

    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        web = new WebView(this);
        web.setBackgroundColor(BACKGROUND);
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        padForSystemBars(root);

        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        // Theme, language and "seen help" live in localStorage.
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);

        web.addJavascriptInterface(new Bridge(), "LingleAndroid");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (LOOPBACK.equals(uri.getHost())) {
                    return false;
                }
                // Anything off-device opens in the browser, never in the app.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (ActivityNotFoundException ignored) {
                    // No browser installed: stay on the game.
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // WebView has no Web Share API. app.js prefers navigator.share
                // on Android, so provide one that opens the system share sheet.
                view.evaluateJavascript(
                        "if(!navigator.share){navigator.share=function(d){"
                                + "d=d||{};LingleAndroid.share([d.title,d.text,d.url]"
                                + ".filter(Boolean).join('\\n'));return Promise.resolve();};}",
                        null);
            }
        });

        startServer();
    }

    private void startServer() {
        final String dataDir = getFilesDir().getAbsolutePath();
        final String timezone = TimeZone.getDefault().getID();
        final String lang = Locale.getDefault().getLanguage();
        new Thread(() -> {
            String url;
            String error = null;
            try {
                url = Mobile.start(dataDir, timezone, lang);
            } catch (Exception e) {
                url = null;
                error = e.getMessage();
            }
            final String startUrl = url;
            final String message = error;
            runOnUiThread(() -> {
                if (web == null || isFinishing() || isDestroyed()) {
                    return;
                }
                if (startUrl != null) {
                    web.loadUrl(startUrl);
                } else {
                    showError(message);
                }
            });
        }, "lingle-server").start();
    }

    private void showError(String message) {
        String text = TextUtils.htmlEncode(getString(R.string.start_failed,
                message == null ? "unknown error" : message));
        String html = "<html><body style=\"background:#121213;color:#fff;"
                + "font-family:sans-serif;padding:24px\">" + text + "</body></html>";
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
    }

    /** targetSdk 35+ draws edge to edge; keep the game clear of the system bars. */
    private static void padForSystemBars(View view) {
        view.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                                | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
    }

    @Override
    protected void onDestroy() {
        // The server keeps running for the life of the process, so reopening
        // the app is instant; Mobile.start returns the same URL.
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /** Exposed to the page as window.LingleAndroid. Only loopback pages load. */
    private final class Bridge {
        @JavascriptInterface
        public void share(final String text) {
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(send, getString(R.string.share_title)));
            });
        }
    }
}
