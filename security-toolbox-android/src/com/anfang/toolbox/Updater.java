package com.anfang.toolbox;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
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
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 在线更新（个人服务器优先 + GitHub Release 兜底）：
 * 1. 并行请求所有更新源，取版本号最高的一个：
 *    - 个人更新源：飞牛 NAS 上的 version.json（默认 http://wzj423.wicp.net:8088/version.json，界面可改）
 *    - GitHub：api.github.com/repos/hswzj/anfang-toolbox/releases/latest
 * 2. 比对版本号，下载对应 APK 到应用私有目录；
 * 3. 用清单内联 sha256 或 SHA256SUMS.txt 校验完整性；
 * 4. 经 UpdateFileProvider 授予临时读权限后拉起系统安装器。
 *
 * 全部网络操作走后台线程，状态通过 onEvent(JSON) 回推给 Bridge → window.__native.onUpdate。
 */
public class Updater {

    private static final String TAG = "AnFangUpdater";
    private static final String REPO = "hswzj/anfang-toolbox";
    private static final String GITHUB_LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    /** 默认个人更新源：飞牛 NAS 上的版本清单；清单里的相对路径按清单地址解析 */
    private static final String DEFAULT_PRIMARY = "http://wzj423.wicp.net:8088/anfang-tools/version.json";
    /** PackageInstaller 会话结果广播动作 */
    public static final String ACTION_INSTALL_RESULT = "com.anfang.toolbox.action.INSTALL_RESULT";
    private static volatile Callback installCallback;
    private static final String PREFS = "anfang-update";
    private static final String PREF_CUSTOM_SOURCE = "custom_source";
    /** 自动检查节流：10 分钟内不重复请求 */
    private static final long AUTO_CHECK_INTERVAL = 10 * 60 * 1000L;
    private static final int CONNECT_TIMEOUT = 4000;
    private static final int READ_TIMEOUT = 6000;
    /** 多源并行检查的总等待上限 */
    private static final long CHECK_WAIT_MS = 8000L;

    public interface Callback {
        void onEvent(String json);
    }

    /** 一个更新源：label 用于界面显示，github 决定 GitHub API 的 Accept 头 */
    private static class Source {
        final String label;
        final String url;
        final boolean github;

        Source(String label, String url, boolean github) {
            this.label = label;
            this.url = url;
            this.github = github;
        }
    }

    /** 某个更新源解析出的版本清单 */
    private static class Manifest {
        String version = "";
        String tag = "";
        String note = "";
        String published = "";
        String apkUrl = "";
        String apkName = "";
        String shaUrl = "";
        String sha256 = "";
        String sourceLabel = "";
        String sourceUrl = "";
        int apkSize;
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

    /** 当前生效的更新源地址（自定义优先，否则默认个人源）。 */
    public static String getSource(Context context) {
        String custom = prefs(context).getString(PREF_CUSTOM_SOURCE, "").trim();
        return custom.isEmpty() ? DEFAULT_PRIMARY : custom;
    }

    /**
     * 修改更新源：传 http(s):// 开头的 version.json 地址；传空串或默认地址则恢复默认。
     * 保存后会清掉缓存并立即重新检查一次。
     */
    public static void setSource(Context context, String url, Callback callback) {
        String value = url == null ? "" : url.trim();
        if (!value.isEmpty() && !value.startsWith("http://") && !value.startsWith("https://")) {
            emit(callback, updateJson("check", "error", currentVersion(context), "", "", "", 0, "", "",
                    0, 0, 0, "更新源地址需以 http:// 或 https:// 开头", canInstall(context), ""));
            return;
        }
        if (value.equals(DEFAULT_PRIMARY)) value = "";
        prefs(context).edit()
                .putString(PREF_CUSTOM_SOURCE, value)
                .remove("last_check_json")
                .putLong("last_check_at", 0L)
                .apply();
        check(context, callback, true);
    }

    /** 要并行查询的更新源列表：自定义 → 默认个人源 → GitHub。 */
    private static List<Source> sources(Context context) {
        List<Source> list = new ArrayList<Source>();
        String custom = prefs(context).getString(PREF_CUSTOM_SOURCE, "").trim();
        if (!custom.isEmpty() && !custom.equals(DEFAULT_PRIMARY)) {
            list.add(new Source(hostOf(custom), custom, false));
        }
        if (!DEFAULT_PRIMARY.isEmpty() && !DEFAULT_PRIMARY.equals(custom)) {
            list.add(new Source(hostOf(DEFAULT_PRIMARY), DEFAULT_PRIMARY, false));
        }
        list.add(new Source("GitHub", GITHUB_LATEST, true));
        return list;
    }

    /** 检查最新版本：并行查询各个源，取版本号最高的一个（10 分钟节流）。 */
    public static void check(final Context context, final Callback callback, final boolean force) {
        long last = prefs(context).getLong("last_check_at", 0L);
        if (!force && System.currentTimeMillis() - last < AUTO_CHECK_INTERVAL) {
            String cached = prefs(context).getString("last_check_json", "");
            // 缓存只在「记录时的当前版本 == 现在运行的版本」时复用，避免刚升级完还弹出旧版本提示
            if (cached.length() > 0 && cachedCurrentMatches(cached, currentVersion(context))) {
                callback.onEvent(cached);
                return;
            }
        }
        final int token = downloadToken.incrementAndGet();
        emit(callback, updateJson("check", "checking", currentVersion(context), "", "", "", 0, "", "",
                0, 0, 0, "正在检查更新…", canInstall(context), ""));

        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Source> srcs = sources(context);
                final Manifest[] results = new Manifest[srcs.size()];
                final String[] errors = new String[srcs.size()];
                ExecutorService pool = Executors.newFixedThreadPool(Math.min(3, Math.max(1, srcs.size())));
                for (int i = 0; i < srcs.size(); i++) {
                    final int idx = i;
                    final Source source = srcs.get(i);
                    pool.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                String body = httpGet(source.url, source.github
                                        ? "application/vnd.github+json" : "application/json");
                                Manifest parsed = parseManifest(body, source.url, source.label);
                                results[idx] = parsed;
                                Log.i(TAG, "source ok: " + source.label + " -> " + parsed.version);
                            } catch (Exception error) {
                                errors[idx] = shortError(error);
                                Log.w(TAG, "source fail: " + source.label + " -> " + shortError(error));
                            }
                        }
                    });
                }
                pool.shutdown();
                try {
                    pool.awaitTermination(CHECK_WAIT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    // ignore
                }
                pool.shutdownNow();

                Manifest best = null;
                for (int i = 0; results.length > i; i++) {
                    Manifest candidate = results[i];
                    if (candidate == null) continue;
                    // 版本相同时保留靠前的源（自定义 / 个人源优先于 GitHub）
                    if (best == null || compareVersion(candidate.version, best.version) > 0) best = candidate;
                }
                if (token != downloadToken.get()) return;

                try {
                    if (best == null) {
                        StringBuilder detail = new StringBuilder();
                        for (int i = 0; errors.length > i; i++) {
                            if (errors[i] == null) continue;
                            if (detail.length() > 0) detail.append("；");
                            detail.append(srcs.get(i).label).append(" ").append(errors[i]);
                        }
                        throw new Exception(detail.length() == 0 ? "所有更新源均未返回有效结果" : detail.toString());
                    }

                    String current = currentVersion(context);
                    boolean newer = compareVersion(best.version, current) > 0;
                    prefs(context).edit()
                            .putLong("last_check_at", System.currentTimeMillis())
                            .putString("latest_version", best.version)
                            .putString("tag", best.tag)
                            .putString("apk_url", best.apkUrl)
                            .putString("apk_name", best.apkName)
                            .putString("sha_url", best.shaUrl)
                            .putString("sha256", best.sha256)
                            .putInt("apk_size", best.apkSize)
                            .putString("published_at", best.published)
                            .putString("note", best.note)
                            .putString("source_label", best.sourceLabel)
                            .putString("source_url", best.sourceUrl)
                            .apply();

                    String json = withSource(updateJson("check", newer ? "available" : "uptodate", current,
                            best.version, best.tag, best.apkName, best.apkSize, best.published, best.note,
                            0, 0, 0,
                            newer ? "发现新版本 " + best.version
                                    : "当前已是最新版本 " + current,
                            canInstall(context), ""), best.sourceLabel, best.sourceUrl);
                    prefs(context).edit().putString("last_check_json", json).apply();
                    if (token == downloadToken.get()) callback.onEvent(json);
                } catch (Exception error) {
                    Log.w(TAG, "check: " + shortError(error));
                    if (token == downloadToken.get()) {
                        emit(callback, updateJson("check", "error", currentVersion(context), "", "", "", 0,
                                "", "", 0, 0, 0, "检查更新失败：" + shortError(error), canInstall(context), ""));
                    }
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    /** 下载最新 APK 并按清单 sha256 / SHA256SUMS.txt 校验。 */
    public static void download(final Context context, final Callback callback) {
        final SharedPreferences sp = prefs(context);
        final String apkUrl = sp.getString("apk_url", "");
        final String version = sp.getString("latest_version", "");
        final String apkName = sp.getString("apk_name", "");
        final String shaUrl = sp.getString("sha_url", "");
        final String inlineSha = sp.getString("sha256", "");
        final String sourceLabel = sp.getString("source_label", "");
        final String sourceUrl = sp.getString("source_url", "");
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

        emit(callback, withSource(updateJson("download", "downloading", currentVersion(context), version,
                sp.getString("tag", ""), apkName, expectedSize, "", "", 0, 0, expectedSize,
                "正在下载 " + apkName + " …", canInstall(context), ""), sourceLabel, sourceUrl));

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
                            emit(callback, withSource(updateJson("download", "downloading",
                                    currentVersion(context), version, sp.getString("tag", ""), apkName, total,
                                    "", "", percent, (int) bytes, total,
                                    "正在下载 " + percent + "%", canInstall(context), ""), sourceLabel, sourceUrl));
                        }
                    }
                    output.close();
                    output = null;
                    input.close();
                    input = null;
                    connection.disconnect();

                    if (total > 0 && bytes != total) throw new Exception("下载不完整（" + bytes + "/" + total + " 字节）");

                    // 校验：优先 SHA256SUMS.txt（按 APK 文件名匹配），否则用清单内联的 sha256
                    String verifyNote = "";
                    String expected = "";
                    if (!shaUrl.isEmpty()) {
                        try {
                            expected = parseSha256(httpGet(shaUrl, "text/plain"), target.getName());
                        } catch (Exception ignored) {
                            // 校验文件拉取失败时继续用清单内联 sha256
                        }
                    }
                    if (expected.isEmpty() && inlineSha != null && inlineSha.length() == 64) expected = inlineSha;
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

                    sp.edit().putString("downloaded_path", target.getAbsolutePath())
                            .putString("downloaded_version", version).apply();
                    if (token == downloadToken.get()) {
                        emit(callback, withSource(updateJson("download", "downloaded", currentVersion(context),
                                version, sp.getString("tag", ""), apkName, (int) bytes, "", "", 100,
                                (int) bytes, total, "下载完成 · " + verifyNote, canInstall(context),
                                target.getAbsolutePath()), sourceLabel, sourceUrl));
                    }
                } catch (Exception error) {
                    Log.w(TAG, "download: " + shortError(error));
                    if (target.exists()) target.delete();
                    if (token == downloadToken.get()) {
                        emit(callback, withSource(updateJson("download", "error", currentVersion(context), version,
                                sp.getString("tag", ""), apkName, expectedSize, "", "", 0, 0, expectedSize,
                                "下载失败：" + shortError(error), canInstall(context), ""), sourceLabel, sourceUrl));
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
        final String version = prefs(context).getString("latest_version", "");
        installCallback = callback;
        emit(callback, withSource(updateJson("install", "installing", currentVersion(context), version, "", "", 0,
                "", "", 0, 0, 0, "正在准备安装…", true, path),
                prefs(context).getString("source_label", ""), prefs(context).getString("source_url", "")));

        // 用 PackageInstaller 会话把 APK 直接写进系统安装会话：
        // 不再把 content:// 交给各家 ROM 的安装器（vivo 等会把第三方 FileProvider 的 APK 判成「解析软件包出错」）。
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    PackageInstaller installer = context.getPackageManager().getPackageInstaller();
                    PackageInstaller.SessionParams params =
                            new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                    params.setAppPackageName(context.getPackageName());
                    params.setSize(apk.length());
                    final int sessionId = installer.createSession(params);
                    PackageInstaller.Session session = installer.openSession(sessionId);
                    InputStream input = null;
                    OutputStream output = null;
                    try {
                        input = new FileInputStream(apk);
                        output = session.openWrite("base.apk", 0, apk.length());
                        byte[] buffer = new byte[16384];
                        int read;
                        while ((read = input.read(buffer)) > 0) output.write(buffer, 0, read);
                        session.fsync(output);
                    } finally {
                        closeQuietly(output);
                        closeQuietly(input);
                    }
                    Intent result = new Intent(context, InstallResultReceiver.class);
                    result.setAction(ACTION_INSTALL_RESULT);
                    PendingIntent pending = PendingIntent.getBroadcast(context, sessionId, result,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                    session.commit(pending.getIntentSender());
                    session.close();
                } catch (Exception error) {
                    Log.w(TAG, "install: " + shortError(error));
                    emit(callback, updateJson("install", "error", currentVersion(context), version, "", "", 0,
                            "", "", 0, 0, 0, "无法发起安装：" + shortError(error), canInstall(context), path));
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    /** PackageInstaller 会话回执：由 InstallResultReceiver 转交。 */
    public static void handleInstallResult(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        Log.i(TAG, "install session status=" + status + " " + message);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirm);
                } catch (Exception error) {
                    Log.w(TAG, "confirm install: " + shortError(error));
                }
            }
            return;
        }
        Callback callback = installCallback;
        if (callback == null) return;
        if (status == PackageInstaller.STATUS_SUCCESS) {
            emit(callback, updateJson("install", "installed", currentVersion(context), "", "", "", 0, "", "",
                    0, 0, 0, "安装完成，应用即将重启到新版本", true, ""));
        } else {
            String detail = message == null || message.isEmpty() ? "code " + status : message;
            emit(callback, updateJson("install", "error", currentVersion(context), "", "", "", 0, "", "",
                    0, 0, 0, "安装失败：" + detail, canInstall(context), ""));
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

    // ------------------------------------------------------------------ 清单解析

    /**
     * 兼容两种清单格式：
     * - GitHub release JSON：tag_name / published_at / body / assets[]（browser_download_url）
     * - 简洁 version.json：version / tag / note / apk（相对或绝对地址）/ size / sha256 / sha_file
     */
    private static Manifest parseManifest(String body, String baseUrl, String label) throws Exception {
        JSONObject root = new JSONObject(body);
        Manifest m = new Manifest();
        m.sourceLabel = label;
        m.sourceUrl = baseUrl;
        String tag = optString(root, "tag_name");
        m.tag = tag;
        m.version = versionOfTag(tag);
        m.published = firstNonEmpty(optString(root, "published_at"), optString(root, "published"));
        m.note = firstNonEmpty(optString(root, "body"), optString(root, "note"));
        if (m.note.length() > 600) m.note = m.note.substring(0, 600) + "…";

        JSONArray assets = root.optJSONArray("assets");
        if (assets != null && assets.length() > 0) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = optString(asset, "name");
                String url = resolveUrl(baseUrl, optString(asset, "browser_download_url"));
                if (name.endsWith(".apk")) {
                    m.apkUrl = url;
                    m.apkName = name;
                    m.apkSize = asset.optInt("size", 0);
                } else if (name.equalsIgnoreCase("SHA256SUMS.txt")) {
                    m.shaUrl = url;
                }
            }
        } else {
            if (m.version.isEmpty()) m.version = optString(root, "version").trim();
            String apkRef = firstNonEmpty(optString(root, "apk"),
                    firstNonEmpty(optString(root, "apk_url"), optString(root, "url")));
            if (!apkRef.isEmpty()) {
                m.apkUrl = resolveUrl(baseUrl, apkRef);
                m.apkName = optString(root, "name").trim();
                if (m.apkName.isEmpty()) m.apkName = fileNameOf(m.apkUrl);
                m.apkSize = root.optInt("size", 0);
            }
            String sha = optString(root, "sha256").trim().toLowerCase();
            if (sha.matches("[0-9a-f]{64}")) m.sha256 = sha;
            String shaRef = firstNonEmpty(optString(root, "sha_file"), optString(root, "sha_url"));
            if (!shaRef.isEmpty()) m.shaUrl = resolveUrl(baseUrl, shaRef);
        }

        if (m.version.isEmpty()) throw new Exception("清单缺少版本号");
        if (m.tag.isEmpty()) m.tag = "v" + m.version;
        if (m.apkUrl.isEmpty()) throw new Exception("清单缺少 APK 地址");
        if (m.apkName.isEmpty()) m.apkName = "anfang-toolbox-" + m.version + ".apk";
        return m;
    }

    private static String resolveUrl(String base, String ref) {
        if (ref == null || ref.isEmpty()) return "";
        try {
            return new URL(new URL(base), ref).toString();
        } catch (Exception error) {
            return ref;
        }
    }

    private static String fileNameOf(String url) {
        try {
            String path = new URL(url).getPath();
            int idx = path.lastIndexOf('/');
            return idx >= 0 ? path.substring(idx + 1) : path;
        } catch (Exception error) {
            return "";
        }
    }

    private static String hostOf(String url) {
        try {
            URL parsed = new URL(url);
            int port = parsed.getPort();
            return port > 0 ? parsed.getHost() + ":" + port : parsed.getHost();
        } catch (Exception error) {
            return url;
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

    private static boolean cachedCurrentMatches(String cached, String current) {
        try {
            return current.equals(new JSONObject(cached).optString("currentVersion"));
        } catch (Exception error) {
            return false;
        }
    }

    private static String optString(JSONObject object, String key) {
        try { return object.isNull(key) ? "" : object.getString(key); }
        catch (Exception ignored) { return ""; }
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : (b == null ? "" : b);
    }

    private static String shortError(Exception error) {
        String message = error.getMessage();
        if (message == null || message.isEmpty()) return error.getClass().getSimpleName();
        if (message.length() > 80) message = message.substring(0, 80);
        return message;
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try { closeable.close(); } catch (Exception ignored) { }
        }
    }

    private static void emit(Callback callback, String json) {
        if (callback != null) callback.onEvent(json);
    }

    /** 往更新事件 JSON 里补上本次所用的更新源，前端用来显示「来自 xxx」。 */
    private static String withSource(String json, String source, String sourceUrl) {
        if ((source == null || source.isEmpty()) && (sourceUrl == null || sourceUrl.isEmpty())) return json;
        try {
            JSONObject object = new JSONObject(json);
            if (source != null && !source.isEmpty()) object.put("source", source);
            if (sourceUrl != null && !sourceUrl.isEmpty()) object.put("sourceUrl", sourceUrl);
            return object.toString();
        } catch (Exception error) {
            return json;
        }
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
