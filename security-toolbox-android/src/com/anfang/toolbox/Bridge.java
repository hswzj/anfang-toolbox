package com.anfang.toolbox;

import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.NetworkCapabilities;
import android.net.Network;
import android.net.ConnectivityManager;
import android.app.Activity;
import android.os.Build;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 提供给前端调用的原生能力：ONVIF 组播发现、端口探测、Ping、Tracert、打开外部地址。
 * 所有耗时操作都在后台线程执行，结果通过 window.__native 回调推回页面。
 */
public class Bridge {

    private static final String TAG = "AnFangBridge";
    /** 系统对 startScan 有节流（前台大约 2 分钟 4 次），这里再兜一层，防止页面连点把扫描额度打空。 */
    private volatile long lastScanAt = 0L;
    private static final int[] PROBE_PORTS = {80, 81, 443, 554, 2020, 8000, 8080, 34567, 37777, 8899};
    /** 组播探测（WS-Discovery / SADP）：收到首包后静默 DISCOVERY_QUIET_MS 即收尾，最长等 DISCOVERY_MAX_MS。 */
    private static final long DISCOVERY_MAX_MS = 1800L;
    private static final long DISCOVERY_QUIET_MS = 550L;
    private static final long DISCOVERY_RESEND_MS = 450L;
    private static final int[] IP_SCAN_PORTS = {80, 443, 22, 23, 81, 445, 554, 2020, 3389, 8000, 8080, 9100, 34567, 37777};
    private static final Pattern XADDR = Pattern.compile("http://(\\d{1,3}(?:\\.\\d{1,3}){3})");
    private static final Pattern NAME = Pattern.compile("onvif://www\\.onvif\\.org/name/([^<\\s]+)");
    private static final Pattern HARDWARE = Pattern.compile("onvif://www\\.onvif\\.org/hardware/([^<\\s]+)");
    private static final Pattern PING_TIME = Pattern.compile("time[=<]\\s*([0-9.]+)\\s*ms");
    private static final Pattern FROM = Pattern.compile("[Ff]rom[\\s:]+(\\d{1,3}(?:\\.\\d{1,3}){3})");

    private final MainActivity activity;
    private final WebView web;
    private final Map<String, Onvif> sessions = new ConcurrentHashMap<String, Onvif>();
    private volatile int runToken = 0;

    public Bridge(MainActivity activity, WebView web) {
        this.activity = activity;
        this.web = web;
    }

    @JavascriptInterface
    public String version() {
        return "1.15.0";
    }

    // ------------------------------------------------------------ 在线更新（个人源优先 + GitHub 兜底）

    private Updater.Callback updateCallback() {
        return new Updater.Callback() {
            @Override
            public void onEvent(String json) {
                call("window.__native&&window.__native.onUpdate(" + quote(json) + ");");
            }
        };
    }

    /** 用户手动点「检查更新」：强制请求 GitHub API。 */
    @JavascriptInterface
    public void checkUpdate() {
        Updater.check(activity.getApplicationContext(), updateCallback(), true);
    }

    /** 冷启动自动检查：10 分钟节流，避免频繁打 API。 */
    @JavascriptInterface
    public void autoCheckUpdate() {
        Updater.check(activity.getApplicationContext(), updateCallback(), false);
    }

    @JavascriptInterface
    public void downloadUpdate() {
        Updater.download(activity.getApplicationContext(), updateCallback());
    }

    @JavascriptInterface
    public void installUpdate() {
        Updater.install(activity, updateCallback());
    }

    /** 修改更新源（version.json 地址，留空恢复默认个人源），保存后立即重新检查。 */
    @JavascriptInterface
    public void setUpdateSource(String url) {
        Updater.setSource(activity.getApplicationContext(), url, updateCallback());
    }

    /** 当前生效的更新源地址，供界面回显。 */
    @JavascriptInterface
    public String getUpdateSource() {
        return Updater.getSource(activity.getApplicationContext());
    }

    /**
     * 全局主题：前端切换亮/暗后同步过来，原生页面（USB 采集预览）跟着一起变。
     * 存在同一个 SharedPreferences 里，UvcActivity 启动时直接读。
     */
    @JavascriptInterface
    public void setTheme(final String mode) {
        final boolean light = "light".equalsIgnoreCase(mode);
        activity.getSharedPreferences("uvc-ui", Context.MODE_PRIVATE)
                .edit().putBoolean("light", light).apply();
        applyStatusBar(activity, light);
    }

    /** 主题对应的亮/暗存哪儿：native 与前端共用这一份。 */
    static boolean isLightTheme(final Context context) {
        return context.getSharedPreferences("uvc-ui", Context.MODE_PRIVATE)
                .getBoolean("light", false);
    }

    /** 状态栏跟着主题走：亮色浅底深图标，暗色深底浅图标。 */
    static void applyStatusBar(final Activity target, final boolean light) {
        if (target == null) return;
        target.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    Window window = target.getWindow();
                    View decor = window.getDecorView();
                    if (Build.VERSION.SDK_INT >= 23) {
                        int flags = decor.getSystemUiVisibility();
                        flags = light
                                ? (flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
                                : (flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
                        decor.setSystemUiVisibility(flags);
                    }
                    if (Build.VERSION.SDK_INT >= 21) {
                        window.setStatusBarColor(light ? 0xFFF4F6F8 : 0xFF0A0E13);
                    }
                } catch (Throwable error) {
                    Log.w("AnFangBridge", "applyStatusBar: " + error);
                }
            }
        });
    }

    /** 前端首屏读主题用的兜底：localStorage 被清或被禁时，以原生这边存的为准。 */
    @JavascriptInterface
    public String theme() {
        return activity.getSharedPreferences("uvc-ui", Context.MODE_PRIVATE)
                .getBoolean("light", false) ? "light" : "dark";
    }

    /** ISAPI 管理员密码库（应用私有目录，与前端 localStorage 互为兜底）。 */
    private static final String AUTH_FILE = "/data/data/com.anfang.toolbox/files/isapi-auth.txt";

    @JavascriptInterface
    public String localIp() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface item = interfaces.nextElement();
                if (!item.isUp() || item.isLoopback()) continue;
                String name = item.getName();
                if (name == null || (!name.startsWith("wlan") && !name.startsWith("eth"))) continue;
                Enumeration<InetAddress> addresses = item.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (Exception error) {
            Log.w(TAG, "localIp: " + error);
        }
        return "";
    }

    @JavascriptInterface
    public void openUrl(final String url) {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    activity.startActivity(intent);
                } catch (Exception error) {
                    String message = url != null && url.startsWith("rtsp") ? "没有可播放 RTSP 的应用" : "无法打开该地址";
                    Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    /** 打开 USB(UVC) 采集卡画面：走原生 libuvc，Java 层读不了等时端点。 */
    @JavascriptInterface
    public void openUvc() {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    Intent intent = new Intent(activity, com.anfang.toolbox.uvc.UvcActivity.class);
                    activity.startActivity(intent);
                } catch (Exception error) {
                    Toast.makeText(activity, "打不开采集画面：" + error.getClass().getSimpleName(), Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    // ------------------------------------------------------------ WiFi

    /** 当前连接的 WiFi 详情：信号强度、频段/信道、链路速率、IP、加密方式。 */
    @JavascriptInterface
    public String wifiInfo() {
        return wifiInfoJson();
    }

    /** 实时扫描用：一次调用同时带回连接信息和附近 AP 列表，避免每秒两次跨桥。 */
    @JavascriptInterface
    public String wifiLive() {
        return "{\"info\":" + wifiInfoJson() + ",\"aps\":" + wifiScanListJson() + "}";
    }

    private String wifiInfoJson() {
        StringBuilder json = new StringBuilder("{");
        try {
            Context ctx = activity.getApplicationContext();
            WifiManager manager = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (manager == null) return "{\"error\":\"没有 WiFi 服务\"}";
            if (!manager.isWifiEnabled()) return "{\"enabled\":false}";

            WifiInfo info = manager.getConnectionInfo();
            // EMUI/部分 ROM 上普通应用拿到的 getNetworkId() 恒为 -1，不能用来判连接；
            // 改成「SSID 有效」或「活动网络是 WiFi」两条任一成立即视为已连接。
            String ssid = info == null ? "" : cleanSsid(info.getSSID());
            if ("0x".equals(ssid)) ssid = "";
            boolean wifiTransport = false;
            String ip = "";
            try {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                Network net = cm == null ? null : cm.getActiveNetwork();
                NetworkCapabilities cap = net == null ? null : cm.getNetworkCapabilities(net);
                wifiTransport = cap != null && cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                LinkProperties link = net == null ? null : cm.getLinkProperties(net);
                if (link != null) {
                    for (LinkAddress address : link.getLinkAddresses()) {
                        if (address.getAddress() instanceof Inet4Address) {
                            ip = address.getAddress().getHostAddress();
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
                // 个别 ROM 限制 ConnectivityManager 查询，忽略，走 WifiInfo 兜底
            }

            boolean connected = wifiTransport || ssid.length() > 0;
            json.append("\"enabled\":true,\"connected\":").append(connected);
            if (!connected) {
                json.append("}");
                return json.toString();
            }
            if (info != null) {
                int rssi = info.getRssi();
                int freq = info.getFrequency();
                json.append(",\"ssid\":").append(quote(ssid));
                json.append(",\"bssid\":").append(quote(safeBssid(info.getBSSID())));
                json.append(",\"rssi\":").append(rssi);
                json.append(",\"frequency\":").append(freq);
                json.append(",\"channel\":").append(channelOf(freq));
                json.append(",\"band\":").append(quote(freq >= 4900 ? "5G" : freq >= 2400 ? "2.4G" : ""));
                json.append(",\"linkSpeed\":").append(info.getLinkSpeed());
                json.append(",\"maxSpeed\":").append(maxSpeedOf(info));
                json.append(",\"hidden\":").append(info.getHiddenSSID());
                json.append(",\"state\":").append(quote(String.valueOf(info.getSupplicantState())));
                json.append(",\"wifiStandard\":").append(quote(standardOf(info)));
            } else {
                json.append(",\"ssid\":").append(quote(""));
            }
            if (ip.length() == 0 && info != null) ip = intToIp(info.getIpAddress());
            json.append(",\"ip\":").append(quote(ip));
        } catch (Throwable error) {
            // 这里必须抓 Throwable：老机型上缺 API 抛的是 NoSuchMethodError/NoClassDefFoundError（Error 而非 Exception）
            json.setLength(0);
            json.append("{\"error\":").append(quote(error.getClass().getSimpleName())).append("}");
        }
        json.append("}");
        return json.toString();
    }

    private static String safeBssid(String value) {
        if (value == null) return "";
        return "02:00:00:00:00:00".equals(value) ? "" : value;
    }

    /** 触发一次 WiFi 扫描（结果稍后由 wifiScanList 读取）。 */
    @JavascriptInterface
    public void wifiScan() {
        long now = System.currentTimeMillis();
        if (now - lastScanAt < 10000L) return; // 10 秒内不重复触发，留给系统的节流额度
        lastScanAt = now;
        try {
            WifiManager manager = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (manager != null) manager.startScan();
        } catch (Exception error) {
            Log.w(TAG, "wifiScan: " + error);
        }
    }

    /** 附近 AP 列表（按信号从强到弱）。 */
    @JavascriptInterface
    public String wifiScanList() {
        return wifiScanListJson();
    }

    private String wifiScanListJson() {
        StringBuilder json = new StringBuilder("[");
        try {
            WifiManager manager = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (manager == null) return "[]";
            List<ScanResult> results = manager.getScanResults();
            if (results == null) return "[]";
            Collections.sort(results, new java.util.Comparator<ScanResult>() {
                @Override
                public int compare(ScanResult a, ScanResult b) {
                    return b.level - a.level;
                }
            });
            boolean first = true;
            for (ScanResult item : results) {
                if (!first) json.append(",");
                first = false;
                json.append("{\"ssid\":").append(quote(item.SSID == null ? "" : item.SSID));
                json.append(",\"bssid\":").append(quote(item.BSSID == null ? "" : item.BSSID));
                json.append(",\"rssi\":").append(item.level);
                json.append(",\"frequency\":").append(item.frequency);
                json.append(",\"channel\":").append(channelOf(item.frequency));
                json.append(",\"band\":").append(quote(item.frequency >= 4900 ? "5G" : "2.4G"));
                json.append(",\"capabilities\":").append(quote(item.capabilities == null ? "" : item.capabilities));
                json.append("}");
            }
        } catch (Exception error) {
            Log.w(TAG, "wifiScanList: " + error);
        }
        json.append("]");
        return json.toString();
    }

    private static String cleanSsid(String ssid) {
        if (ssid == null) return "";
        String value = ssid.trim();
        if (value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        return "<unknown ssid>".equals(value) ? "" : value;
    }

    /** 2.4G：2412MHz 起每信道 5MHz；5G：5000MHz 起每信道 5MHz。 */
    private static int channelOf(int frequency) {
        if (frequency == 2484) return 14;
        if (frequency >= 2400 && frequency < 2500) return (frequency - 2407) / 5;
        if (frequency >= 4900) return (frequency - 5000) / 5;
        return 0;
    }

    /** 协商速率上限：getMaxSupportedTxLinkSpeedMbps 是 API 30 才有的，低版本一律回落当前链路速率。 */
    private static int maxSpeedOf(WifiInfo info) {
        try {
            if (Build.VERSION.SDK_INT >= 30) return info.getMaxSupportedTxLinkSpeedMbps();
        } catch (Throwable ignored) {
            // 部分 ROM 移除了该实现
        }
        return info.getLinkSpeed();
    }

    private static String standardOf(WifiInfo info) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                switch (info.getWifiStandard()) {
                    case ScanResult.WIFI_STANDARD_LEGACY: return "WiFi 4 之前（802.11a/b/g）";
                    case ScanResult.WIFI_STANDARD_11N: return "WiFi 4（802.11n）";
                    case ScanResult.WIFI_STANDARD_11AC: return "WiFi 5（802.11ac）";
                    case ScanResult.WIFI_STANDARD_11AX: return "WiFi 6（802.11ax）";
                    default: return "";
                }
            }
        } catch (Exception ignored) {
            // 老系统没有该字段
        }
        return "";
    }

    private static String intToIp(int value) {
        if (value == 0) return "";
        return (value & 0xff) + "." + ((value >> 8) & 0xff) + "." + ((value >> 16) & 0xff) + "." + ((value >> 24) & 0xff);
    }

    @JavascriptInterface
    public void stop() {
        runToken++;
    }

    // ------------------------------------------------------------ 实时预览

    /** 打开应用内实时预览；x/y/w/h 为视频区在页面中的 CSS 像素矩形。 */
    @JavascriptInterface
    public void previewStart(String url, String user, String pass, float x, float y, float w, float h) {
        activity.previewStart(url, user, pass, x, y, w, h);
    }

    @JavascriptInterface
    public void previewMove(float x, float y, float w, float h) {
        activity.previewMove(x, y, w, h);
    }

    @JavascriptInterface
    public void previewStop() {
        activity.previewStop();
    }

    public void emitPreview(String state, String message, int width, int height) {
        String json = "{\"state\":" + quote(state) + ",\"message\":" + quote(message)
                + ",\"width\":" + width + ",\"height\":" + height + "}";
        call("window.__native&&window.__native.onPreview(" + quote(json) + ");");
    }

    public void emitPreviewLog(String line) {
        String json = "{\"line\":" + quote(line == null ? "" : line) + "}";
        call("window.__native&&window.__native.onPreviewLog(" + quote(json) + ");");
    }

    // ------------------------------------------------------------ RTSP 地址探测

    /**
     * 并发探测候选取流路径，命中后回推 onProbe。
     * paths 为换行分隔的候选路径（可含完整 rtsp:// 地址）。
     */
    @JavascriptInterface
    public void rtspProbe(final String ip, final int port, final String user, final String pass, final String paths) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                String[] list = paths == null ? new String[0] : paths.split("\n");
                RtspProbe.Result result = RtspProbe.probe(ip, port <= 0 ? 554 : port, user, pass, list);
                StringBuilder json = new StringBuilder();
                json.append("{\"ok\":").append(result.ok);
                json.append(",\"ip\":").append(quote(ip));
                json.append(",\"url\":").append(quote(result.url));
                json.append(",\"message\":").append(quote(result.message));
                json.append(",\"needsAuth\":").append(result.needsAuth);
                json.append(",\"tried\":[");
                boolean first = true;
                for (String item : result.tried) {
                    if (!first) json.append(',');
                    first = false;
                    json.append(quote(item));
                }
                json.append("]}");
                call("window.__native&&window.__native.onProbe(" + quote(json.toString()) + ");");
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    // ------------------------------------------------------------ 云台

    @JavascriptInterface
    public void ptzMove(final String ip, final int pan, final int tilt, final int zoom) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Onvif client = sessions.get(ip);
                if (client == null) {
                    emitOnvif(ip, "ptz", false, "请先登录设备后再操作云台", null);
                    return;
                }
                try {
                    client.ptz(pan / 100.0, tilt / 100.0, zoom / 100.0);
                    emitOnvif(ip, "ptz", true, "云台已移动", null);
                } catch (Exception error) {
                    emitOnvif(ip, "ptz", false, readable(error), null);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    @JavascriptInterface
    public void ptzStopMove(final String ip) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Onvif client = sessions.get(ip);
                if (client == null) return;
                try {
                    client.ptzStop();
                } catch (Exception ignored) {
                    // 停止失败无需打扰用户
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    // ------------------------------------------------------------ USB

    /** 枚举当前接入的 USB 设备并给出 UVC 判定，供采集页展示诊断信息。 */
    @JavascriptInterface
    public String usbList() {
        StringBuilder json = new StringBuilder("[");
        try {
            UsbManager manager = (UsbManager) activity.getSystemService(Context.USB_SERVICE);
            if (manager == null) return "[]";
            Map<String, UsbDevice> devices = manager.getDeviceList();
            boolean first = true;
            for (UsbDevice device : devices.values()) {
                if (!first) json.append(',');
                first = false;
                boolean uvc = false;
                boolean iso = false;
                boolean bulk = false;
                int videoInterfaces = 0;
                StringBuilder ifaceJson = new StringBuilder("[");
                for (int i = 0; i < device.getInterfaceCount(); i++) {
                    UsbInterface iface = device.getInterface(i);
                    if (i > 0) ifaceJson.append(',');
                    ifaceJson.append("{\"id\":").append(iface.getId())
                            .append(",\"cls\":").append(iface.getInterfaceClass())
                            .append(",\"sub\":").append(iface.getInterfaceSubclass())
                            .append(",\"proto\":").append(iface.getInterfaceProtocol())
                            .append(",\"endpoints\":").append(iface.getEndpointCount()).append('}');
                    if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO) {
                        uvc = true;
                        videoInterfaces++;
                    }
                    for (int e = 0; e < iface.getEndpointCount(); e++) {
                        UsbEndpoint endpoint = iface.getEndpoint(e);
                        if (endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC) iso = true;
                        if (endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) bulk = true;
                    }
                }
                ifaceJson.append(']');

                String product = "";
                String manufacturer = "";
                try {
                    product = device.getProductName() == null ? "" : device.getProductName();
                } catch (Exception ignored) {
                    product = "";
                }
                try {
                    manufacturer = device.getManufacturerName() == null ? "" : device.getManufacturerName();
                } catch (Exception ignored) {
                    manufacturer = "";
                }

                json.append("{\"name\":").append(quote(device.getDeviceName()))
                        .append(",\"vid\":").append(device.getVendorId())
                        .append(",\"pid\":").append(device.getProductId())
                        .append(",\"cls\":").append(device.getDeviceClass())
                        .append(",\"product\":").append(quote(product))
                        .append(",\"manufacturer\":").append(quote(manufacturer))
                        .append(",\"uvc\":").append(uvc)
                        .append(",\"videoInterfaces\":").append(videoInterfaces)
                        .append(",\"iso\":").append(iso)
                        .append(",\"bulk\":").append(bulk)
                        .append(",\"perm\":").append(manager.hasPermission(device))
                        .append(",\"interfaces\":").append(ifaceJson)
                        .append('}');
            }
        } catch (Exception error) {
            Log.w(TAG, "usbList: " + error);
        }
        json.append(']');
        return json.toString();
    }

    // ------------------------------------------------------------- ONVIF

    @JavascriptInterface
    public void onvifConnect(final String ip, final String user, final String pass) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Onvif client = new Onvif(ip, user, pass);
                    String data = client.connect();
                    sessions.put(ip, client);
                    emitOnvif(ip, "connect", true, "已连接 " + ip, data);
                } catch (Exception error) {
                    emitOnvif(ip, "connect", false, readable(error), null);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    @JavascriptInterface
    public void onvifRefresh(final String ip, final String user, final String pass) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Onvif client = sessions.get(ip);
                    String data;
                    if (client != null) {
                        data = client.connect();
                    } else {
                        client = new Onvif(ip, user, pass);
                        data = client.connect();
                    }
                    sessions.put(ip, client);
                    emitOnvif(ip, "refresh", true, "参数已刷新", data);
                } catch (Exception error) {
                    emitOnvif(ip, "refresh", false, readable(error), null);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    @JavascriptInterface
    public void onvifSet(final String ip, final String what, final String payload) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Onvif client = sessions.get(ip);
                if (client == null) {
                    emitOnvif(ip, "set", false, "会话已失效，请重新连接设备", null);
                    return;
                }
                try {
                    String message = client.set(what, payload);
                    if ("password".equals(what)) {
                        // 改完密码要把会话换成新凭据，否则后续下发/回读全都会 401
                        String next = jsonField(payload, "password");
                        String name = jsonField(payload, "user");
                        if (name.length() == 0) name = "admin";
                        if (next.length() > 0) {
                            sessions.put(ip, new Onvif(ip, name, next));
                            rememberAuth(ip, next);
                        }
                        emitOnvif(ip, "password", true, message, null);
                        return;
                    }
                    emitOnvif(ip, "set", true, message, null);
                } catch (Exception error) {
                    emitOnvif(ip, "set", false, readable(error), null);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    /** 海康 ISAPI：读取设备真实信息（编码格式/通道名等），不依赖 ONVIF 权限。 */
    @JavascriptInterface
    public void isapiInfo(final String ip, final String user, final String pass, final String others) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                // ONVIF 账号与取流/ISAPI 账号常是两套密码：逐个试，命中即止
                java.util.List<String> candidates = passCandidates(ip, pass, others);
                String last = "用户名或密码错误（ISAPI）";
                isapiLog("info start " + ip + " user=" + user + " cand=" + candidates.size());
                for (String candidate : candidates) {
                    Isapi client = new Isapi(ip, user, candidate);
                    long started = System.currentTimeMillis();
                    isapiLog("cand len=" + candidate.length() + " md5=" + shortHash(candidate));
                    try {
                        String data = client.infoJson();
                        isapiLog("info ok " + ip + " in " + (System.currentTimeMillis() - started) + "ms len=" + data.length());
                        isapiLog("json=" + data);
                        rememberAuth(ip, candidate);
                        emitIsapi(ip, "info", true, "已读取设备实际配置（ISAPI）", data, candidate);
                        return;
                    } catch (Exception error) {
                        last = readable(error);
                        isapiLog("info fail " + ip + " in " + (System.currentTimeMillis() - started) + "ms : " + last);
                        if (!isAuthError(last)) break;
                        // 连续试错会被海康锁 IP：每次失败后稍等，避免把设备打进锁定
                        try { Thread.sleep(200); } catch (InterruptedException ignored) { }
                    }
                }
                emitIsapi(ip, "info", false, last, null, null);
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    /** 海康 ISAPI：下发编码 / 通道名。 */
    @JavascriptInterface
    public void isapiSet(final String ip, final String user, final String pass, final String others,
                         final String what, final String payload) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                java.util.List<String> candidates = passCandidates(ip, pass, others);
                String last = "用户名或密码错误（ISAPI）";
                for (String candidate : candidates) {
                    Isapi client = new Isapi(ip, user, candidate);
                    try {
                        String message = "encoder".equals(what) ? client.setEncoder(payload)
                                : "light".equals(what) ? client.setLight(payload)
                                : "time".equals(what) ? client.setTime(payload)
                                : "reboot".equals(what) ? client.reboot()
                                : "reset".equals(what) ? client.factoryReset(payload)
                                : "password".equals(what) ? client.setPassword(payload)
                                : client.setOsd(payload);
                        if ("password".equals(what)) {
                            String fresh = jsonField(payload, "password");
                            if (fresh != null && fresh.length() > 0) {
                                rememberAuth(ip, fresh);
                                emitIsapi(ip, "password", true, message, null, fresh);
                                return;
                            }
                        }
                        rememberAuth(ip, candidate);
                        emitIsapi(ip, "set", true, message, null, candidate);
                        return;
                    } catch (Exception error) {
                        last = readable(error);
                        if (!isAuthError(last)) break;
                    }
                }
                emitIsapi(ip, "set", false, last, null, null);
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    /** 密码候选：首选密码 → 本机专门存的管理员密码 → 前端传来的其它候选，去重后最多 8 个。 */
    private static java.util.List<String> passCandidates(String ip, String primary, String others) {
        java.util.List<String> list = new java.util.ArrayList<String>();
        if (primary != null && primary.length() > 0) list.add(primary);
        for (String saved : savedAuth(ip)) {
            if (saved.length() > 0 && !list.contains(saved)) list.add(saved);
        }
        if (others != null && others.trim().startsWith("[")) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([^\"]*)\"").matcher(others);
            while (m.find()) {
                String item = m.group(1);
                if (item.length() > 0 && !list.contains(item)) list.add(item);
            }
        }
        return list.size() > 8 ? new java.util.ArrayList<String>(list.subList(0, 8)) : list;
    }

    /** 读取密码库：本 IP 的排在前面，其余（同型号/同品牌设备常见同一套密码）随后。 */
    private static java.util.List<String> savedAuth(String ip) {
        java.util.List<String> mine = new java.util.ArrayList<String>();
        java.util.List<String> rest = new java.util.ArrayList<String>();
        try {
            java.io.File file = new java.io.File(AUTH_FILE);
            if (!file.exists()) return mine;
            BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(file), "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split("\t");
                if (parts.length == 2 && parts[1].length() > 0) {
                    if (ip != null && parts[0].equals(ip)) mine.add(parts[1]);
                    else rest.add(parts[1]);
                } else if (parts.length >= 3 && parts[2].length() > 0) {
                    if (ip != null && parts[0].equals(ip)) mine.add(parts[2]);
                    else rest.add(parts[2]);
                }
            }
            reader.close();
        } catch (Throwable ignored) {
        }
        mine.addAll(rest);
        return mine;
    }

    /** 从扁平 JSON 串里取一个字符串字段，取不到返回空串（只在改密码这种小场景用，不引依赖）。 */
    private static String jsonField(String json, String key) {
        if (json == null || json.length() == 0) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + java.util.regex.Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                .matcher(json);
        if (!m.find()) return "";
        return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\");
    }

    /** 记住某台设备可用的 ISAPI 密码，下次自动带上，避免再被 ONVIF 那套密码顶掉。 */
    private static void rememberAuth(String ip, String pass) {
        if (ip == null || ip.length() == 0 || pass == null || pass.length() == 0) return;
        try {
            java.util.List<String> keep = new java.util.ArrayList<String>();
            java.io.File file = new java.io.File(AUTH_FILE);
            if (file.exists()) {
                BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(
                        new java.io.FileInputStream(file), "UTF-8"));
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.trim().length() == 0) continue;
                    String[] parts = line.split("\t");
                    String lineIp = parts.length > 0 ? parts[0] : "";
                    String linePass = parts.length >= 3 ? parts[2] : (parts.length == 2 ? parts[1] : "");
                    if (lineIp.equals(ip) && linePass.equals(pass)) continue;
                    keep.add(line);
                }
                reader.close();
            }
            java.io.FileWriter writer = new java.io.FileWriter(file, false);
            writer.write(ip + "\t" + pass + "\n");
            for (int i = 0; i < keep.size() && i < 11; i++) writer.write(keep.get(i) + "\n");
            writer.close();
        } catch (Throwable ignored) {
        }
    }

    /** 前端可显式保存某台设备的管理员密码（登录页/维护页手输后调用）。 */
    /** JS 侧异常旁路：前端把 catch 到的错误写进同一份日志，vivo 上没 logcat 只能这样取证。 */
    @JavascriptInterface
    public void jsError(String where, String message) {
        isapiLog("JSERR " + (where == null ? "" : where) + " : " + (message == null ? "" : message));
    }

    @JavascriptInterface
    public void isapiAuth(final String ip, final String pass) {
        rememberAuth(ip, pass);
        isapiLog("auth saved " + ip + " len=" + (pass == null ? 0 : pass.length())
                + " md5=" + shortHash(pass == null ? "" : pass));
    }

    private static boolean isAuthError(String message) {
        return message != null && message.contains("用户名或密码错误");
    }

    private String readable(Exception error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? "操作失败，请检查网络与账号权限" : message;
    }

    private static String shortHash(String value) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] raw = md.digest(value.getBytes("UTF-8"));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 4; i++) out.append(String.format("%02x", raw[i]));
            return out.toString();
        } catch (Throwable ignored) {
            return "-";
        }
    }

    /** 调试期旁路：ISAPI 过程写到应用私有目录，adb run-as 可直接取（vivo 抓不到三方 logcat）。 */
    private void isapiLog(String line) {
        try {
            java.io.FileWriter w = new java.io.FileWriter(
                    "/data/data/com.anfang.toolbox/files/isapi-debug.log", true);
            w.write(new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date()) + "  " + line + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }

    private void emitIsapi(String ip, String action, boolean ok, String message, String data, String pass) {
        isapiLog("emit " + action + " ok=" + ok + " : " + (message == null ? "" : message));
        // data 以字符串回传，前端再 JSON.parse：避免嵌套 JSON 内含控制字符时整包解析失败
        String json = "{\"ip\":" + quote(ip == null ? "" : ip) + ",\"action\":" + quote(action) + ",\"ok\":" + ok
                + ",\"message\":" + quote(message) + ",\"data\":" + (data == null ? "null" : quote(data))
                + ",\"pass\":" + quote(pass == null ? "" : pass) + "}";
        call("try{window.__native&&window.__native.onIsapi(" + quote(json) + ")}catch(e){try{AndroidBridge.jsError('isapi',String(e&&e.message||e))}catch(x){}}");
    }

    private void emitOnvif(String ip, String action, boolean ok, String message, String data) {
        String json = "{\"ip\":" + quote(ip == null ? "" : ip) + ",\"action\":" + quote(action) + ",\"ok\":" + ok + ",\"message\":" + quote(message)
                + ",\"data\":" + (data == null ? "null" : data) + "}";
        call("window.__native&&window.__native.onOnvif(" + quote(json) + ");");
    }

    // ---------------------------------------------------------------- 批量操作（海康 ISAPI）

    /**
     * 批量操作：op = activate / ip / password。
     * devicesJson: [{"ip":"...","brand":"hikvision"}]；paramsJson 为扁平 JSON。
     * 逐台串行执行（避免并发试密码把摄像头锁 IP），每台进度通过 onBatch 回推。
     */
    @JavascriptInterface
    public void batchOp(final String op, final String devicesJson, final String paramsJson) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                runBatch(op, devicesJson, paramsJson);
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    private void runBatch(String op, String devicesJson, String paramsJson) {
        final String action = op == null ? "" : op;
        String password = jsonField(paramsJson, "password");
        String newPass = jsonField(paramsJson, "newPass");
        String oldPass = jsonField(paramsJson, "oldPass");
        String user = jsonField(paramsJson, "user");
        if (user == null || user.length() == 0) user = "admin";
        String startIp = jsonField(paramsJson, "startIp");
        String mask = jsonField(paramsJson, "mask");
        String gateway = jsonField(paramsJson, "gateway");
        List<String> others = jsonStrings(jsonArrayField(paramsJson, "others"));
        StringBuilder othersBuilder = new StringBuilder("[");
        for (int i = 0; i < others.size(); i++) {
            if (i > 0) othersBuilder.append(',');
            othersBuilder.append(quote(others.get(i)));
        }
        String othersJson = othersBuilder.append(']').toString();

        List<String> blocks = new ArrayList<String>();
        if (devicesJson != null) {
            Matcher matcher = Pattern.compile("\\{[^{}]*\\}").matcher(devicesJson);
            while (matcher.find()) blocks.add(matcher.group());
        }
        int total = blocks.size();
        int done = 0;
        int okCount = 0;
        int hikIndex = 0;
        for (String device : blocks) {
            String ip = jsonField(device, "ip");
            String brand = jsonField(device, "brand");
            emitBatch(action, ip, "running", "", done, total);
            String message = "";
            boolean ok = false;
            boolean hik = "hikvision".equalsIgnoreCase(brand) || "hik".equalsIgnoreCase(brand);
            if (!hik) {
                message = "仅支持海康（ISAPI）设备，已跳过";
            } else if ("activate".equals(action)) {
                try {
                    message = HikActivate.activate(ip, password);
                    rememberAuth(ip, password);
                    ok = true;
                } catch (Exception error) {
                    message = readable(error);
                }
            } else if ("password".equals(action)) {
                List<String> candidates = passCandidates(ip, oldPass, othersJson);
                String last = "用户名或密码错误（ISAPI）";
                for (String candidate : candidates) {
                    Isapi client = new Isapi(ip, user, candidate);
                    try {
                        String payload = "{\"user\":" + quote(user) + ",\"password\":" + quote(newPass) + "}";
                        message = client.setPassword(payload);
                        rememberAuth(ip, newPass);
                        ok = true;
                        break;
                    } catch (Exception error) {
                        last = readable(error);
                        if (!isAuthError(last)) break;
                    }
                }
                if (!ok) message = last;
            } else if ("ip".equals(action)) {
                String target = nextIp(startIp, hikIndex);
                hikIndex++;
                if (target == null) {
                    message = "起始 IP 无效或顺延超出 254";
                } else {
                    List<String> candidates = passCandidates(ip, oldPass, othersJson);
                    String last = "用户名或密码错误（ISAPI）";
                    for (String candidate : candidates) {
                        Isapi client = new Isapi(ip, user, candidate);
                        try {
                            String payload = "{\"ip\":" + quote(target) + ",\"mask\":" + quote(mask)
                                    + ",\"gateway\":" + quote(gateway) + "}";
                            message = client.setNetwork(payload);
                            rememberAuth(target, candidate);
                            ok = true;
                            break;
                        } catch (Exception error) {
                            last = readable(error);
                            if (!isAuthError(last)) break;
                        }
                    }
                    if (!ok) message = last;
                }
            } else {
                message = "不支持的批量操作: " + action;
            }
            done++;
            if (ok) okCount++;
            emitBatch(action, ip, ok ? "ok" : "fail", message, done, total);
        }
        emitBatch(action, "", "done", "完成：" + okCount + " 台成功，" + (total - okCount) + " 台失败", done, total);
    }

    private static String jsonArrayField(String json, String key) {
        if (json == null) return "";
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL).matcher(json);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static List<String> jsonStrings(String arrayBody) {
        List<String> list = new ArrayList<String>();
        if (arrayBody == null) return list;
        Matcher matcher = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(arrayBody);
        while (matcher.find()) {
            list.add(matcher.group(1).replace("\\\"", "\"").replace("\\\\", "\\"));
        }
        return list;
    }

    private static String nextIp(String startIp, int offset) {
        if (startIp == null) return null;
        String[] parts = startIp.trim().split("\\.");
        if (parts.length != 4) return null;
        int[] nums = new int[4];
        try {
            for (int i = 0; i < 4; i++) nums[i] = Integer.parseInt(parts[i]);
        } catch (Exception error) {
            return null;
        }
        for (int n : nums) if (n < 0 || n > 255) return null;
        int last = nums[3] + offset;
        if (last > 254) return null;
        return nums[0] + "." + nums[1] + "." + nums[2] + "." + last;
    }

    private void emitBatch(String action, String ip, String state, String message, int done, int total) {
        String json = "{\"action\":" + quote(action) + ",\"ip\":" + quote(ip) + ",\"state\":" + quote(state)
                + ",\"message\":" + quote(message) + ",\"done\":" + done + ",\"total\":" + total + "}";
        call("try{window.__native&&window.__native.onBatch(" + quote(json) + ")}catch(e){}");
    }

    // ---------------------------------------------------------------- 扫描

    @JavascriptInterface
    public void scanDevices(String prefix) {
        startScan(prefix, "scan");
    }

    @JavascriptInterface
    public void ipScan(String prefix) {
        startScan(prefix, "ipscan");
    }

    private void startScan(final String prefix, final String task) {
        final int token = ++runToken;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    doScan(prefix, task, token);
                } catch (Exception error) {
                    Log.w(TAG, "scan: " + error);
                    emitLine(task, "扫描异常: " + error.getMessage(), "err");
                    emitDone(task);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    private SadpDevice sadpDevice(Map<String, SadpDevice> map, String ip) {
        return map == null ? null : map.get(ip);
    }

    private void doScan(String prefix, String task, int token) {
        String base = prefix == null || prefix.trim().isEmpty() ? localPrefix() : prefix.trim();
        if ("ipscan".equals(task)) {
            doIpScan(base, token);
            return;
        }
        long scanStart = System.currentTimeMillis();
        Set<String> seen = Collections.synchronizedSet(new LinkedHashSet<String>());
        final Map<String, String> names = Collections.synchronizedMap(new LinkedHashMap<String, String>());
        final Map<String, SadpDevice> sadpAll = new ConcurrentHashMap<String, SadpDevice>();

        emitLine(task, "扫描网段 " + base + ".1 - " + base + ".254", "dim");

        ExecutorService fpPool = Executors.newFixedThreadPool(24);

        // 1) WS-Discovery 与海康 SADP 并行组播探测；各自收到首包后安静 550ms 即收尾（最长 1.8s）
        Thread wsThread = new Thread(new Runnable() {
            @Override
            public void run() {
                names.putAll(wsDiscovery(token));
            }
        });
        Thread sadpThread = new Thread(new Runnable() {
            @Override
            public void run() {
                sadpAll.putAll(sadpDiscovery(token));
            }
        });
        wsThread.setDaemon(true);
        sadpThread.setDaemon(true);
        emitLine(task, "组播探测 WS-Discovery / 海康 SADP …", "dim");
        wsThread.start();
        sadpThread.start();
        try {
            wsThread.join(2600L);
            sadpThread.join(2600L);
        } catch (InterruptedException ignored) {
            // ignore
        }
        if (token != runToken) {
            fpPool.shutdownNow();
            return;
        }

        // 2) 组播已应答的设备单独快速测端口并立刻推送结果，不等 254 个地址扫完
        Log.i(TAG, "scan discovery " + (System.currentTimeMillis() - scanStart) + "ms ws=" + names.size()
                + " sadp=" + sadpAll.size());
        Set<String> discovered = new LinkedHashSet<String>();
        discovered.addAll(sadpAll.keySet());
        discovered.addAll(names.keySet());
        emitLine(task, "组播应答 WS-Discovery " + names.size() + " 台 · SADP " + sadpAll.size()
                + " 台，开始全网段并发端口探测 …", "dim");
        if (!discovered.isEmpty()) {
            Map<String, int[]> quickTargets = new LinkedHashMap<String, int[]>();
            for (String ip : discovered) {
                if (token != runToken) break;
                quickTargets.put(ip, PROBE_PORTS);
            }
            Map<String, List<Integer>> quickOpen = probeTargets(quickTargets, 350, token);
            for (final String ip : discovered) {
                if (token != runToken) break;
                if (!seen.add(ip)) continue;
                final int[] ports = toPortArray(quickOpen.get(ip), true);
                final boolean answered = names.containsKey(ip);
                final String name = answered ? names.get(ip) : "";
                final SadpDevice sadpInfo = sadpDevice(sadpAll, ip);
                fpPool.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (token != runToken) return;
                        emitDetailed(ip, ports, answered, name, sadpInfo);
                    }
                });
            }
        }

        // 3) 剩余地址一次性非阻塞并发探测（SocketChannel + Selector），不再每个 IP 十个端口逐个等超时
        Map<String, int[]> targets = new LinkedHashMap<String, int[]>();
        for (int i = 1; i <= 254; i++) {
            String ip = base + "." + i;
            if (!seen.contains(ip)) targets.put(ip, PROBE_PORTS);
        }
        if (!targets.isEmpty()) {
            Map<String, List<Integer>> openMap = probeTargets(targets, 300, token);
            Log.i(TAG, "scan ports " + (System.currentTimeMillis() - scanStart) + "ms targets="
                    + targets.size() + " hosts=" + openMap.size());
            for (final Map.Entry<String, List<Integer>> entry : openMap.entrySet()) {
                if (token != runToken) break;
                final String ip = entry.getKey();
                if (!seen.add(ip)) continue;
                final int[] ports = toPortArray(entry.getValue(), false);
                fpPool.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (token != runToken) return;
                        emitDetailed(ip, ports, false, "", null);
                    }
                });
            }
        }

        fpPool.shutdown();
        try {
            fpPool.awaitTermination(20, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            // ignore
        }
        if (token != runToken) return;

        Log.i(TAG, "scan done " + (System.currentTimeMillis() - scanStart) + "ms devices=" + seen.size());
        emitLine(task, "扫描完成，共发现 " + seen.size() + " 台设备", seen.isEmpty() ? "warn" : "ok");
        emitDone(task);
    }

    private static class PortTarget {
        String ip;
        int port;
    }

    private static void recordOpen(Map<String, List<Integer>> open, String ip, int port) {
        synchronized (open) {
            List<Integer> list = open.get(ip);
            if (list == null) {
                list = new ArrayList<Integer>();
                open.put(ip, list);
            }
            if (!list.contains(port)) list.add(port);
        }
    }

    private int[] toPortArray(List<Integer> ports, boolean fallback80) {
        if (ports == null || ports.isEmpty()) return fallback80 ? new int[]{80} : new int[0];
        List<Integer> sorted = new ArrayList<Integer>(ports);
        Collections.sort(sorted);
        int[] array = new int[sorted.size()];
        for (int i = 0; i < array.length; i++) array[i] = sorted.get(i);
        return array;
    }

    /**
     * 并发端口探测（非阻塞 NIO）：把 targets 内所有 (ip, port) 一次性发起非阻塞 connect，
     * 用 Selector 等待最多 timeoutMs，连上的记为开放端口。
     * 每批最多同时发起 640 个连接；老机型 fd 上限偏小时自动减半批大小重试。
     */
    private Map<String, List<Integer>> probeTargets(Map<String, int[]> targets, int timeoutMs, int token) {
        final Map<String, List<Integer>> open = new HashMap<String, List<Integer>>();
        List<PortTarget> all = new ArrayList<PortTarget>();
        Map<String, InetAddress> addrs = new HashMap<String, InetAddress>();
        for (Map.Entry<String, int[]> entry : targets.entrySet()) {
            for (int port : entry.getValue()) {
                PortTarget item = new PortTarget();
                item.ip = entry.getKey();
                item.port = port;
                all.add(item);
            }
        }
        int batchSize = 640;
        int cursor = 0;
        while (cursor < all.size() && token == runToken) {
            Selector selector = null;
            List<SocketChannel> channels = new ArrayList<SocketChannel>();
            List<PortTarget> opened = new ArrayList<PortTarget>();
            boolean overflow = false;
            try {
                selector = Selector.open();
                while (cursor < all.size() && opened.size() < batchSize) {
                    PortTarget item = all.get(cursor);
                    SocketChannel channel;
                    try {
                        channel = SocketChannel.open();
                        channel.configureBlocking(false);
                    } catch (IOException error) {
                        // 大概率是 fd 触顶，结束本批，下一轮用更小批大小重试这一项
                        overflow = true;
                        break;
                    }
                    try {
                        InetAddress address = addrs.get(item.ip);
                        if (address == null) {
                            address = InetAddress.getByName(item.ip);
                            addrs.put(item.ip, address);
                        }
                        if (channel.connect(new InetSocketAddress(address, item.port))) {
                            recordOpen(open, item.ip, item.port);
                            try { channel.close(); } catch (Exception ignored) { }
                        } else {
                            channel.register(selector, SelectionKey.OP_CONNECT, item);
                            channels.add(channel);
                            opened.add(item);
                        }
                    } catch (Exception error) {
                        try { channel.close(); } catch (Exception ignored) { }
                    }
                    cursor++;
                }
                if (opened.isEmpty()) {
                    if (overflow) {
                        if (batchSize > 64) batchSize = Math.max(64, batchSize / 2);
                        else cursor++;
                    }
                    continue;
                }
                int pending = opened.size();
                long deadline = System.currentTimeMillis() + timeoutMs;
                while (pending > 0) {
                    long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) break;
                    int ready = selector.select(wait);
                    if (ready <= 0) continue;
                    java.util.Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                    while (it.hasNext()) {
                        SelectionKey key = it.next();
                        it.remove();
                        PortTarget item = (PortTarget) key.attachment();
                        SocketChannel channel = (SocketChannel) key.channel();
                        boolean connected = false;
                        try {
                            connected = channel.finishConnect();
                        } catch (Exception error) {
                            connected = false;
                        }
                        if (connected) recordOpen(open, item.ip, item.port);
                        pending--;
                        key.cancel();
                        try { channel.close(); } catch (Exception ignored) { }
                    }
                }
            } catch (Exception error) {
                Log.w(TAG, "probeTargets: " + error);
            } finally {
                for (SocketChannel channel : channels) {
                    try { channel.close(); } catch (Exception ignored) { }
                }
                if (selector != null) {
                    try { selector.close(); } catch (Exception ignored) { }
                }
            }
            if (overflow && batchSize > 64) batchSize = Math.max(64, batchSize / 2);
        }
        return open;
    }

    private Map<String, String> wsDiscovery(int token) {
        Map<String, String> result = new LinkedHashMap<String, String>();
        MulticastSocket socket = null;
        try {
            socket = new MulticastSocket(3702);
            socket.setSoTimeout(200);
            socket.setTimeToLive(4);

            InetAddress group = InetAddress.getByName("239.255.255.250");
            String probe = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\" "
                    + "xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" "
                    + "xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" "
                    + "xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\">"
                    + "<e:Header><w:MessageID>uuid:" + UUID.randomUUID().toString() + "</w:MessageID>"
                    + "<w:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To>"
                    + "<w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header>"
                    + "<e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body></e:Envelope>";
            byte[] payload = probe.getBytes("UTF-8");
            DatagramPacket request = new DatagramPacket(payload, payload.length, group, 3702);
            socket.send(request);

            byte[] buffer = new byte[8192];
            long start = System.currentTimeMillis();
            long lastPacket = 0L;
            long lastSend = start;
            long deadline = start + DISCOVERY_MAX_MS;
            while (System.currentTimeMillis() < deadline) {
                if (token != runToken) break;
                long now = System.currentTimeMillis();
                if (lastPacket > 0 && now - lastPacket >= DISCOVERY_QUIET_MS) break;
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (java.net.SocketTimeoutException timeout) {
                    if (System.currentTimeMillis() - lastSend >= DISCOVERY_RESEND_MS) {
                        try { socket.send(request); } catch (Exception ignored) { }
                        lastSend = System.currentTimeMillis();
                    }
                    continue;
                }
                lastPacket = System.currentTimeMillis();
                String xml = new String(packet.getData(), 0, packet.getLength(), "UTF-8");
                Matcher address = XADDR.matcher(xml);
                if (!address.find()) continue;
                String ip = address.group(1);
                String name = "";
                Matcher nameMatcher = NAME.matcher(xml);
                if (nameMatcher.find()) {
                    try {
                        name = java.net.URLDecoder.decode(nameMatcher.group(1), "UTF-8");
                    } catch (Exception ignored) {
                        name = nameMatcher.group(1);
                    }
                }
                if (name.isEmpty()) {
                    Matcher hardware = HARDWARE.matcher(xml);
                    if (hardware.find()) name = hardware.group(1);
                }
                result.put(ip, name);
            }
        } catch (Exception error) {
            Log.w(TAG, "wsDiscovery: " + error);
        } finally {
            if (socket != null) socket.close();
        }
        return result;
    }


    // ============================================================ 指纹发射

    private static boolean looksLikeNvr(String model) {
        if (model == null) return false;
        String upper = model.toUpperCase(java.util.Locale.US);
        if (upper.contains("NVR") || upper.contains("DVR") || upper.contains("录像机")) return true;
        return upper.startsWith("DS-7") || upper.startsWith("DS-8") || upper.startsWith("DS-9")
                || upper.startsWith("IDS-7") || upper.startsWith("IDS-8") || upper.startsWith("IDS-9");
    }

    private void emitDetailed(String ip, int[] ports, boolean onvif, String name, SadpDevice sadpInfo) {
        Fingerprint.Result fp;
        if (sadpInfo != null) {
            // 海康 SADP 是海康私有协议，能应答的就是海康摄像机 / NVR，直接用应答信息出结果，
            // 不再等 HTTP / RTSP 指纹抓取，SADP 发现的设备毫秒级显示
            fp = new Fingerprint.Result();
            fp.kind = looksLikeNvr(sadpInfo.model) ? "nvr" : "camera";
            fp.kindLabel = Fingerprint.label(fp.kind, "hikvision");
            fp.vendor = "hikvision";
            fp.camera = true;
            fp.score = 10;
            fp.hint("海康 SADP 应答");
        } else {
            fp = Fingerprint.probe(ip, ports, onvif, name == null ? "" : name);
        }
        // 只读 ONVIF GetDeviceInformation：天视通等机型网页不响应时，也能拿到真实厂商和型号。
        // SADP 已经给出海康型号，不再重复请求；其余设备拿到后同时修正品牌和摄像头判定。
        Fingerprint.OnvifInfo onvifInfo = sadpInfo == null ? Fingerprint.probeOnvif(ip, ports) : null;
        if (onvifInfo != null && onvifInfo.ok()) {
            String vendorKey = Fingerprint.vendorFromOnvif(onvifInfo.manufacturer, onvifInfo.model);
            if (!vendorKey.isEmpty()) {
                fp.vendor = vendorKey;
                if (fp.score < 10) fp.score = 10;
            } else if (fp.score < 8) {
                fp.score = 8;
            }
            fp.kind = looksLikeNvr(onvifInfo.model) ? "nvr" : "camera";
            fp.kindLabel = Fingerprint.label(fp.kind, vendorKey);
            fp.camera = true;
            fp.hint("ONVIF 设备信息");
        }
        String model = "";
        String mac = "—";
        String firmware = "—";
        String serial = "—";
        if (sadpInfo != null) {
            model = sadpInfo.model;
            mac = sadpInfo.mac.isEmpty() ? "—" : sadpInfo.mac;
            firmware = sadpInfo.softwareVersion.isEmpty() ? "—" : sadpInfo.softwareVersion;
            serial = sadpInfo.serial.isEmpty() ? "—" : sadpInfo.serial;
        }
        if (onvifInfo != null && onvifInfo.ok()) {
            if (!onvifInfo.model.isEmpty()) model = onvifInfo.model;
            if (!onvifInfo.firmware.isEmpty()) firmware = onvifInfo.firmware;
            if (!onvifInfo.serial.isEmpty()) serial = onvifInfo.serial;
        }
        if (model.isEmpty()) {
            model = name != null && !name.isEmpty() ? name : fp.title;
        }
        String vendor = fp.vendor.isEmpty() ? "" : Fingerprint.vendorLabel(fp.vendor);

        // 海康激活状态：SADP 应答自带 <Activated>，没有 SADP 时再查 /SDK/activateStatus。
        // 只有明确为 false 才标「未激活」，未知状态不误标。
        Boolean activated = sadpInfo != null ? sadpInfo.activated : null;
        if (activated == null && "hikvision".equals(fp.vendor)) {
            activated = HikActivate.activationStatus(ip, 1200, 1800);
        }
        StringBuilder json = new StringBuilder("{");
        json.append("\"ip\":").append(quote(ip));
        json.append(",\"ports\":").append(portArray(ports));
        json.append(",\"onvif\":").append(onvif);
        json.append(",\"name\":").append(quote(model));
        json.append(",\"mac\":").append(quote(mac));
        json.append(",\"firmware\":").append(quote(firmware));
        json.append(",\"serial\":").append(quote(serial));
        json.append(",\"vendor\":").append(quote(vendor));
        json.append(",\"kind\":").append(quote(fp.kind));
        json.append(",\"kindLabel\":").append(quote(fp.kindLabel));
        json.append(",\"score\":").append(fp.score);
        json.append(",\"camera\":").append(fp.camera);
        json.append(",\"hints\":").append(quote(fp.hints.toString()));
        if (activated != null) json.append(",\"activated\":").append(activated);
        json.append("}");
        call("window.__native&&window.__native.onDevice(\"scan\"," + quote(json.toString()) + ");");
        emitLine("scan", "发现 " + ip + " · " + fp.kindLabel
                + (Boolean.FALSE.equals(activated) ? "（未激活）" : "")
                + (fp.hints.length() > 0 ? "（" + fp.hints + "）" : ""), fp.camera ? "ok" : "warn");
    }

    private String portArray(int[] ports) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < ports.length; i++) {
            if (i > 0) builder.append(',');
            builder.append(ports[i]);
        }
        return builder.append(']').toString();
    }

    // ============================================================ IP 占用扫描

    private void doIpScan(String base, int token) {
        emitLine("ipscan", "扫描 " + base + ".1 - " + base + ".254 的地址占用情况", "dim");
        MacIdentifier.load(activity.getApplicationContext());
        final AtomicInteger busyCount = new AtomicInteger(0);
        final AtomicInteger doneCount = new AtomicInteger(0);
        final Set<String> busyIps = Collections.synchronizedSet(new HashSet<String>());
        final Set<String> emittedMac = Collections.synchronizedSet(new HashSet<String>());
        final Map<String, String> macMap = new ConcurrentHashMap<String, String>();
        final Map<String, String> sadpMacMap = new ConcurrentHashMap<String, String>();
        final Map<String, String> sadpModelMap = new ConcurrentHashMap<String, String>();
        final Map<String, int[]> portsMap = new ConcurrentHashMap<String, int[]>();

        // 海康 SADP 组播回报自带 MAC 和型号，是 ARP 表之外最可靠的补充来源
        Map<String, SadpDevice> sadpAll = sadpDiscovery(token);
        for (Map.Entry<String, SadpDevice> entry : sadpAll.entrySet()) {
            SadpDevice dev = entry.getValue();
            if (dev == null) continue;
            String mac = MacIdentifier.normalizeMac(dev.mac);
            if (mac != null) {
                macMap.put(entry.getKey(), mac);
                sadpMacMap.put(entry.getKey(), mac);
                if (!dev.model.isEmpty()) sadpModelMap.put(entry.getKey(), dev.model);
            }
        }
        emitLine("ipscan", "SADP 回报 " + sadpAll.size() + " 台 · 开始端口探测与 ARP 解析 …", "dim");

        // ARP 缓存轮询：端口探测 / Ping 触发内核 ARP 后，实时把 MAC 与厂商识别结果补推给前端
        final boolean[] arpDone = new boolean[]{false};
        Thread arpThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!arpDone[0] && token == runToken) {
                    macMap.putAll(MacIdentifier.readArp());
                    emitMacUpdates(busyIps, macMap, sadpMacMap, sadpModelMap, portsMap, emittedMac);
                    try { Thread.sleep(600); } catch (InterruptedException ignored) { }
                }
            }
        });
        arpThread.setDaemon(true);
        arpThread.start();

        ExecutorService pool = Executors.newFixedThreadPool(64);

        for (int i = 1; i <= 254; i++) {
            final String ip = base + "." + i;
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    if (token != runToken) return;
                    List<Integer> open = new ArrayList<Integer>();
                    for (int port : IP_SCAN_PORTS) {
                        if (token != runToken) return;
                        if (probe(ip, port, 130)) open.add(port);
                    }
                    boolean busy = !open.isEmpty();
                    if (busy) {
                        busyIps.add(ip);
                        // 端口已通说明内核已发 ARP；若还没拿到 MAC，再补一次 ICMP 促成 ARP 解析
                        if (!macMap.containsKey(ip)) pingHost(ip);
                    } else {
                        busy = pingHost(ip);
                    }
                    if (busy) busyIps.add(ip);

                    String kind = "free";
                    String kindLabel = "空闲";
                    if (busy) {
                        busyCount.incrementAndGet();
                        kind = quickKind(open);
                        kindLabel = Fingerprint.label(kind, "");
                        if (open.contains(80) || open.contains(8080)) {
                            Fingerprint.Result fp = Fingerprint.probe(ip, toArray(open), false, "");
                            if (!"unknown".equals(fp.kind) || fp.score >= 4) {
                                kind = fp.kind;
                                kindLabel = fp.kindLabel;
                            }
                        }
                    }

                    int[] ports = toArray(open);
                    if (busy) {
                        portsMap.put(ip, ports);
                        macMap.putAll(MacIdentifier.readArp());
                    }
                    String mac = busy ? safeMac(macMap.get(ip)) : "";
                    StringBuilder json = new StringBuilder("{");
                    json.append("\"ip\":").append(quote(ip));
                    json.append(",\"busy\":").append(busy);
                    json.append(",\"ports\":").append(portArray(ports));
                    json.append(",\"mac\":").append(quote(mac));
                    json.append(",\"kind\":").append(quote(kind));
                    json.append(",\"kindLabel\":").append(quote(kindLabel));
                    json.append(",\"done\":").append(doneCount.incrementAndGet());
                    json.append(",\"busyCount\":").append(busyCount.get());
                    json.append("}");
                    call("window.__native&&window.__native.onIp(" + quote(json.toString()) + ");");
                }
            });
        }

        pool.shutdown();
        try {
            pool.awaitTermination(240, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            // ignore
        }
        arpDone[0] = true;
        macMap.putAll(MacIdentifier.readArp());
        emitMacUpdates(busyIps, macMap, sadpMacMap, sadpModelMap, portsMap, emittedMac);
        if (token != runToken) return;
        int busy = busyCount.get();
        int macHits = emittedMac.size();
        emitLine("ipscan", "扫描完成 · 已占用 " + busy + " 个 · 空闲 " + (254 - busy)
                + " 个 · MAC 识别 " + macHits + " 个", "ok");
        emitDone("ipscan");
    }

    private static String safeMac(String mac) {
        String value = MacIdentifier.normalizeMac(mac);
        return value == null ? "" : value;
    }

    /** 把新解析出的 MAC 连同 OUI 厂商 / 设备类型判断批量推给前端。 */
    private void emitMacUpdates(Set<String> busyIps, Map<String, String> macMap,
                                Map<String, String> sadpMacMap, Map<String, String> sadpModelMap,
                                Map<String, int[]> portsMap, Set<String> emittedMac) {
        StringBuilder array = new StringBuilder("[");
        boolean first = true;
        synchronized (busyIps) {
            for (String ip : busyIps) {
                String mac = safeMac(macMap.get(ip));
                if (mac.isEmpty()) continue;
                String sadpMac = sadpMacMap.get(ip);
                String sadpModel = sadpModelMap.get(ip);
                String key = ip + "|" + mac + "|" + (sadpModel == null ? "" : sadpModel);
                if (!emittedMac.add(key)) continue;
                String source = mac.equals(sadpMac) ? "SADP" : "ARP";
                int[] ports = portsMap.get(ip);
                if (ports == null) ports = new int[0];
                MacIdentifier.Info info = MacIdentifier.identify(ip, mac, ports, sadpModel, source);
                if (!first) array.append(',');
                first = false;
                array.append("{\"ip\":").append(quote(ip));
                array.append(",\"busy\":true");
                array.append(",\"mac\":").append(quote(info.mac));
                array.append(",\"vendor\":").append(quote(info.vendor));
                array.append(",\"brand\":").append(quote(info.brand));
                array.append(",\"kind\":").append(quote(info.kind));
                array.append(",\"kindLabel\":").append(quote(info.kindLabel));
                array.append(",\"confidence\":").append(quote(info.confidence));
                array.append(",\"source\":").append(quote(info.source));
                array.append(",\"hint\":").append(quote(info.hint));
                array.append(",\"randomized\":").append(info.randomized).append('}');
            }
        }
        if (first) return;
        array.append(']');
        call("window.__native&&window.__native.onIpMac(" + quote(array.toString()) + ");");
    }

    private String quickKind(List<Integer> ports) {
        if (ports.contains(554) || ports.contains(8000) || ports.contains(37777) || ports.contains(34567)) {
            return "camera";
        }
        if (ports.contains(445) || ports.contains(3389) || ports.contains(22) || ports.contains(139)) {
            return "pc";
        }
        if (ports.contains(9100)) return "printer";
        return "unknown";
    }

    private int[] toArray(List<Integer> list) {
        int[] array = new int[list.size()];
        for (int i = 0; i < array.length; i++) array[i] = list.get(i);
        return array;
    }

    private boolean pingHost(String ip) {
        String output = exec("ping -c 1 -W 1 " + ip);
        return output.contains("ttl=") || output.contains("TTL=") || output.contains("time=");
    }

    // ============================================================ 海康 SADP

    static class SadpDevice {
        String ip = "";
        String mac = "";
        String model = "";
        String serial = "";
        String softwareVersion = "";
        Boolean activated = null;
    }

    private Map<String, SadpDevice> sadpDiscovery(int token) {
        Map<String, SadpDevice> result = new LinkedHashMap<String, SadpDevice>();
        MulticastSocket socket = null;
        try {
            socket = new MulticastSocket(37020);
            socket.setSoTimeout(200);
            socket.setTimeToLive(4);
            InetAddress group = InetAddress.getByName("239.255.255.250");
            String probe = "<?xml version=\"1.0\" encoding=\"utf-8\"?><Probe><Uuid>"
                    + UUID.randomUUID().toString().toUpperCase() + "</Uuid><Types>inquiry</Types></Probe>";
            byte[] payload = probe.getBytes("UTF-8");
            DatagramPacket request = new DatagramPacket(payload, payload.length, group, 37020);
            socket.send(request);

            byte[] buffer = new byte[4096];
            long start = System.currentTimeMillis();
            long lastPacket = 0L;
            long lastSend = start;
            long deadline = start + DISCOVERY_MAX_MS;
            while (System.currentTimeMillis() < deadline) {
                if (token != runToken) break;
                long now = System.currentTimeMillis();
                if (lastPacket > 0 && now - lastPacket >= DISCOVERY_QUIET_MS) break;
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (java.net.SocketTimeoutException timeout) {
                    if (System.currentTimeMillis() - lastSend >= DISCOVERY_RESEND_MS) {
                        try { socket.send(request); } catch (Exception ignored) { }
                        lastSend = System.currentTimeMillis();
                    }
                    continue;
                }
                lastPacket = System.currentTimeMillis();
                String xml = new String(packet.getData(), 0, packet.getLength(), "UTF-8");
                SadpDevice device = parseSadp(xml);
                if (device != null && !device.ip.isEmpty()) {
                    result.put(device.ip, device);
                }
            }
        } catch (Exception error) {
            Log.w(TAG, "sadp: " + error);
        } finally {
            if (socket != null) socket.close();
        }
        return result;
    }

    private SadpDevice parseSadp(String xml) {
        if (xml == null || !xml.contains("ProbeMatch")) return null;
        SadpDevice device = new SadpDevice();
        device.ip = sadpValue(xml, "IPv4Address");
        device.mac = sadpValue(xml, "MAC");
        device.model = sadpValue(xml, "DeviceDescription");
        device.serial = sadpValue(xml, "SerialNo");
        if (device.serial.isEmpty()) device.serial = sadpValue(xml, "DeviceSN");
        device.softwareVersion = sadpValue(xml, "SoftwareVersion");
        String activated = sadpValue(xml, "Activated");
        if ("true".equalsIgnoreCase(activated)) device.activated = Boolean.TRUE;
        else if ("false".equalsIgnoreCase(activated)) device.activated = Boolean.FALSE;
        return device;
    }

    private String sadpValue(String xml, String tag) {
        Matcher matcher = Pattern.compile("<" + tag + ">([^<]*)</" + tag + ">").matcher(xml);
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    private boolean probe(String ip, int port, int timeout) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(ip, port), timeout);
            return true;
        } catch (Exception error) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    private String localPrefix() {
        String ip = localIp();
        int dot = ip.lastIndexOf('.');
        return dot > 0 ? ip.substring(0, dot) : "192.168.1";
    }

    // ---------------------------------------------------------------- Ping

    @JavascriptInterface
    public void ping(final String host, final int count) {
        if (!safeHost(host)) {
            emitLine("ping", "非法目标地址: " + host, "err");
            emitDone("ping");
            return;
        }
        final int token = ++runToken;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                final int total = Math.max(1, Math.min(500, count));
                emitLine("ping", "正在 Ping " + host + " 具有 32 字节的数据:", "plain");
                long[] acc = new long[3]; // receive, lost, sum
                int[] range = new int[]{Integer.MAX_VALUE, 0}; // min, max
                boolean stopped = streamPing(host, total, "0.2", token, acc, range);
                if (!stopped && acc[0] + acc[1] == 0) {
                    // 个别机型不支持 200ms 间隔，退回 1s 间隔重跑一次
                    acc = new long[3];
                    range = new int[]{Integer.MAX_VALUE, 0};
                    stopped = streamPing(host, total, "1", token, acc, range);
                }
                int receive = (int) acc[0];
                int lost = (int) acc[1];
                if (stopped) {
                    emitLine("ping", "^C 已中断", "warn");
                }
                int sent = receive + lost;
                if (sent > 0) {
                    emitLine("ping", "", "dim");
                    emitLine("ping", host + " 的 Ping 统计信息:", "dim");
                    emitLine("ping", "    数据包: 已发送 = " + sent + "，已接收 = " + receive + "，丢失 = " + lost
                            + " (" + (lost * 100 / sent) + "% 丢失)", "dim");
                    if (receive > 0) {
                        emitLine("ping", "    最短 = " + range[0] + "ms，最长 = " + range[1] + "ms，平均 = "
                                + (acc[2] / receive) + "ms", "dim");
                    }
                } else if (!stopped) {
                    emitLine("ping", "Ping 无任何回包，请检查目标地址与网络。", "warn");
                }
                emitDone("ping");
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * 单个 ping 进程连续发包并逐行回显。
     * 早先的实现是「每包起一个 ping 进程」，Android 上反复建 socket 会让网关的 ICMP 回包偶发被丢，
     * 表现为 10%~15% 的假丢包；换成单进程 + 固定间隔后与电脑端结果一致。
     *
     * @return true 表示被用户中断
     */
    private boolean streamPing(String host, int total, String interval, int token, long[] acc, int[] range) {
        Process process = null;
        try {
            process = Runtime.getRuntime().exec("ping -c " + total + " -i " + interval + " -W 2 " + host);
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                if (token != runToken) {
                    return true;
                }
                boolean reply = line.indexOf("time=") >= 0 || line.indexOf("time<") >= 0;
                boolean timeout = (line.indexOf("nreachable") >= 0 || line.contains("超时"))
                        && line.indexOf("icmp_seq") >= 0;
                if (!reply && !timeout) continue;
                Integer ms = reply ? parseTime(line) : null;
                if (ms == null) {
                    acc[1]++;
                    emitLine("ping", "请求超时。", "warn");
                } else {
                    acc[0]++;
                    acc[2] += ms;
                    range[0] = Math.min(range[0], ms);
                    range[1] = Math.max(range[1], ms);
                    emitLine("ping", "来自 " + host + " 的回复: 字节=32 时间=" + ms + "ms TTL=64", "ok");
                }
            }
        } catch (Exception error) {
            emitLine("ping", "Ping 执行失败: " + error.getMessage(), "err");
        } finally {
            if (process != null) process.destroy();
        }
        return token != runToken;
    }

    // -------------------------------------------------------------- Tracert

    @JavascriptInterface
    public void tracert(final String host) {
        if (!safeHost(host)) {
            emitLine("tracert", "非法目标地址: " + host, "err");
            emitDone("tracert");
            return;
        }
        final int token = ++runToken;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                emitLine("tracert", "通过最多 15 个跃点跟踪到 " + host + " 的路由:", "plain");
                boolean reached = false;
                for (int ttl = 1; ttl <= 15; ttl++) {
                    if (token != runToken || reached) break;
                    String output = exec("ping -c 1 -W 2 -t " + ttl + " " + host);
                    Integer ms = parseTime(output);
                    String hop = "*";
                    if (ms != null) {
                        hop = host;
                        reached = true;
                    } else {
                        Matcher from = FROM.matcher(output);
                        if (from.find()) hop = from.group(1);
                    }
                    String time = ms != null ? pad(ms + " ms", 10) : pad("请求超时", 10);
                    emitLine("tracert", pad(String.valueOf(ttl), 3) + "    " + time + hop, ms != null ? "ok" : "plain");
                }
                emitLine("tracert", "", "dim");
                emitLine("tracert", "跟踪完成。", "dim");
                emitDone("tracert");
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    // --------------------------------------------------------------- 工具

    private String exec(String command) {
        StringBuilder builder = new StringBuilder();
        try {
            Process process = Runtime.getRuntime().exec(command);
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                builder.append(line).append('\n');
            }
            BufferedReader errorReader = new BufferedReader(new InputStreamReader(process.getErrorStream()));
            while ((line = errorReader.readLine()) != null) {
                builder.append(line).append('\n');
            }
            process.waitFor();
        } catch (Exception error) {
            builder.append("执行失败: ").append(error.getMessage());
        }
        return builder.toString();
    }

    private boolean safeHost(String host) {
        return host != null && host.matches("[0-9A-Za-z._-]{1,64}");
    }

    private Integer parseTime(String output) {
        if (output == null) return null;
        Matcher matcher = PING_TIME.matcher(output);
        if (!matcher.find()) return null;
        try {
            return (int) Math.round(Double.parseDouble(matcher.group(1)));
        } catch (Exception error) {
            return null;
        }
    }

    private String pad(String value, int width) {
        StringBuilder builder = new StringBuilder(value);
        while (builder.length() < width) builder.append(' ');
        return builder.toString();
    }

    private static String quote(String value) {
        if (value == null) return "\"\"";
        StringBuilder builder = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    builder.append("\\\"");
                    break;
                case '\\':
                    builder.append("\\\\");
                    break;
                case '\n':
                    builder.append("\\n");
                    break;
                case '\r':
                    break;
                case '\t':
                    builder.append(' ');
                    break;
                default:
                    if (c < 0x20) {
                        builder.append(' ');
                    } else {
                        builder.append(c);
                    }
            }
        }
        return builder.append('"').toString();
    }

    private void call(final String script) {
        web.post(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript(script, null);
            }
        });
    }

    private void emitLine(String task, String text, String tone) {
        call("window.__native&&window.__native.onLine(" + quote(task) + "," + quote(text) + "," + quote(tone) + ");");
    }

    private void emitDone(String task) {
        call("window.__native&&window.__native.onDone(" + quote(task) + ");");
    }

    private void emitDevice(String ip, int[] ports, boolean onvif, String name) {
        StringBuilder list = new StringBuilder("[");
        for (int i = 0; i < ports.length; i++) {
            if (i > 0) list.append(',');
            list.append(ports[i]);
        }
        list.append(']');
        String json = "{\"ip\":" + quote(ip) + ",\"ports\":" + list + ",\"onvif\":" + onvif + ",\"name\":" + quote(name)
                + "}";
        call("window.__native&&window.__native.onDevice(\"scan\"," + quote(json) + ");");
    }
}
