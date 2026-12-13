package com.anfang.toolbox;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileWriter;
import java.util.Date;

public class MainActivity extends Activity implements PreviewView.Callback {

    private static final String TAG = "AnFangMain";
    private static final String CRASH_FILE = "last-crash.txt";

    private FrameLayout root;
    private WebView web;
    private PreviewView preview;
    private LocalServer server;
    private Bridge bridge;
    private WifiManager.MulticastLock multicastLock;
    private boolean previewBroken;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Android 8 起读 WiFi 名称、扫附近热点都要求定位权限（系统限制），首次进来先要一次
        requestWifiPermissions();
        installCrashHandler();
        Bridge.applyStatusBar(this, Bridge.isLightTheme(this));
        try {
            setup();
        } catch (Throwable error) {
            Log.e(TAG, "setup failed", error);
            showErrorDialog("应用启动失败", Log.getStackTraceString(error));
            return;
        }
        showLastCrash();
    }

    private void requestWifiPermissions() {
        try {
            if (Build.VERSION.SDK_INT < 23) return;
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) return;
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, 43);
        } catch (Throwable error) {
            Log.w(TAG, "requestWifiPermissions: " + error);
        }
    }

    private void setup() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor(
                Bridge.isLightTheme(this) ? "#F4F6F8" : "#0E1218"));

        web = new WebView(this);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setTextZoom(100);
        settings.setSupportZoom(false);
        settings.setUseWideViewPort(false);

        web.setBackgroundColor(Color.parseColor("#0E1218"));
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        bridge = new Bridge(this, web);

        root.addView(web);
        web.addJavascriptInterface(bridge, "AndroidBridge");

        setContentView(root);
        applySystemBarInsets();
        acquireMulticastLock();

        int port = 0;
        try {
            server = new LocalServer(getAssets());
            port = server.start();
        } catch (Exception error) {
            Log.e(TAG, "start local server failed", error);
        }

        if (port > 0) {
            web.loadUrl("http://127.0.0.1:" + port + "/");
        } else {
            web.loadUrl("file:///android_asset/www/index.html");
        }
    }

    /**
     * Android 15 起（targetSdk 35+）强制全面屏，内容会画到状态栏与手势条下面。
     * 这里把系统栏与刘海的高度作为内边距交给根布局，页面就不会再被状态栏压住。
     */
    private void applySystemBarInsets() {
        try {
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        android.graphics.Insets bars = insets.getInsets(
                                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                        view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                    } else {
                        view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                                insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
                    }
                    return insets;
                }
            });
            root.requestApplyInsets();
        } catch (Throwable error) {
            Log.w(TAG, "applySystemBarInsets: " + error);
        }
    }

    // -------------------------------------------------------- 预览叠层

    /**
     * 预览层按需创建：应用启动时不碰它，避免个别机型在启动阶段因硬件加速差异直接崩溃。
     * 真创建失败也只影响预览，不会把整个应用带走。
     */
    private PreviewView ensurePreview() {
        if (preview != null) return preview;
        if (previewBroken) return null;
        try {
            PreviewView view = new PreviewView(this);
            view.setCallback(this);
            view.setVisibility(View.GONE);
            view.setLayoutParams(new FrameLayout.LayoutParams(1, 1));
            root.addView(view);
            preview = view;
            return view;
        } catch (Throwable error) {
            previewBroken = true;
            Log.e(TAG, "create preview view failed", error);
            if (bridge != null) {
                bridge.emitPreview("error", "预览画面层初始化失败：" + error, 0, 0);
                bridge.emitPreviewLog("预览画面层初始化失败：" + error);
            }
            return null;
        }
    }

    /** 由前端给出视频区在 WebView 中的 CSS 像素矩形，这里换算成屏幕像素。 */
    public void previewStart(final String url, final String user, final String pass,
                             float left, float top, float width, float height) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                PreviewView view = ensurePreview();
                if (view == null) return;
                applyRect(left, top, width, height);
                view.setVisibility(View.VISIBLE);
                view.bringToFront();
                view.play(url, user, pass);
            }
        });
    }

    public void previewMove(final float left, final float top, final float width, final float height) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (preview == null || preview.getVisibility() != View.VISIBLE) return;
                applyRect(left, top, width, height);
            }
        });
    }

    public void previewStop() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (preview == null) return;
                preview.stop();
                preview.setVisibility(View.GONE);
                preview.setLayoutParams(new FrameLayout.LayoutParams(1, 1));
            }
        });
    }

    private void applyRect(float left, float top, float width, float height) {
        if (preview == null || web == null) return;
        float density = getResources().getDisplayMetrics().density;
        int l = Math.round(left * density) + web.getLeft();
        int t = Math.round(top * density) + web.getTop();
        int w = Math.max(1, Math.round(width * density));
        int h = Math.max(1, Math.round(height * density));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(w, h);
        params.leftMargin = l;
        params.topMargin = t;
        preview.setLayoutParams(params);
    }

    @Override
    public void onPreview(String state, String message, int width, int height) {
        bridge.emitPreview(state, message, width, height);
    }

    @Override
    public void onLog(String line) {
        bridge.emitPreviewLog(line);
    }

    // -------------------------------------------------------- 崩溃留痕

    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    FileWriter writer = new FileWriter(new File(getFilesDir(), CRASH_FILE));
                    writer.write(new Date().toString() + "\n");
                    writer.write(Log.getStackTraceString(error));
                    writer.close();
                } catch (Throwable ignored) {
                    // 记录失败也不影响系统原有的崩溃流程
                }
                if (previous != null) {
                    previous.uncaughtException(thread, error);
                }
            }
        });
    }

    private void showLastCrash() {
        File file = new File(getFilesDir(), CRASH_FILE);
        if (!file.exists()) return;
        String text;
        try {
            byte[] buffer = new byte[(int) file.length()];
            java.io.FileInputStream input = new java.io.FileInputStream(file);
            int read = input.read(buffer);
            input.close();
            text = new String(buffer, 0, Math.max(read, 0), "UTF-8");
        } catch (Throwable error) {
            return;
        }
        if (text.trim().length() == 0) return;
        showErrorDialog("上次打开时出错了", text);
        file.delete();
    }

    private void showErrorDialog(String title, String message) {
        try {
            TextView view = new TextView(this);
            view.setText(message);
            view.setTextSize(11);
            view.setTextColor(Color.parseColor("#DDDDDD"));
            view.setPadding(28, 20, 28, 20);

            ScrollView scroll = new ScrollView(this);
            scroll.addView(view);

            new AlertDialog.Builder(this)
                    .setTitle(title)
                    .setView(scroll)
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Throwable error) {
            Log.e(TAG, "dialog failed", error);
        }
    }

    // -------------------------------------------------------- 生命周期

    private void acquireMulticastLock() {
        try {
            WifiManager manager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (manager != null) {
                multicastLock = manager.createMulticastLock("anfang-toolbox");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception error) {
            Log.w(TAG, "multicast lock: " + error);
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (preview != null && preview.getVisibility() == View.VISIBLE) {
                previewStop();
                web.evaluateJavascript("window.__native&&window.__native.onPreviewClose();", null);
                return true;
            }
            if (web != null && web.canGoBack()) {
                web.goBack();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onPause() {
        if (preview != null) preview.stop();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (preview != null) preview.stop();
        if (server != null) server.stop();
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}