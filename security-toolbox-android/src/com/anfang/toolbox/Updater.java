package com.anfang.toolbox;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * GitHub Release 在线更新：
 * 1. 查 api.github.com/repos/hswzj/anfang-toolbox/releases/latest 获取最新编译好的 APK；
 * 2. 比对版本号，下载 APK 到应用私有目录；
 * 3. 用 Release 里的 SHA256SUMS.txt 校验完整性，防止下载截断或被劫持；
 * 4. 经 UpdateFileProvider 授予临时读权限后拉起系统安装器。
 *
 * 全部网络操作走后台线程，状态通过 onEvent(JSON) 回推给 Bridge → window.__native.onUpdate。
 */
public class Updater {

    private static final String TAG = "AnFangUpdater";
    private static final String REPO = "hswzj/anfang-toolbox";
    private static final String API_LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String PREFS = "anfang-update";
    /** 自动检查节流：10 分钟内不重复请求 GitHub API */
    private static final long AUTO_CHECK_INTERVAL = 10 * 60 * 1000L;
    private static final int CONNECT_TIMEOUT = 10000;
    private static final int READ_TIMEOUT = 15000;

    public interface Callback {
        void onEvent(String json);
    }

    private static final AtomicInteger downloadToken = new AtomicInteger(0);

    private static String currentVersion(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "0.0.0" : info.versionName;
        } catch (Exception error) {
            return "0.0.0";
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 检查最新版本（带 10 分钟节流，避免每次打开页面都打 GitHub API）。 */
    public static void check(final Context context, final Callback callback, final boolean force) {
        long last = prefs(context).getLong("last_check_at", 0L);
        if (!force && System.currentTimeMillis() - last < AUTO_CHECK_INTERVAL) {
            String cached = prefs(context).getString("last_check_json", "");
            if (cached.length() > 0) {
                callback.onEvent(cached);
                return;
            }
        }
        final int token = downloadToken.incrementAndGet();
        emit(callback, "{\"action\":\"check\",\"state\":\"checking\",\"message\":\"正在检查 GitHub 最新版本…\"}");
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String body = httpGet(API_LATEST, "application/vnd.github+json");
                    JSONObject release = new JSONObject(body);
                    String tag = optString(release, "tag_name");
                    String version = versionOfTag(tag);
                    String published = optString(release, "published_at");
                    String note = optString(release, "body");
                    if (note.length() > 600) note = note.substring(0, 600) + "…";

                    String apkUrl = "";
                    String apkName = "";
                    int apkSize = 0;
                    String shaUrl = "";
                    JSONArray assets = release.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject asset = assets.optJSONObject(i);
                            if (asset == null) continue;
                            String name = optString(asset, "name");
                            String url = optString(asset, "browser_download_url");
                            if (name.endsWith(".apk")) {
                                apkUrl = url;
                                apkName = name;
                                apkSize = asset.optInt("size", 0);
                            } else if (name.equalsIgnoreCase("SHA256SUMS.txt")) {
                                shaUrl = url;
                            }
                        }
                    }
                    if (apkUrl.isEmpty()) throw new Exception("最新版本没有附带 APK 安装包");

                    String current = currentVersion(context);
                    boolean newer = compareVersion(version, current) > 0;
                    prefs(context).edit()
                            .putLong("last_check_at", System.currentTimeMillis())
                            .putString("latest_version", version)
                            .putString("tag", tag)
                            .putString("apk_url", apkUrl)
                            .putString("apk_name", apkName)
                            .putString("sha_url", shaUrl)
                            .putInt("apk_size", apkSize)
                            .putString("published_at", published)
                            .putString("note", note)
                            .apply();

                    String json = updateJson("check", newer ? "available" : "uptodate", current, version,
                            tag, apkName, apkSize, published, note, 0, 0, 0,
                            newer ? "发现新版本 " + version : "当前已是最新版本 " + current,
                            canInstall(context), "");
                    prefs(context).edit().putString("last_check_json", json).apply();
                    if (token == downloadToken.get()) callback.onEvent(json);
                } catch (Exception error) {
                    Log.w(TAG, "check: " + error);
                    if (token == downloadToken.get()) {
                        emit(callback, updateJson("check", "error", currentVersion(context), "", "", "", 0,
                                "", "", 0, 0, 0, "检查更新失败：" + readable(error), canInstall(context), ""));
                    }
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    /** 下载最新 APK 并校验 SHA256。 */
    public static void download(final Context context, final Callback callback) {
        final SharedPreferences sp = prefs(context);
        final String apkUrl = sp.getString("apk_url", "");
        final String version = sp.getString("latest_version", "");
        final String apkName = sp.getString("apk_name", "");
        final String shaUrl = sp.getString("sha_url", "");
        final int expectedSize = sp.getInt("apk_size", 0);
        if (apkUrl.isEmpty()) {
            check(context, new Callback() {
                @Override
                public void onEvent(String json) {
                    callback.onEvent(json);
                    if (json.contains("\"state\":\"available\"")) download(context, callback);
                }
            }, true);
            return;
        }

        final int token = downloadToken.incrementAndGet();
        final File dir = new File(context.getFilesDir(), "update");
        if (!dir.exists()) dir.mkdirs();
        final File target = new File(dir, apkName.isEmpty() ? "anfang-toolbox-" + version + ".apk" : apkName);
        if (target.exists()) target.delete();

        emit(callback, updateJson("download", "downloading", currentVersion(context), version,
                sp.getString("tag", ""), apkName, expectedSize, "", "", 0, 0, expectedSize,
                "正在下载 " + apkName + " …", canInstall(context), ""));

        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection connection = null;
                InputStream input = null;
                FileOutputStream output = null;
                try {
                    connection = (HttpURLConnection) new URL(apkUrl).openConnection();
                    connection.setConnectTimeout(CONNECT_TIMEOUT);
                    connection.setReadTimeout(READ_TIMEOUT);
                    connection.setInstanceFollowRedirects(true);
                    connection.setRequestProperty("User-Agent", "AnFangToolbox/" + currentVersion(context));
                    int status = connection.getResponseCode();
                    if (status < 200 || status >= 300) throw new Exception("HTTP " + status);
                    int total = expectedSize > 0 ? expectedSize : connection.getContentLength();
                    input = connection.getInputStream();
                    output = new FileOutputStream(target);
                    byte[] buffer = new byte[8192];
                    long bytes = 0;
                    int read;
                    int lastPercent = -1;
                    long lastEmit = 0L;
                    while ((read = input.read(buffer)) > 0) {
                        if (token != downloadToken.get()) throw new Exception("已取消下载");
                        output.write(buffer, 0, read);
                        bytes += read;
                        int percent = total > 0 ? (int) (bytes * 100 / total) : 0;
                        long now = System.currentTimeMillis();
                        if (percent != lastPercent && (percent % 5 == 0 || percent - lastPercent >= 5)
                                || now - lastEmit > 350) {
                            lastPercent = percent;
                            lastEmit = now;
                            emit(callback, updateJson("download", "downloading", currentVersion(context), version,
                                    sp.getString("tag", ""), apkName, total, "", "", percent, (int) bytes, total,
                                    "正在下载 " + percent + "%", canInstall(context), ""));
                        }
                    }
                    output.close();
                    output = null;
                    input.close();
                    input = null;
                    connection.disconnect();

                    if (total > 0 && bytes != total) throw new Exception("下载不完整（" + bytes + "/" + total + " 字节）");

                    // 校验 Release 附带的 SHA256SUMS.txt
                    String verifyNote = "";
                    if (!shaUrl.isEmpty()) {
                        String sums = httpGet(shaUrl, "text/plain");
                        String expected = parseSha256(sums, target.getName());
                        if (expected.isEmpty()) {
                            verifyNote = "未找到 SHA256 校验值，请自行确认安装包来源";
                        } else {
                            String actual = sha256Of(target);
                            if (!expected.equalsIgnoreCase(actual)) {
                                target.delete();
                                throw new Exception("SHA256 校验失败，安装包已丢弃");
                            }
                            verifyNote = "SHA256 校验通过";
                        }
                    } else {
                        verifyNote = "该版本未提供 SHA256SUMS，未做完整性校验";
                    }

                    sp.edit().putString("downloaded_path", target.getAbsolutePath())
                            .putString("downloaded_version", version).apply();
                    if (token == downloadToken.get()) {
                        emit(callback, updateJson("download", "downloaded", currentVersion(context), version,
                                sp.getString("tag", ""), apkName, (int) bytes, "", "", 100, (int) bytes, total,
                                "下载完成 · " + verifyNote, canInstall(context), target.getAbsolutePath()));
                    }
                } catch (Exception error) {
                    Log.w(TAG, "download: " + error);
                    if (target.exists()) target.delete();
                    if (token == downloadToken.get()) {
                        emit(callback, updateJson("download", "error", currentVersion(context), version,
                                sp.getString("tag", ""), apkName, expectedSize, "", "", 0, 0, expectedSize,
                                "下载失败：" + readable(error), canInstall(context), ""));
                    }
                } finally {
                    closeQuietly(output);
                    closeQuietly(input);
                    if (connection != null) connection.disconnect();
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    /** 拉起系统安装器；Android 8+ 需要「允许安装未知来源应用」权限。 */
    public static void install(final Activity activity, final Callback callback) {
        final Context context = activity.getApplicationContext();
        final String path = prefs(context).getString("downloaded_path", "");
        final File apk = new File(path);
        if (path.isEmpty() || !apk.isFile()) {
            emit(callback, updateJson("install", "error", currentVersion(context), "", "", "", 0, "", "",
                    0, 0, 0, "安装包不存在，请先下载", canInstall(context), ""));
            return;
        }
        if (!canInstall(context)) {
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + context.getPackageName()));
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        activity.startActivity(intent);
                    } catch (Exception ignored) {
                        // 个别 ROM 没有该设置页，让用户手动到系统设置里授权
                    }
                }
            });
            emit(callback, updateJson("install", "error", currentVersion(context), "", "", "", 0, "", "",
                    0, 0, 0, "请先允许「安装未知应用」权限，再回来点击安装", false, path));
            return;
        }
        try {
            Uri uri = UpdateFileProvider.uriFor(activity, apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
            emit(callback, updateJson("install", "installing", currentVersion(context), "", "", "", 0, "", "",
                    0, 0, 0, "已调起系统安装器", true, path));
        } catch (Exception error) {
            emit(callback, updateJson("install", "error", currentVersion(context), "", "", "", 0, "", "",
                    0, 0, 0, "无法调起安装器：" + readable(error), canInstall(context), path));
        }
    }

    private static boolean canInstall(Context context) {
        if (Build.VERSION.SDK_INT < 26) return true;
        try {
            return context.getPackageManager().canRequestPackageInstalls();
        } catch (Exception error) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 工具

    private static String httpGet(String url, String accept) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT);
        connection.setReadTimeout(READ_TIMEOUT);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("Accept", accept);
        connection.setRequestProperty("User-Agent", "AnFangToolbox");
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new Exception("HTTP " + status);
            BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream(), "UTF-8"));
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) out.append(line).append('\n');
            reader.close();
            return out.toString();
        } finally {
            connection.disconnect();
        }
    }

    private static String parseSha256(String sums, String apkName) {
        if (sums == null) return "";
        String[] lines = sums.split("\n");
        for (String line : lines) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length >= 2 && parts[1].equals(apkName) && parts[0].matches("(?i)[0-9a-f]{64}")) {
                return parts[0];
            }
        }
        return "";
    }

    private static String sha256Of(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        FileInputStream input = new FileInputStream(file);
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) > 0) digest.update(buffer, 0, read);
        input.close();
        byte[] hash = digest.digest();
        StringBuilder hex = new StringBuilder();
        for (byte b : hash) hex.append(String.format("%02x", b & 0xff));
        return hex.toString();
    }

    private static String versionOfTag(String tag) {
        if (tag == null) return "";
        String value = tag.trim();
        if (value.startsWith("v") || value.startsWith("V")) value = value.substring(1);
        if (value.matches("[0-9.]+")) return value;
        return "";
    }

    private static int compareVersion(String a, String b) {
        String[] left = a.split("\\.");
        String[] right = b.split("\\.");
        int len = Math.max(left.length, right.length);
        for (int i = 0; i < len; i++) {
            int x = i < left.length ? parseInt(left[i]) : 0;
            int y = i < right.length ? parseInt(right[i]) : 0;
            if (x != y) return x > y ? 1 : -1;
        }
        return 0;
    }

    private static int parseInt(String value) {
        try { return Integer.parseInt(value); } catch (Exception ignored) { return 0; }
    }

    private static String optString(JSONObject object, String key) {
        try { return object.isNull(key) ? "" : object.getString(key); }
        catch (Exception ignored) { return ""; }
    }

    private static String readable(Exception error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try { closeable.close(); } catch (Exception ignored) { }
        }
    }

    private static void emit(Callback callback, String json) {
        if (callback != null) callback.onEvent(json);
    }

    private static String updateJson(String action, String state, String currentVersion, String latestVersion,
                                     String tag, String apkName, int apkSize, String publishedAt, String note,
                                     int progress, int bytes, int total, String message,
                                     boolean canInstall, String downloadedPath) {
        JSONObject json = new JSONObject();
        try {
            json.put("action", action);
            json.put("state", state);
            json.put("currentVersion", currentVersion);
            json.put("latestVersion", latestVersion);
            json.put("tag", tag);
            json.put("apkName", apkName);
            json.put("apkSize", apkSize);
            json.put("publishedAt", publishedAt);
            json.put("note", note);
            json.put("progress", progress);
            json.put("bytes", bytes);
            json.put("total", total);
            json.put("message", message);
            json.put("canInstall", canInstall);
            if (!downloadedPath.isEmpty()) json.put("downloadedPath", downloadedPath);
        } catch (Exception ignored) {
            // JSONObject.put 不会在 String 上失败
        }
        return json.toString();
    }
}
