package com.leanhome.mirror;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OTA for LeanMirror only.
 *
 * Primary source: the Android Hub on Vercel (proveyron.vercel.app), which serves the OTA
 * manifest at /ota/leanmirror/update.json and the APK under /downloads/. This keeps updates
 * working while the GitHub account is unavailable. If the hub cannot be reached, it falls back
 * to the GitHub releases-only repository and its "leanmirror-v<versionCode>" tags.
 * The APK is always verified (SHA-256, package name, versionCode and signing certificate)
 * before installing; no token is compiled in.
 */
final class OtaUpdater {
    static final String REPO = "Proveyron/universal-eq-releases";
    static final String TAG_PREFIX = "leanmirror-v";
    static final String VERCEL_MANIFEST_URL = "https://proveyron.vercel.app/ota/leanmirror/update.json";
    static final String VERCEL_APK_BASE = "https://proveyron.vercel.app/downloads/";
    private static final String USER_AGENT = "LeanMirror-OTA";

    interface ProgressListener {
        /** 0..100, or -1 while verifying the downloaded package. */
        void onProgress(int percent);
    }

    static final class UpdateInfo {
        final long versionCode;
        final String versionName;
        final String tag;
        final String apkName;
        final String apkUrl;
        final String sha256;
        final String notes;

        UpdateInfo(long versionCode, String versionName, String tag, String apkName,
                   String apkUrl, String sha256, String notes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.tag = tag;
            this.apkName = apkName;
            this.apkUrl = apkUrl;
            this.sha256 = sha256;
            this.notes = notes;
        }
    }

    static final class OtaException extends Exception {
        OtaException(String message) {
            super(message);
        }
    }

    /** The user has to allow installs from unknown sources before a session can be committed. */
    static final class InstallPermissionRequired extends Exception {
    }

    private static final class Manifest {
        final long versionCode;
        final String versionName;
        final String apk;
        final String sha256;
        final String packageName;
        final String notes;

        Manifest(long versionCode, String versionName, String apk, String sha256,
                 String packageName, String notes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apk = apk;
            this.sha256 = sha256;
            this.packageName = packageName;
            this.notes = notes;
        }
    }

    private static final class Release {
        final String tag;
        final long versionCode;
        final String notes;
        final String manifestUrl;
        final Map<String, String> assetUrls;

        Release(String tag, long versionCode, String notes, String manifestUrl,
                Map<String, String> assetUrls) {
            this.tag = tag;
            this.versionCode = versionCode;
            this.notes = notes;
            this.manifestUrl = manifestUrl;
            this.assetUrls = assetUrls;
        }
    }

    private static final class TagCandidate {
        final long versionCode;
        final String tag;

        TagCandidate(long versionCode, String tag) {
            this.versionCode = versionCode;
            this.tag = tag;
        }
    }

    private final Context context;

    OtaUpdater(Context context) {
        this.context = context.getApplicationContext();
    }

    static long installedVersionCode(Context context) {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).getLongVersionCode();
        } catch (Throwable t) {
            return 0L;
        }
    }

    static String installedVersionName(Context context) {
        try {
            String name = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).versionName;
            return name == null ? "" : name;
        } catch (Throwable t) {
            return "";
        }
    }

    /** Returns null when the installed build is already current. */
    UpdateInfo findUpdate() throws Exception {
        final long installed = installedVersionCode(context);

        // Primary: manifest hosted on the Android Hub (Vercel). If the manifest answers
        // successfully, its answer is authoritative (no update or an update).
        try {
            UpdateInfo info = vercelUpdate();
            if (info.versionCode > installed) return info;
            return null;
        } catch (Exception ignored) {
            // Hub unavailable/invalid: fall through to the GitHub releases fallback below.
        }

        // Fallback: GitHub tags. Tags are fetched individually below: a freshly published
        // release can lag in the repository-wide /releases list in a shared repo while
        // /releases/tags/{tag} works.
        boolean tagLookupOk = true;
        List<TagCandidate> candidates = Collections.emptyList();
        try {
            candidates = tagCandidates(installed);
        } catch (Exception e) {
            tagLookupOk = false;
        }
        if (tagLookupOk) {
            for (TagCandidate candidate : candidates) {
                Release release;
                try {
                    release = releaseFrom(new JSONObject(getText(
                            "https://api.github.com/repos/" + REPO + "/releases/tags/" + candidate.tag)), TAG_PREFIX);
                } catch (Exception e) {
                    continue;
                }
                if (release == null) continue;
                try {
                    UpdateInfo info = infoFor(release);
                    if (info.versionCode > installed) return info;
                } catch (Exception e) {
                    // A broken release for this app must not block a newer valid one.
                }
            }
            return null;
        }

        // Tag lookup unavailable: scan the release list (up to five pages) as a fallback.
        List<Release> releases = new ArrayList<>();
        for (int page = 1; page <= 5; page++) {
            JSONArray batch = new JSONArray(getText(
                    "https://api.github.com/repos/" + REPO + "/releases?per_page=100&page=" + page));
            for (int i = 0; i < batch.length(); i++) {
                JSONObject obj = batch.optJSONObject(i);
                if (obj == null) continue;
                Release release = releaseFrom(obj, TAG_PREFIX);
                if (release != null) releases.add(release);
            }
            if (batch.length() < 100) break;
        }
        Collections.sort(releases, new Comparator<Release>() {
            @Override
            public int compare(Release a, Release b) {
                return Long.compare(b.versionCode, a.versionCode);
            }
        });
        for (Release release : releases) {
            if (release.versionCode <= installed) break;
            try {
                UpdateInfo info = infoFor(release);
                if (info.versionCode > installed) return info;
            } catch (Exception e) {
                // Try the next older release.
            }
        }
        return null;
    }

    private UpdateInfo vercelUpdate() throws Exception {
        String url = VERCEL_MANIFEST_URL + "?t=" + System.currentTimeMillis();
        Manifest manifest = parseManifest(new JSONObject(getText(url, "application/json")));
        if (!manifest.packageName.equals(context.getPackageName())) {
            throw new OtaException("manifest belongs to another app (" + manifest.packageName + ")");
        }
        String apkUrl = VERCEL_APK_BASE + manifest.apk;
        String tag = TAG_PREFIX + manifest.versionCode;
        return new UpdateInfo(manifest.versionCode, manifest.versionName, tag,
                manifest.apk, apkUrl, manifest.sha256, manifest.notes);
    }

    /** Newer LeanMirror tags, highest versionCode first (at most five). */
    private List<TagCandidate> tagCandidates(long installed) throws Exception {
        Set<String> names = new HashSet<>();
        for (int page = 1; page <= 5; page++) {
            JSONArray batch = new JSONArray(getText(
                    "https://api.github.com/repos/" + REPO + "/tags?per_page=100&page=" + page));
            for (int i = 0; i < batch.length(); i++) {
                JSONObject obj = batch.optJSONObject(i);
                if (obj == null) continue;
                String name = obj.optString("name");
                if (!name.isEmpty()) names.add(name);
            }
            if (batch.length() < 100) break;
        }
        List<TagCandidate> out = new ArrayList<>();
        for (String name : names) {
            long code = tagVersion(name, TAG_PREFIX);
            if (code > installed) out.add(new TagCandidate(code, name));
        }
        Collections.sort(out, new Comparator<TagCandidate>() {
            @Override
            public int compare(TagCandidate a, TagCandidate b) {
                return Long.compare(b.versionCode, a.versionCode);
            }
        });
        return out.size() > 5 ? out.subList(0, 5) : out;
    }

    private static long tagVersion(String tag, String prefix) {
        if (tag == null || !tag.startsWith(prefix)) return -1L;
        String rest = tag.substring(prefix.length()).trim();
        if (rest.startsWith("v")) rest = rest.substring(1);
        if (rest.isEmpty()) return -1L;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c < '0' || c > '9') return -1L;
        }
        try {
            return Long.parseLong(rest);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static Release releaseFrom(JSONObject release, String prefix) {
        if (release == null || release.optBoolean("draft") || release.optBoolean("prerelease")) return null;
        String tag = release.optString("tag_name");
        long versionCode = tagVersion(tag, prefix);
        if (versionCode < 0) return null;
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) return null;
        Map<String, String> urls = new HashMap<>();
        String manifestUrl = null;
        for (int j = 0; j < assets.length(); j++) {
            JSONObject asset = assets.optJSONObject(j);
            if (asset == null) continue;
            String name = asset.optString("name");
            // API asset URL works for public and private repos; browser URL is the fallback.
            String url = asset.optString("url");
            if (url.isEmpty()) url = asset.optString("browser_download_url");
            if (name.isEmpty() || url.isEmpty()) continue;
            urls.put(name, url);
            if ("update.json".equals(name)) manifestUrl = url;
        }
        if (manifestUrl == null) return null;
        return new Release(tag, versionCode, release.optString("body"), manifestUrl, urls);
    }

    private UpdateInfo infoFor(Release release) throws Exception {
        Manifest manifest = parseManifest(new JSONObject(getText(release.manifestUrl, "application/octet-stream")));
        if (!manifest.packageName.equals(context.getPackageName())) {
            throw new OtaException("release belongs to another app (" + manifest.packageName + ")");
        }
        if (manifest.versionCode != release.versionCode) {
            throw new OtaException("update.json version does not match the release tag");
        }
        String apkUrl = release.assetUrls.get(manifest.apk);
        if (apkUrl == null) throw new OtaException("APK " + manifest.apk + " missing from release");
        String notes = manifest.notes.isEmpty() ? release.notes.trim() : manifest.notes;
        return new UpdateInfo(manifest.versionCode, manifest.versionName, release.tag,
                manifest.apk, apkUrl, manifest.sha256, notes);
    }

    private static Manifest parseManifest(JSONObject o) throws OtaException {
        long versionCode = o.optLong("versionCode", -1L);
        String versionName = o.optString("versionName").trim();
        String apk = o.optString("apk").trim();
        String sha = o.optString("sha256").trim().toLowerCase(java.util.Locale.US);
        String packageName = o.optString("package").trim();
        String notes = o.optString("notes").trim();

        if (versionCode <= 0) throw new OtaException("update.json has no valid versionCode");
        if (versionName.isEmpty()) throw new OtaException("update.json has no versionName");
        if (apk.isEmpty() || apk.contains("/") || apk.contains("\\")) {
            throw new OtaException("update.json has an invalid APK name");
        }
        if (sha.length() != 64) throw new OtaException("update.json has an invalid sha256");
        for (int i = 0; i < sha.length(); i++) {
            char c = sha.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                throw new OtaException("update.json has an invalid sha256");
            }
        }
        if (packageName.isEmpty()) throw new OtaException("update.json has no package");
        return new Manifest(versionCode, versionName, apk, sha, packageName, notes);
    }

    /** Downloads and verifies the APK. Returns the verified file in cacheDir/ota. */
    File download(UpdateInfo info, ProgressListener listener) throws Exception {
        File dir = new File(context.getCacheDir(), "ota");
        if (!dir.exists() && !dir.mkdirs()) throw new OtaException("cannot create cache directory");
        File target = new File(dir, info.apkName);
        HttpURLConnection conn = connection(info.apkUrl, "application/octet-stream");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long total = conn.getContentLengthLong();
        long read = 0;
        try {
            InputStream in = conn.getInputStream();
            OutputStream out = new FileOutputStream(target);
            try {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    if (n == 0) continue;
                    out.write(buffer, 0, n);
                    digest.update(buffer, 0, n);
                    read += n;
                    if (total > 0 && listener != null) {
                        int percent = (int) Math.max(0, Math.min(100, read * 100 / total));
                        listener.onProgress(percent);
                    }
                }
            } finally {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        } finally {
            conn.disconnect();
        }
        if (read <= 0) {
            target.delete();
            throw new OtaException("empty download");
        }
        if (total > 0 && read != total) {
            target.delete();
            throw new OtaException("incomplete download");
        }
        String sha = hex(digest.digest());
        if (!sha.equalsIgnoreCase(info.sha256)) {
            target.delete();
            throw new OtaException("SHA-256 mismatch");
        }
        if (listener != null) listener.onProgress(-1);
        verifyApk(target, info);
        if (listener != null) listener.onProgress(100);
        return target;
    }

    /** True when Android will accept an install session from this app. */
    boolean canInstallPackages() {
        return context.getPackageManager().canRequestPackageInstalls();
    }

    void openInstallSettings() {
        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.getPackageName()));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    /** Opens Android's installer confirmation; the final tap is always the user's. */
    void install(File file) throws Exception {
        if (!canInstallPackages()) throw new InstallPermissionRequired();
        PackageManager pm = context.getPackageManager();
        PackageInstaller installer = pm.getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName());
        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(sessionId);
        try {
            OutputStream out = session.openWrite("leanmirror-update.apk", 0, file.length());
            InputStream in = new java.io.FileInputStream(file);
            try {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    if (n > 0) out.write(buffer, 0, n);
                }
                session.fsync(out);
            } finally {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            Intent intent = new Intent(context, UpdateInstallReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pending = PendingIntent.getBroadcast(context, sessionId, intent, flags);
            session.commit(pending.getIntentSender());
        } finally {
            try {
                session.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ---- Verification -------------------------------------------------------------------------

    private void verifyApk(File file, UpdateInfo info) throws Exception {
        PackageManager pm = context.getPackageManager();
        PackageInfo archive;
        try {
            archive = pm.getPackageArchiveInfo(file.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (Throwable t) {
            archive = null;
        }
        if (archive == null) throw new OtaException("invalid APK");
        if (!context.getPackageName().equals(archive.packageName)) {
            throw new OtaException("APK belongs to another app (" + archive.packageName + ")");
        }
        if (archive.getLongVersionCode() != info.versionCode) {
            throw new OtaException("APK versionCode mismatch");
        }
        PackageInfo installed;
        try {
            installed = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (Throwable t) {
            installed = null;
        }
        if (installed == null) throw new OtaException("installed app not found");
        Set<String> installedSignatures = signatures(installed);
        Set<String> archiveSignatures = signatures(archive);
        if (installedSignatures.isEmpty() || !archiveSignatures.equals(installedSignatures)) {
            throw new OtaException("APK signature mismatch");
        }
    }

    private static Set<String> signatures(PackageInfo info) {
        Signature[] certs = null;
        SigningInfo signing = info.signingInfo;
        if (signing != null) certs = signing.getApkContentsSigners();
        if (certs == null) certs = info.signatures;
        Set<String> out = new HashSet<>();
        if (certs == null) return out;
        for (Signature sig : certs) {
            try {
                out.add(hex(MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    // ---- HTTP ---------------------------------------------------------------------------------

    private String getText(String url) throws IOException {
        return getText(url, "application/vnd.github+json");
    }

    private String getText(String url, String accept) throws IOException {
        HttpURLConnection conn = connection(url, accept);
        try {
            InputStream in = conn.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            try {
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[8192];
                int n;
                while ((n = reader.read(buf)) >= 0) sb.append(buf, 0, n);
                return sb.toString();
            } finally {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    /** Follows redirects manually so GitHub's asset CDN redirects work on every Android version. */
    private static HttpURLConnection connection(String url, String accept) throws IOException {
        String current = url;
        for (int i = 0; i < 10; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("redirect without location");
                }
                current = location;
                continue;
            }
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IOException("server returned HTTP " + code);
            }
            return conn;
        }
        throw new IOException("too many redirects");
    }
}
