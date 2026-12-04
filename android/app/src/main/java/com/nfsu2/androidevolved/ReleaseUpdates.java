package com.nfsu2.androidevolved;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;

/** Optional official GitHub updates. No APK is installed or downloaded in the background. */
final class ReleaseUpdates {
    private static final String REPO = "https://github.com/codepdbh/nfsu2-recompiled/";
    static final String LATEST_PAGE = REPO + "releases/latest";
    private static final String API = "https://api.github.com/repos/codepdbh/nfsu2-recompiled/releases/latest";
    static final class Result {
        final String tag, url, error;
        Result(String tag, String url, String error) { this.tag = tag; this.url = url; this.error = error; }
    }
    static SharedPreferences prefs(Context context) { return context.getSharedPreferences("nfsu2_updates", 0); }
    static String installed(Context context) {
        try { return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName; }
        catch (Exception ignored) { return "0.0.0"; }
    }
    static void check(Context context, boolean force, Consumer<Result> callback) {
        Context app = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        Thread worker = new Thread(() -> {
            Result result;
            try { result = fetch(app, force); }
            catch (Exception error) { result = new Result(null, null, "No se pudo consultar GitHub. Comprueba tu conexión e inténtalo después."); }
            Result value = result;
            main.post(() -> callback.accept(value));
        }, "GitHubReleaseCheck");
        worker.setDaemon(true); worker.start();
    }
    /**
     * The version whose "what's new" notice the player has not closed yet, or null. An update is
     * detected when versionCode grew since the last launch; a fresh install only records the
     * version, and the first launch of a build that predates this record counts as an update when
     * Android says the package was updated after its install. The notice stays pending until
     * {@link #whatsNewSeen} (so a rotation that recreates the launcher shows it again).
     */
    static String pendingWhatsNew(Context context) {
        android.content.pm.PackageInfo info;
        try { info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0); }
        catch (Exception ignored) { return null; }
        long current = info.getLongVersionCode();
        SharedPreferences prefs = prefs(context);
        long previous = prefs.getLong("seen_version_code", 0);
        if (previous != current) {
            boolean updated = previous != 0 ? current > previous : info.lastUpdateTime > info.firstInstallTime;
            SharedPreferences.Editor edit = prefs.edit().putLong("seen_version_code", current);
            if (updated) edit.putString("whats_new", installed(context)); else edit.remove("whats_new");
            edit.apply();
        }
        String pending = prefs.getString("whats_new", "");
        return pending.isEmpty() ? null : pending;
    }

    static void whatsNewSeen(Context context) { prefs(context).edit().remove("whats_new").apply(); }

    /** Release notes of a version (GitHub release v{version}) as plain text, or null if unavailable. */
    static void releaseNotes(Context context, String version, Consumer<String> callback) {
        Handler main = new Handler(Looper.getMainLooper());
        Thread worker = new Thread(() -> {
            String notes = null;
            try {
                HttpsURLConnection connection = (HttpsURLConnection) new URL(
                        "https://api.github.com/repos/codepdbh/nfsu2-recompiled/releases/tags/v" + Uri.encode(version)).openConnection();
                connection.setConnectTimeout(6000); connection.setReadTimeout(6000);
                connection.setRequestProperty("Accept", "application/vnd.github+json");
                connection.setRequestProperty("User-Agent", "NFSU2-Android-Evolved/" + version);
                try {
                    if (connection.getResponseCode() == 200) {
                        ByteArrayOutputStream body = new ByteArrayOutputStream();
                        try (InputStream input = connection.getInputStream()) {
                            byte[] buffer = new byte[8192]; int n;
                            while ((n = input.read(buffer)) != -1 && body.size() < 512 * 1024) body.write(buffer, 0, n);
                        }
                        notes = plainText(new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8)).optString("body"));
                    }
                } finally { connection.disconnect(); }
            } catch (Exception ignored) { }
            String value = notes;
            main.post(() -> callback.accept(value));
        }, "GitHubReleaseNotes");
        worker.setDaemon(true); worker.start();
    }

    /** Markdown of a release body to readable dialog text. */
    static String plainText(String markdown) {
        if (markdown == null || markdown.trim().isEmpty()) return null;
        return markdown.replace("\r", "")
                .replaceAll("(?m)^#{1,6}\\s*", "")
                .replaceAll("(?m)^>\\s?", "")
                .replaceAll("(?m)^(\\s*)[-*]\\s+", "$1• ")
                .replace("**", "").replace("`", "")
                .replaceAll("\\[([^\\]]+)\\]\\([^)]+\\)", "$1")
                .replaceAll("\n{3,}", "\n\n").trim();
    }

    private static Result fetch(Context context, boolean force) throws Exception {
        SharedPreferences prefs = prefs(context);
        long age = System.currentTimeMillis() - prefs.getLong("last_check", 0);
        if (!force && age >= 0 && age < TimeUnit.HOURS.toMillis(6)) {
            String tag = prefs.getString("latest_tag", "");
            String url = prefs.getString("latest_url", REPO + "releases/latest");
            return new Result(tag, url.startsWith(REPO + "releases/") ? url : REPO + "releases/latest", null);
        }
        HttpsURLConnection connection = (HttpsURLConnection) new URL(API).openConnection();
        connection.setConnectTimeout(6000); connection.setReadTimeout(6000);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        connection.setRequestProperty("User-Agent", "NFSU2-Android-Evolved/" + installed(context));
        connection.setRequestProperty("X-GitHub-Api-Version", "2026-03-10");
        try {
            int code = connection.getResponseCode();
            if (code == 404) {
                // No published release yet: nothing to offer, not a connection problem.
                prefs.edit().putLong("last_check", System.currentTimeMillis())
                        .putString("latest_tag", "").putString("latest_url", REPO + "releases").apply();
                return new Result("", REPO + "releases", null);
            }
            if (code != 200) throw new IOException("GitHub no disponible");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream input = connection.getInputStream()) {
                byte[] buffer = new byte[8192]; int n;
                while ((n = input.read(buffer)) != -1) {
                    if (body.size() + n > 512 * 1024) throw new IOException("Respuesta demasiado grande");
                    body.write(buffer, 0, n);
                }
            }
            JSONObject release = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
            String tag = release.getString("tag_name");
            if (release.optBoolean("draft") || release.optBoolean("prerelease")) tag = "";
            String url = REPO + "releases/tag/" + Uri.encode(tag);
            // The APK this phone can install: ARM64 when it runs 64-bit code (also to move a
            // 32-bit install to it), ARMv7 otherwise. Source ZIPs and links outside our
            // repository are ignored.
            String wanted = android.os.Build.SUPPORTED_64_BIT_ABIS.length > 0 ? "arm64" : "armeabi-v7a";
            JSONArray assets = release.optJSONArray("assets");
            if (assets != null) for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.getJSONObject(i);
                String name = asset.optString("name").toLowerCase(java.util.Locale.ROOT);
                String download = asset.optString("browser_download_url");
                if (name.endsWith(".apk") && download.startsWith(REPO + "releases/download/" + Uri.encode(tag) + "/")) {
                    url = download;
                    if (name.contains(wanted)) break;
                }
            }
            prefs.edit().putLong("last_check", System.currentTimeMillis())
                    .putString("latest_tag", tag).putString("latest_url", url).apply();
            return new Result(tag, url, null);
        } finally { connection.disconnect(); }
    }
}
