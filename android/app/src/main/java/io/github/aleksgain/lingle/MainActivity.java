package io.github.aleksgain.lingle;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    private final ExecutorService background = Executors.newSingleThreadExecutor();
    private Updater updater;
    /** Set by a check that found a newer release; installUpdate() fetches it. */
    private volatile Updater.Release available;
    /** A downloaded APK waiting for the "install unknown apps" permission. */
    private File pendingApk;
    private boolean busy;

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

        updater = new Updater(this);
        startServer();
        handleInstallStatus(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleInstallStatus(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Back from the "install unknown apps" screen: carry on if allowed.
        if (pendingApk != null && getPackageManager().canRequestPackageInstalls()) {
            File apk = pendingApk;
            pendingApk = null;
            startInstall(apk);
        }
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

    /* ------------------------------ updates ------------------------------ */

    private void checkForUpdate() {
        if (busy) {
            return;
        }
        busy = true;
        report(state("checking"));
        background.execute(() -> {
            JSONObject result;
            try {
                Updater.Release release = updater.check();
                available = release;
                result = release == null
                        ? state("current").put("version", updater.versionName)
                        : state("available").put("version", release.versionName)
                                .put("url", release.pageUrl);
            } catch (Exception e) {
                result = error(e);
            }
            final JSONObject done = result;
            runOnUiThread(() -> {
                busy = false;
                report(done);
            });
        });
    }

    private void installUpdate() {
        final Updater.Release release = available;
        if (busy || release == null) {
            return;
        }
        busy = true;
        report(progress(0));
        background.execute(() -> {
            try {
                File apk = updater.download(this, release,
                        percent -> runOnUiThread(() -> report(progress(percent))));
                runOnUiThread(() -> {
                    busy = false;
                    if (getPackageManager().canRequestPackageInstalls()) {
                        startInstall(apk);
                    } else {
                        pendingApk = apk;
                        report(state("permission"));
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName())));
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    busy = false;
                    report(error(e));
                });
            }
        });
    }

    private void startInstall(File apk) {
        busy = true;
        report(state("installing"));
        background.execute(() -> {
            try {
                Updater.install(this, apk);
                // The outcome arrives in handleInstallStatus.
            } catch (Exception e) {
                runOnUiThread(() -> {
                    busy = false;
                    report(error(e));
                });
            }
        });
    }

    private void handleInstallStatus(Intent intent) {
        if (intent == null || !Updater.ACTION_INSTALL_STATUS.equals(intent.getAction())) {
            return;
        }
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                startActivity(confirm);
            }
            return;
        }
        busy = false;
        if (status == PackageInstaller.STATUS_SUCCESS) {
            return; // Android restarts the app on the new version.
        }
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            report(state("available").putOpt("version", available == null ? null : available.versionName));
            return;
        }
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if (status == PackageInstaller.STATUS_FAILURE_CONFLICT
                || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE) {
            message = "the update is signed with a different key than this install";
        }
        report(state("error").putOpt("message", message == null ? "install failed" : message));
    }

    private static SafeJSON progress(int percent) {
        return state("downloading").putOpt("progress", percent);
    }

    private static SafeJSON error(Exception e) {
        String message = e.getMessage();
        return state("error").putOpt("message", message == null ? e.getClass().getSimpleName() : message);
    }

    /** A state for the page; see updateUi in web/app.js. */
    private static SafeJSON state(String name) {
        return new SafeJSON().putOpt("state", name);
    }

    /** Sends an update state to the page, if it is listening. */
    private void report(JSONObject state) {
        if (web != null) {
            web.evaluateJavascript("window.lingleUpdate&&lingleUpdate(" + state + ")", null);
        }
    }

    /** JSONObject whose put/putOpt don't throw (keys are never null here). */
    private static final class SafeJSON extends JSONObject {
        @Override
        public SafeJSON put(String name, Object value) {
            try {
                super.put(name, value);
            } catch (JSONException e) {
                throw new IllegalArgumentException(e);
            }
            return this;
        }

        @Override
        public SafeJSON putOpt(String name, Object value) {
            try {
                super.putOpt(name, value);
            } catch (JSONException e) {
                throw new IllegalArgumentException(e);
            }
            return this;
        }
    }

    @Override
    protected void onDestroy() {
        // The server keeps running for the life of the process, so reopening
        // the app is instant; Mobile.start returns the same URL.
        if (web != null) {
            web.destroy();
            web = null;
        }
        background.shutdownNow();
        super.onDestroy();
    }

    /** Exposed to the page as window.LingleAndroid. Only loopback pages load. */
    private final class Bridge {
        /** The installed version, for the settings screen. */
        @JavascriptInterface
        public String appVersion() {
            return updater.versionName;
        }

        /** Starts a check; states arrive through window.lingleUpdate. */
        @JavascriptInterface
        public void checkForUpdate() {
            runOnUiThread(MainActivity.this::checkForUpdate);
        }

        /** Downloads and installs the release the last check found. */
        @JavascriptInterface
        public void installUpdate() {
            runOnUiThread(MainActivity.this::installUpdate);
        }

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
