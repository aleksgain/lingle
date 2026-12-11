package io.github.aleksgain.lingle;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Updates the app from GitHub Releases. Each release made by CI carries the
 * APK and a version.json ({versionName, versionCode, signed}). Installs from
 * a tagged release only look at tagged releases; master builds (a "-dev"
 * version) also take master prereleases. The download and network calls
 * block: call them off the UI thread.
 */
final class Updater {

    static final String ACTION_INSTALL_STATUS = "io.github.aleksgain.lingle.INSTALL_STATUS";

    private static final String RELEASES_URL =
            "https://api.github.com/repos/aleksgain/lingle/releases?per_page=30";
    private static final int TIMEOUT_MS = 15_000;

    /** A release this install can move to. */
    static final class Release {
        final String versionName;
        final long versionCode;
        final String apkUrl;
        final long apkSize;
        final String pageUrl;

        Release(String versionName, long versionCode, String apkUrl, long apkSize, String pageUrl) {
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.apkUrl = apkUrl;
            this.apkSize = apkSize;
            this.pageUrl = pageUrl;
        }
    }

    interface Progress {
        void onProgress(int percent);
    }

    final String versionName;
    final long versionCode;
    private final boolean devBuild;

    Updater(Context context) {
        PackageInfo info;
        try {
            info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException(e);
        }
        versionName = info.versionName == null ? "" : info.versionName;
        versionCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? info.getLongVersionCode() : info.versionCode;
        devBuild = versionName.contains("-");
    }

    /**
     * The newest release for this install's channel, or null when it is
     * already up to date. Releases come newest first; the first one with an
     * APK and a version.json decides.
     */
    Release check() throws IOException, JSONException {
        JSONArray releases = new JSONArray(fetch(RELEASES_URL));
        for (int i = 0; i < releases.length(); i++) {
            JSONObject release = releases.getJSONObject(i);
            if (release.optBoolean("draft") || (release.optBoolean("prerelease") && !devBuild)) {
                continue;
            }
            JSONObject apk = null;
            String versionUrl = null;
            JSONArray assets = release.optJSONArray("assets");
            for (int j = 0; assets != null && j < assets.length(); j++) {
                JSONObject asset = assets.getJSONObject(j);
                String name = asset.optString("name");
                if (name.endsWith(".apk")) {
                    apk = asset;
                } else if (name.equals("version.json")) {
                    versionUrl = asset.optString("browser_download_url");
                }
            }
            if (apk == null || versionUrl == null) {
                continue; // made before in-app updates existed
            }
            JSONObject version = new JSONObject(fetch(versionUrl));
            if (!version.optBoolean("signed")) {
                continue; // debug-signed: Android would refuse it as an update
            }
            long code = version.getLong("versionCode");
            if (code <= versionCode) {
                return null;
            }
            return new Release(version.getString("versionName"), code,
                    apk.getString("browser_download_url"), apk.optLong("size", -1),
                    release.optString("html_url"));
        }
        return null;
    }

    /** Downloads the APK into the cache, replacing any earlier download. */
    File download(Context context, Release release, Progress progress) throws IOException {
        File dir = new File(context.getCacheDir(), "update");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        File apk = new File(dir, "lingle.apk");
        HttpURLConnection conn = open(release.apkUrl);
        try {
            long total = conn.getContentLengthLong();
            if (total <= 0) {
                total = release.apkSize;
            }
            long done = 0;
            int lastPercent = -1;
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(apk)) {
                for (int n; (n = in.read(buf)) != -1; ) {
                    out.write(buf, 0, n);
                    done += n;
                    if (total > 0) {
                        int percent = (int) (done * 100 / total);
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            progress.onProgress(percent);
                        }
                    }
                }
            }
            if (release.apkSize > 0 && done != release.apkSize) {
                throw new IOException("download incomplete (" + done + " of " + release.apkSize + " bytes)");
            }
        } finally {
            conn.disconnect();
        }
        return apk;
    }

    /**
     * Hands the APK to the system installer. The result, including the
     * "confirm install" prompt, comes back to MainActivity as an
     * ACTION_INSTALL_STATUS intent. Android checks that the APK is signed
     * with the same key as this install.
     */
    static void install(Context context, File apk) throws IOException {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName());
        params.setSize(apk.length());
        int sessionId = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("lingle.apk", 0, apk.length())) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) != -1; ) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            }
            Intent status = new Intent(context, MainActivity.class).setAction(ACTION_INSTALL_STATUS);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags |= PendingIntent.FLAG_MUTABLE; // the installer adds the status extras
            }
            PendingIntent callback = PendingIntent.getActivity(context, sessionId, status, flags);
            session.commit(callback.getIntentSender());
        } catch (IOException | RuntimeException e) {
            installer.abandonSession(sessionId);
            throw e;
        }
    }

    private static String fetch(String url) throws IOException {
        HttpURLConnection conn = open(url);
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            for (int n; (n = in.read(buf)) != -1; ) {
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } finally {
            conn.disconnect();
        }
    }

    /** GET with redirects followed (release assets redirect to a CDN). */
    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("Accept", url.startsWith("https://api.github.com/")
                ? "application/vnd.github+json" : "application/octet-stream");
        conn.setRequestProperty("User-Agent", "lingle-android");
        int code = conn.getResponseCode();
        if (code == 403 || code == 429) {
            conn.disconnect();
            throw new IOException("GitHub rate limit reached, try again later");
        }
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new IOException("HTTP " + code + " from " + new URL(url).getHost());
        }
        return conn;
    }
}
