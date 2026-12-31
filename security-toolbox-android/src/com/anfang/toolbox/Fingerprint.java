package com.anfang.toolbox;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Locale;

/**
 * 设备指纹识别：靠 HTTP 头/标题 + RTSP 应答 + 端口组合判断这台 IP 到底是什么，
 * 避免把所有开了 80 端口的路由器、打印机、NAS 都当成摄像头。
 *
 * 输出 kind：camera / nvr / router / printer / nas / switch / pc / unknown
 */
public class Fingerprint {

    public static class Result {
        public String kind = "unknown";
        public String kindLabel = "未知设备";
        public String vendor = "";
        public String title = "";
        public String server = "";
        public int score = 0;
        public boolean camera;
        public final StringBuilder hints = new StringBuilder();

        void hint(String text) {
            if (hints.length() > 0) hints.append(" · ");
            hints.append(text);
        }
    }

    /** 设备发现阶段通过只读 ONVIF GetDeviceInformation 拿到的厂商 / 型号 / 固件。 */
    public static class OnvifInfo {
        public String manufacturer = "";
        public String model = "";
        public String firmware = "";
        public String serial = "";
        public String hardware = "";

        public boolean ok() {
            return !manufacturer.isEmpty() || !model.isEmpty();
        }
    }

    private static final int[] CAMERA_PORTS = {554, 8000, 37777, 34567, 8899, 2020, 8001};
    private static final int[] ONVIF_PORTS = {80, 8080, 8000, 2020, 81};

    public static Result probe(String ip, int[] ports, boolean onvifAnswer, String discoveryName) {
        Result result = new Result();
        String http = readHttp(ip, pickHttpPort(ports));
        String rtsp = has(ports, 554) ? readRtsp(ip) : "";

        if (onvifAnswer) {
            result.score += 5;
            result.hint("ONVIF 应答");
        }

        // RTSP 是摄像头最短的那块木板：只要 554 上跑着 RTSP 服务（哪怕是 401 要认证），
        // 基本就是摄像机/NVR。海康的 OPTIONS 一定回 401，过去只认 200 会漏掉整机。
        boolean rtspSpeaks = rtsp.contains("RTSP/1.0");
        String rtspRealm = header(rtsp, "www-authenticate");
        if (rtsp.contains("RTSP/1.0 200")) {
            result.score += 4;
            result.hint("RTSP 200");
        } else if (rtsp.contains("RTSP/1.0 401") || rtsp.contains("RTSP/1.0 403")) {
            result.score += 4;
            result.hint("RTSP 需认证" + (rtspRealm.isEmpty() ? "" : "（" + briefRealm(rtspRealm) + "）"));
        } else if (rtspSpeaks) {
            result.score += 2;
            result.hint("RTSP 应答");
        }
        for (int port : CAMERA_PORTS) {
            if (has(ports, port)) {
                // 554 本身就是摄像头的强特征，以前给 0 分是漏检的主因之一
                result.score += 2;
                result.hint(port + " 端口开放");
            }
        }
        // 海康 8000（私有 SDK）+ 大华 37777 这类"安防私有协议端口"，与 554 同时出现时再补一刀
        if (has(ports, 554) && (has(ports, 8000) || has(ports, 37777))) {
            result.score += 2;
            result.hint("安防端口组合");
        }

        String status = firstLine(http);
        result.server = header(http, "server");
        result.title = title(http);
        String realm = header(http, "www-authenticate");

        String haystack = (result.title + " " + result.server + " " + realm + " " + status + " "
                + (discoveryName == null ? "" : discoveryName) + " " + http + " " + rtspRealm + " " + rtsp)
                .toLowerCase(Locale.US);
        boolean hasBody = http.length() > 20;

        String vendor = detectVendor(haystack);
        result.vendor = vendor;

        if (!vendor.isEmpty() && isCameraVendor(vendor)) {
            result.kind = vendor.endsWith("_nvr") ? "nvr" : "camera";
            result.score += 3;
            result.hint("厂商特征 " + vendorLabel(vendor));
        } else if (detect(haystack, "printer", "打印机", "laserjet", "epson", "brother", "cups")) {
            result.kind = "printer";
            result.score -= 6;
            result.hint("打印设备特征");
        } else if (detect(haystack, "synology", "群晖", "qnap", "威联通", "fnos", "飞牛", "truenas",
                "openmediavault", "unraid", "nas")) {
            result.kind = "nas";
            result.score -= 6;
            result.hint("NAS 特征");
        } else if (detect(haystack, "switch", "交换机", "h3c", "ruijie", "锐捷")) {
            result.kind = "switch";
            result.score -= 5;
            result.hint("交换机特征");
        } else if (detect(haystack, "router", "路由", "wireless", "wi-fi", "wifi", "echolife", "hg8145",
                "天翼网关", "miwifi", "tenda", "netgear", "dlink", "d-link", "linksys", "asus")) {
            result.kind = "router";
            result.score -= 6;
            result.hint("路由器特征");
        } else if (has(ports, 445) || has(ports, 3389) || has(ports, 139)) {
            result.kind = "pc";
            result.score -= 3;
            result.hint("SMB/RDP 端口");
        }

        if ("unknown".equals(result.kind)) {
            if (result.score >= 5) {
                result.kind = "camera";
            } else if (hasBody && result.score <= 0 && has(ports, 80)) {
                result.kind = "unknown";
                result.hint("仅 Web 服务，无摄像头特征");
            }
        }

        result.camera = "camera".equals(result.kind) || "nvr".equals(result.kind);
        result.kindLabel = label(result.kind, result.vendor);
        if (!discoveryName.isEmpty() && result.title.isEmpty()) {
            result.title = discoveryName;
        }
        return result;
    }

    public static String label(String kind, String vendor) {
        if ("camera".equals(kind)) return "网络摄像机";
        if ("nvr".equals(kind)) return "硬盘录像机";
        if ("router".equals(kind)) return "路由器 / 网关";
        if ("printer".equals(kind)) return "打印机";
        if ("nas".equals(kind)) return "NAS 存储";
        if ("switch".equals(kind)) return "交换机";
        if ("pc".equals(kind)) return "电脑 / 服务器";
        return "未知 Web 设备";
    }

    public static String vendorLabel(String vendor) {
        String base = vendor.endsWith("_nvr") ? vendor.substring(0, vendor.length() - 4) : vendor;
        if ("hikvision".equals(base)) return "海康威视";
        if ("dahua".equals(base)) return "大华";
        if ("uniview".equals(base)) return "宇视";
        if ("tvt".equals(base)) return "天视通";
        if ("xiongmai".equals(base)) return "雄迈";
        if ("tplink".equals(base)) return "TP-LINK";
        if ("mercury".equals(base)) return "水星";
        if ("tiandy".equals(base)) return "天地伟业";
        if ("tenda".equals(base)) return "腾达";
        if ("huawei".equals(base)) return "华为";
        return base;
    }

    public static boolean isCameraVendor(String vendor) {
        return "hikvision".equals(vendor) || "dahua".equals(vendor) || "uniview".equals(vendor)
                || "tvt".equals(vendor) || "xiongmai".equals(vendor) || "tplink".equals(vendor)
                || "mercury".equals(vendor) || "tiandy".equals(vendor) || "hikvision_nvr".equals(vendor)
                || "dahua_nvr".equals(vendor) || "uniview_nvr".equals(vendor) || "tvt_nvr".equals(vendor);
    }

    /**
     * 匿名 ONVIF GetDeviceInformation。只读请求，不改任何配置，所以不会触发设备重启。
     * 天视通（以及不少国产 ONVIF 机型）即使网页打不开，也会在 /onvif/device_service
     * 上直接返回 Manufacturer / Model / FirmwareVersion，扫描阶段用它补全品牌和型号。
     */
    public static OnvifInfo probeOnvif(String ip, int[] ports) {
        OnvifInfo info = new OnvifInfo();
        for (int port : ONVIF_PORTS) {
            if (!has(ports, port)) continue;
            String xml = readOnvifInfo(ip, port);
            if (xml.isEmpty()) continue;
            info.manufacturer = cleanXml(Onvif.text(xml, "Manufacturer"));
            info.model = cleanXml(Onvif.text(xml, "Model"));
            info.firmware = cleanXml(Onvif.text(xml, "FirmwareVersion"));
            info.serial = cleanXml(Onvif.text(xml, "SerialNumber"));
            info.hardware = cleanXml(Onvif.text(xml, "HardwareId"));
            if (info.model.isEmpty()) info.model = info.hardware;
            if (info.ok()) return info;
        }
        return info;
    }

    /** 用 ONVIF 返回的 Manufacturer / Model 判断品牌，天视通型号前缀 TD/TB/TH/TW/TR 也按天视通处理。 */
    public static String vendorFromOnvif(String manufacturer, String model) {
        String maker = manufacturer == null ? "" : manufacturer.toLowerCase(Locale.US);
        String modelText = model == null ? "" : model;
        String upper = modelText.toUpperCase(Locale.US);
        if (maker.contains("tvt") || maker.contains("topsee") || maker.contains("seetong")
                || maker.contains("tpsee") || maker.contains("天视通")
                || upper.matches("^(TD|TB|TH|TW|TR)-?[0-9].*")) {
            return "tvt";
        }
        return detectVendor((maker + " " + modelText).toLowerCase(Locale.US));
    }

    private static String readOnvifInfo(String ip, int port) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(ip, port), 550);
            socket.setSoTimeout(900);
            String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" "
                    + "xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\">"
                    + "<s:Body><tds:GetDeviceInformation/></s:Body></s:Envelope>";
            byte[] payload = body.getBytes("UTF-8");
            String host = port == 80 ? ip : ip + ":" + port;
            String request = "POST /onvif/device_service HTTP/1.1\r\n"
                    + "Host: " + host + "\r\n"
                    + "Content-Type: application/soap+xml; charset=utf-8\r\n"
                    + "Content-Length: " + payload.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes("UTF-8"));
            out.write(payload);
            out.flush();
            return read(socket, 16384);
        } catch (Exception error) {
            return "";
        } finally {
            close(socket);
        }
    }

    private static String cleanXml(String value) {
        if (value == null) return "";
        return value.replace("&#xA;", " ").replace("&#xD;", " ")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").trim();
    }

    private static String detectVendor(String text) {
        // 摄像机厂商（顺序敏感：先认专用特征，再认通用特征）
        // 海康后台首页常常是个空壳：<title></title> + 脚本跳 /doc/page/login.asp，Server: webserver，
        // 这就是很典型的"认不出品牌但确实是海康"的形态，必须按特征收进来。
        if (text.contains("doc/page") || text.contains("login.asp") || text.contains("isapi")
                || text.contains("streaming/channels")) {
            return text.contains("nvr") || text.contains("dvr") ? "hikvision_nvr" : "hikvision";
        }
        if (text.contains("hikvision") || text.contains("app-webs") || text.contains("dvrdvs")
                || text.contains("ivms") || text.contains("海康") || text.contains("ip camera(")) {
            return text.contains("nvr") || text.contains("dvr") ? "hikvision_nvr" : "hikvision";
        }
        if (text.contains("天视通") || text.contains("tvt") || text.contains("topsee")
                || text.contains("seetong") || text.contains("tpsee")) return "tvt";
        if (text.contains("netsurveillance") || text.contains("uc-httpd") || text.contains("xiongmai")
                || text.contains("雄迈") || text.contains("sofia")) return "xiongmai";
        if (text.contains("dahua") || text.contains("大华") || text.contains("general_hd")) return "dahua";
        if (text.contains("uniview") || text.contains("unv ") || text.contains("宇视")) return "uniview";
        if (text.contains("tiandy") || text.contains("天地伟业")) return "tiandy";
        if (text.contains("vigi") || text.contains("tp-link") || text.contains("tplink")) return "tplink";
        if (text.contains("mercury") || text.contains("水星")) return "mercury";
        if (text.contains("tenda")) return "tenda";
        if (text.contains("echolife") || text.contains("huawei")) return "huawei";
        return "";
    }

    private static String briefRealm(String authHeader) {
        String text = authHeader.toLowerCase(Locale.US);
        int at = text.indexOf("realm=");
        if (at < 0) return authHeader.length() > 24 ? authHeader.substring(0, 24) : authHeader;
        String rest = authHeader.substring(at + 6).replace("\"", "").trim();
        int cut = rest.indexOf(',');
        if (cut > 0) rest = rest.substring(0, cut);
        return rest.length() > 28 ? rest.substring(0, 28) : rest;
    }

    private static boolean detect(String text, String... keys) {
        for (String key : keys) {
            if (text.contains(key)) return true;
        }
        return false;
    }

    private static boolean has(int[] ports, int port) {
        if (ports == null) return false;
        for (int item : ports) {
            if (item == port) return true;
        }
        return false;
    }

    private static int pickHttpPort(int[] ports) {
        if (has(ports, 80)) return 80;
        if (has(ports, 8080)) return 8080;
        if (has(ports, 8000)) return 8000;
        if (has(ports, 81)) return 81;
        if (has(ports, 443)) return 443;
        return 0;
    }

    // ============================================== 抓取

    private static String readHttp(String ip, int port) {
        if (port <= 0) return "";
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(ip, port), 450);
            socket.setSoTimeout(650);
            OutputStream out = socket.getOutputStream();
            String request = "GET / HTTP/1.1\r\nHost: " + ip + "\r\nUser-Agent: Mozilla/5.0 (Linux; Android) "
                    + "SecurityKit/1.2\r\nAccept: text/html,application/xhtml+xml,*/*\r\nConnection: close\r\n\r\n";
            out.write(request.getBytes("UTF-8"));
            out.flush();
            return read(socket, 6144);
        } catch (Exception error) {
            return "";
        } finally {
            close(socket);
        }
    }

    private static String readRtsp(String ip) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(ip, 554), 450);
            socket.setSoTimeout(650);
            OutputStream out = socket.getOutputStream();
            out.write(("OPTIONS rtsp://" + ip + ":554/ RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: SecurityKit/1.2\r\n\r\n")
                    .getBytes("UTF-8"));
            out.flush();
            return read(socket, 1024);
        } catch (Exception error) {
            return "";
        } finally {
            close(socket);
        }
    }

    private static String read(Socket socket, int limit) {
        try {
            InputStream input = socket.getInputStream();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[1024];
            int total = 0;
            while (total < limit) {
                int read = input.read(chunk);
                if (read <= 0) break;
                buffer.write(chunk, 0, read);
                total += read;
                String text = buffer.toString("UTF-8");
                if (text.contains("</title>") && total > 600) break;
            }
            return buffer.toString("UTF-8");
        } catch (Exception error) {
            return "";
        }
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static String firstLine(String http) {
        int index = http.indexOf("\r\n");
        return index > 0 ? http.substring(0, index) : "";
    }

    private static String header(String http, String name) {
        String[] lines = http.split("\r\n");
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            if (line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return "";
    }

    private static String title(String http) {
        String lower = http.toLowerCase(Locale.US);
        int start = lower.indexOf("<title");
        if (start < 0) return "";
        int open = http.indexOf('>', start);
        int close = lower.indexOf("</title>", open);
        if (open < 0) return "";
        if (close < 0) close = Math.min(http.length(), open + 60);
        return http.substring(Math.min(open + 1, http.length()), Math.min(close, http.length())).trim();
    }
}
