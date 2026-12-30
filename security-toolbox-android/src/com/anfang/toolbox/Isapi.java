package com.anfang.toolbox;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 海康威视 ISAPI（HTTP Digest）通道。
 *
 * 为什么不用 ONVIF：
 * 1) ONVIF 的 VideoEncoderConfiguration 在本系列 IPC 上只暴露 H.264 能力，报的编码格式和实际码流不一致
 *    （实测设备在用 H.265，ONVIF 却说 H264）；ISAPI 的 videoCodecType 才是设备真实配置。
 * 2) ONVIF 的 SetVideoEncoderConfiguration / SetOSD 要求账号是「管理员」级，普通 ONVIF 用户一律
 *    回 ter:NotAuthorized；ISAPI 用设备管理员账号直接写，稳定生效。
 */
public class Isapi {

    private static final String TAG = "AnFangIsapi";
    private static final Pattern CHALLENGE_REALM = Pattern.compile("realm=\"([^\"]*)\"");
    private static final Pattern CHALLENGE_NONCE = Pattern.compile("nonce=\"([^\"]*)\"");
    private static final Pattern CHALLENGE_QOP = Pattern.compile("qop=\"([^\"]*)\"");

    private final String ip;
    private final String user;
    private final String pass;

    public Isapi(String ip, String user, String pass) {
        this.ip = ip;
        this.user = user == null ? "" : user;
        this.pass = pass == null ? "" : pass;
    }

    public static final String P_DEVICE_INFO = "/ISAPI/System/deviceInfo";
    public static final String P_CHANNEL = "/ISAPI/Streaming/channels/101";
    public static final String P_OVERLAYS = "/ISAPI/System/Video/inputs/channels/1/overlays";
    public static final String P_LIGHT = "/ISAPI/Image/channels/1/supplementLight";
    public static final String P_LIGHT_CAP = "/ISAPI/Image/channels/1/supplementLight/capabilities";
    public static final String P_TIME = "/ISAPI/System/time";
    public static final String P_STATUS = "/ISAPI/System/status";
    public static final String P_NTP = "/ISAPI/System/time/ntpServers/1";
    public static final String P_REBOOT = "/ISAPI/System/reboot";
    public static final String P_RESET = "/ISAPI/System/factoryReset";
    public static final String P_USERS = "/ISAPI/Security/users";
    public static final String P_NETWORK = "/ISAPI/System/Network/interfaces/1";

    /** 判断设备是否支持 ISAPI 且账号可用（设备管理员）。 */
    public boolean available() {
        try {
            String body = get(P_DEVICE_INFO);
            return body != null && body.contains("<DeviceInfo");
        } catch (Exception error) {
            return false;
        }
    }

    /** 读取设备真实信息（型号/固件/编码/通道名），返回与 ONVIF 同构的 JSON。 */
    public String infoJson() throws IsapiException {
        String info = get(P_DEVICE_INFO);
        String channel = get(P_CHANNEL);
        String overlays = "";
        try {
            overlays = get(P_OVERLAYS);
        } catch (Exception ignored) {
            // 叠加配置取不到不影响主体信息
        }
        String light = "";
        String lightCap = "";
        try {
            light = get(P_LIGHT);
            lightCap = get(P_LIGHT_CAP);
        } catch (Exception ignored) {
            // 单红外机型没有补光灯配置，属正常
        }

        String time = "";
        String status = "";
        String ntp = "";
        try {
            time = get(P_TIME);
            status = get(P_STATUS);
            ntp = get(P_NTP);
        } catch (Exception ignored) {
            // 维护信息读不到不影响其它页面
        }

        String model = tag(info, "model");
        if (model.isEmpty()) model = tag(info, "deviceType");
        String serial = tag(info, "serialNumber");
        String firmware = tag(info, "firmwareVersion");
        String released = tag(info, "firmwareReleasedDate");
        if (!released.isEmpty()) firmware = firmware + " " + released;

        String channelName = tag(channel, "channelName");
        String codec = tag(channel, "videoCodecType");
        int width = toInt(tag(channel, "videoResolutionWidth"), 0);
        int height = toInt(tag(channel, "videoResolutionHeight"), 0);
        int rate = toInt(tag(channel, "maxFrameRate"), 0);
        int fps = rate > 200 ? Math.round(rate / 100f) : rate;
        String bitrateText = tag(channel, "constantBitRate");
        if (bitrateText.isEmpty()) bitrateText = tag(channel, "vbrUpperCap");
        int bitrate = toInt(bitrateText, 0);

        int posX = toInt(tag(overlays, "positionX"), 0);
        int posY = toInt(tag(overlays, "positionY"), 0);
        // overlays 里的第一个 positionX/Y 属于时间叠加；通道名在 channelNameOverlay 段内
        Matcher nameBlock = Pattern.compile("<channelNameOverlay[^>]*>(.*?)</channelNameOverlay>", Pattern.DOTALL).matcher(overlays);
        if (nameBlock.find()) {
            String block = nameBlock.group(1);
            posX = toInt(tag(block, "positionX"), posX);
            posY = toInt(tag(block, "positionY"), posY);
            String overlayName = tag(block, "name");
            if (!overlayName.isEmpty()) channelName = overlayName;
        }
        boolean osdOn = overlays.contains("<channelNameOverlay") && !overlays.contains("<enabled>false</enabled><positionX>512");

        StringBuilder json = new StringBuilder("{");
        json.append("\"manufacturer\":\"HIKVISION\"");
        json.append(",\"model\":").append(q(model));
        json.append(",\"firmware\":").append(q(firmware));
        json.append(",\"serial\":").append(q(serial));
        json.append(",\"hardware\":").append(q(""));
        json.append(",\"channelName\":").append(q(channelName));
        json.append(",\"encoder\":{");
        json.append("\"width\":").append(width);
        json.append(",\"height\":").append(height);
        json.append(",\"fps\":").append(fps);
        json.append(",\"bitrate\":").append(bitrate);
        json.append(",\"encoding\":").append(q(codec));
        json.append("}");
        json.append(",\"osd\":{");
        json.append("\"text\":").append(q(channelName));
        json.append(",\"position\":").append(q(positionOf(posX, posY)));
        json.append(",\"positionX\":").append(posX);
        json.append(",\"positionY\":").append(posY);
        json.append(",\"enabled\":").append(osdOn);
        json.append(",\"supported\":").append(!overlays.isEmpty());
        json.append("}");
        String lightMode = tag(light, "supplementLightMode");
        json.append(",\"light\":{");
        json.append("\"mode\":").append(q(lightMode));
        json.append(",\"supported\":").append(!lightMode.isEmpty());
        json.append(",\"modes\":").append(q(tagAttr(lightCap, "supplementLightMode")));
        json.append(",\"whiteBrightness\":").append(toInt(tag(light, "whiteLightBrightness"), 100));
        json.append(",\"irBrightness\":").append(toInt(tag(light, "irLightBrightness"), 100));
        json.append("}");
        json.append(",\"maint\":{");
        json.append("\"timeMode\":").append(q(tag(time, "timeMode")));
        json.append(",\"localTime\":").append(q(tag(time, "localTime")));
        json.append(",\"timeZone\":").append(q(tag(time, "timeZone")));
        json.append(",\"uptime\":").append(toInt(tag(status, "deviceUpTime"), 0));
        json.append(",\"ntpServer\":").append(q(tag(ntp, "hostName")));
        json.append("}");
        json.append(",\"via\":\"isapi\"");
        json.append("}");
        return json.toString();
    }

    /** 下发编码参数：encoding(H264/H265)、width、height、fps、bitrate。 */
    public String setEncoder(String payload) throws IsapiException {
        String raw = get(P_CHANNEL);
        if (raw.isEmpty() || !raw.contains("<StreamingChannel")) {
            throw new IsapiException("设备未返回码流配置，无法修改编码");
        }
        String wanted = jsonValue(payload, "encoding", "").trim().toUpperCase(Locale.US);
        int width = toInt(jsonValue(payload, "width", tag(raw, "videoResolutionWidth")), 0);
        int height = toInt(jsonValue(payload, "height", tag(raw, "videoResolutionHeight")), 0);
        int fps = toInt(jsonValue(payload, "fps", "0"), 0);
        int bitrate = toInt(jsonValue(payload, "bitrate", "0"), 0);

        String patched = raw;
        if (!wanted.isEmpty()) {
            String token = wanted.contains("265") || "HEVC".equals(wanted) ? "H.265" : "H.264";
            patched = replaceTag(patched, "videoCodecType", token);
        }
        if (width > 0 && height > 0) {
            patched = replaceTag(patched, "videoResolutionWidth", String.valueOf(width));
            patched = replaceTag(patched, "videoResolutionHeight", String.valueOf(height));
        }
        if (fps > 0) {
            patched = replaceTag(patched, "maxFrameRate", String.valueOf(fps * 100));
        }
        if (bitrate > 0) {
            if (patched.contains("<constantBitRate>")) {
                patched = replaceTag(patched, "constantBitRate", String.valueOf(bitrate));
            } else if (patched.contains("<vbrUpperCap>")) {
                patched = replaceTag(patched, "vbrUpperCap", String.valueOf(bitrate));
            }
        }
        put(P_CHANNEL, patched);

        String check = get(P_CHANNEL);
        String codec = tag(check, "videoCodecType");
        int actualW = toInt(tag(check, "videoResolutionWidth"), 0);
        int actualH = toInt(tag(check, "videoResolutionHeight"), 0);
        int actualRate = toInt(tag(check, "maxFrameRate"), 0);
        int actualFps = actualRate > 200 ? Math.round(actualRate / 100f) : actualRate;
        String brText = tag(check, "constantBitRate");
        if (brText.isEmpty()) brText = tag(check, "vbrUpperCap");

        if (!wanted.isEmpty()) {
            String expected = wanted.contains("265") || "HEVC".equals(wanted) ? "H.265" : "H.264";
            if (!expected.equals(codec)) {
                throw new IsapiException("设备未接受编码切换（当前仍为 " + codec + "）");
            }
        }
        return "编码已生效：" + codec + " · " + actualW + "x" + actualH + " · " + actualFps + "fps · "
                + brText + "kbps（设备重建码流约 3–5 秒）";
    }

    /** 下发通道名称（OSD 上显示的名字），可选同时调整叠加位置。 */
    public String setOsd(String payload) throws IsapiException {
        String newText = jsonValue(payload, "text", "").trim();
        String position = jsonValue(payload, "position", "").trim();
        String raw = get(P_CHANNEL);
        if (newText.isEmpty()) {
            throw new IsapiException("通道名称不能为空");
        }
        if (newText.length() > 32) {
            throw new IsapiException("通道名称最多 32 个字符");
        }
        String patched = replaceTag(raw, "channelName", escapeXml(newText));
        put(P_CHANNEL, patched);

        String overlaysError = "";
        if (!position.isEmpty()) {
            try {
                String overlays = get(P_OVERLAYS);
                int[] xy = positionToXy(position);
                Matcher m = Pattern.compile("(<channelNameOverlay[^>]*>)(.*?)(</channelNameOverlay>)", Pattern.DOTALL).matcher(overlays);
                if (m.find()) {
                    String block = m.group(2);
                    block = replaceTag(block, "name", escapeXml(newText));
                    block = replaceTag(block, "positionX", String.valueOf(xy[0]));
                    block = replaceTag(block, "positionY", String.valueOf(xy[1]));
                    String rebuilt = overlays.substring(0, m.start()) + m.group(1) + block + m.group(3)
                            + overlays.substring(m.end());
                    put(P_OVERLAYS, rebuilt);
                }
            } catch (Exception error) {
                overlaysError = "；叠加位置未下发（" + shortMessage(error) + "）";
            }
        }

        String check = get(P_CHANNEL);
        String now = tag(check, "channelName");
        if (!newText.equals(now)) {
            throw new IsapiException("通道名称写入未生效（设备仍为 " + now + "）");
        }
        return "通道名称已改为「" + now + "」" + (position.isEmpty() ? "" : " · 位置 " + positionLabel(position))
                + overlaysError;
    }

    /** 下发补光模式：ir=红外、white=白光(全彩)、auto=智能切换(事件转白光)、off=关闭。 */
    public String setLight(String payload) throws IsapiException {
        String mode = jsonValue(payload, "mode", "").trim();
        if (mode.isEmpty()) {
            throw new IsapiException("未指定灯光模式");
        }
        String target;
        if ("ir".equals(mode) || "irLight".equals(mode)) {
            target = "irLight";
        } else if ("white".equals(mode) || "colorVuWhiteLight".equals(mode)) {
            target = "colorVuWhiteLight";
        } else if ("auto".equals(mode) || "eventIntelligence".equals(mode)) {
            target = "eventIntelligence";
        } else if ("off".equals(mode) || "close".equals(mode)) {
            target = "close";
        } else {
            throw new IsapiException("设备不支持该灯光模式：" + mode);
        }

        String raw = get(P_LIGHT);
        if (raw.isEmpty() || !raw.contains("supplementLightMode")) {
            throw new IsapiException("该设备没有补光灯配置，无法切换红外/白光");
        }
        String patched = replaceTag(raw, "supplementLightMode", target);
        int white = toInt(jsonValue(payload, "whiteBrightness", "0"), 0);
        int ir = toInt(jsonValue(payload, "irBrightness", "0"), 0);
        if (white > 0) patched = replaceTag(patched, "whiteLightBrightness", String.valueOf(white));
        if (ir > 0) patched = replaceTag(patched, "irLightBrightness", String.valueOf(ir));
        put(P_LIGHT, patched);

        String check = get(P_LIGHT);
        String now = tag(check, "supplementLightMode");
        if (!target.equals(now)) {
            throw new IsapiException("设备未接受灯光切换（当前仍为 " + lightLabel(now) + "）");
        }
        return "灯光已切换为「" + lightLabel(now) + "」" + (white > 0 ? " · 白光亮度 " + white : "")
                + (ir > 0 ? " · 红外亮度 " + ir : "");
    }

    private static String lightLabel(String mode) {
        if ("irLight".equals(mode)) return "红外";
        if ("colorVuWhiteLight".equals(mode)) return "白光";
        if ("eventIntelligence".equals(mode)) return "智能切换";
        if ("close".equals(mode)) return "关闭";
        return mode;
    }

    /** 对时：mode=manual 用给定/当前时间校准；mode=NTP 交给设备自带的 NTP 服务器定时同步。 */
    public String setTime(String payload) throws IsapiException {
        String mode = jsonValue(payload, "mode", "manual").trim();
        String zone = jsonValue(payload, "timeZone", "CST-8:00:00").trim();
        if (zone.isEmpty()) zone = "CST-8:00:00";
        String body;
        if ("NTP".equalsIgnoreCase(mode)) {
            body = "<?xml version='1.0' encoding='UTF-8'?>"
                    + "<Time><timeMode>NTP</timeMode><timeZone>" + zone + "</timeZone></Time>";
        } else {
            String local = jsonValue(payload, "localTime", "").trim();
            if (local.isEmpty()) local = nowLocal(zone);
            body = "<?xml version='1.0' encoding='UTF-8'?>"
                    + "<Time><timeMode>manual</timeMode><localTime>" + local + "</localTime>"
                    + "<timeZone>" + zone + "</timeZone></Time>";
        }
        put(P_TIME, body);
        String check = get(P_TIME);
        String nowMode = tag(check, "timeMode");
        String nowTime = tag(check, "localTime");
        if ("NTP".equalsIgnoreCase(mode)) {
            if (!"NTP".equalsIgnoreCase(nowMode)) {
                throw new IsapiException("设备未接受 NTP 对时（当前仍为 " + nowMode + "）");
            }
            return "已开启自动对时（NTP）· 设备时间 " + prettyTime(nowTime);
        }
        if (!"manual".equalsIgnoreCase(nowMode)) {
            throw new IsapiException("设备未接受手动对时（当前仍为 " + nowMode + "）");
        }
        return "对时完成 · 设备时间 " + prettyTime(nowTime);
    }

    /** 重启设备：设备会立即断开，约 30–60 秒恢复。 */
    public String reboot() throws IsapiException {
        put(P_REBOOT, "<?xml version='1.0' encoding='UTF-8'?><Reboot></Reboot>");
        return "重启指令已下发，设备正在重启，约 40 秒后自动恢复";
    }

    /** 恢复出厂：mode=basic 保留网络参数，full 全部恢复；设备会重启。 */
    public String factoryReset(String payload) throws IsapiException {
        String mode = jsonValue(payload, "mode", "basic").trim();
        if (!"full".equalsIgnoreCase(mode)) mode = "basic";
        put(P_RESET + "?mode=" + mode, "<?xml version='1.0' encoding='UTF-8'?><FactoryReset></FactoryReset>");
        return "恢复出厂已下发（" + ("full".equals(mode) ? "全部参数" : "基础参数，保留网络") + "），设备正在重启";
    }

    /**
     * 修改账号密码：ISAPI PUT /ISAPI/Security/users/{id}。
     * 先读现有用户 XML 再原样回写（只替换 password 节点），最后用新密码回连校验。
     */
    public String setPassword(String payload) throws IsapiException {
        String next = jsonValue(payload, "password", "");
        String account = jsonValue(payload, "user", user);
        if (account == null || account.trim().isEmpty()) account = "admin";
        if (next == null || next.length() < 8) throw new IsapiException("ONVIF/ISAPI 要求密码至少 8 位");
        if (next.length() > 16) throw new IsapiException("海康密码上限 16 位，请缩短后再试");

        String path = P_USERS + "/1";
        String current = null;
        try {
            current = get(path);
        } catch (IsapiException error) {
            current = null;
        }
        String id = "1";
        String level = "Administrator";
        String inherent = "true";
        if (current != null && current.contains("<User")) {
            String foundId = tag(current, "id");
            if (!foundId.isEmpty()) id = foundId;
            String foundName = tag(current, "userName");
            if (!foundName.isEmpty()) account = foundName;
            String foundLevel = tag(current, "userLevel");
            if (!foundLevel.isEmpty()) level = foundLevel;
            if (!"Administrator".equalsIgnoreCase(level)) inherent = "false";
        }
        // 新版固件（V5.7.x）改密报文：loginPassword 必须是当前（旧）密码，password 才是新密码；
        // 缺 loginPassword、只塞 password 会返回 badParameters / loginPasswordError。
        String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<User version=\"2.0\" xmlns=\"http://www.hikvision.com/ver20/XMLSchema\">"
                + "<id>" + escapeXml(id) + "</id>"
                + "<userName>" + escapeXml(account) + "</userName>"
                + "<loginPassword>" + escapeXml(pass) + "</loginPassword>"
                + "<password>" + escapeXml(next) + "</password>"
                + "<userLevel>" + escapeXml(level) + "</userLevel>"
                + "<attribute><inherent>" + inherent + "</inherent></attribute>"
                + "</User>";
        put(path, body);

        // 回读校验：新密码必须能连上，否则不算成功
        boolean fresh = new Isapi(ip, account, next).available();
        if (!fresh) {
            throw new IsapiException("设备返回成功，但用新密码回连失败；密码可能不符合设备复杂度策略，换一个再试");
        }
        boolean oldAlive;
        try {
            oldAlive = new Isapi(ip, account, pass).available();
        } catch (Exception error) {
            oldAlive = false;
        }
        if (oldAlive) {
            return "密码已写入，新密码可登录；设备短时间仍接受旧密码，重启后旧密码失效";
        }
        return "密码已修改，并用新密码回连成功";
    }

    /**
     * 修改 IPv4 地址（静态）：读取原 XML → 替换 IP/掩码/网关 → 回写 → 下发重启 → 等待新地址上线。
     * 海康收到网络参数变更通常返回 statusCode 7（Reboot Required），必须重启才生效。
     */
    public String setNetwork(String payload) throws IsapiException {
        String newIp = jsonValue(payload, "ip", "").trim();
        String mask = jsonValue(payload, "mask", "").trim();
        String gw = jsonValue(payload, "gateway", "").trim();
        if (!isIpv4(newIp)) throw new IsapiException("新 IP 地址格式不正确：" + newIp);
        if (!mask.isEmpty() && !isIpv4(mask)) throw new IsapiException("子网掩码格式不正确：" + mask);
        if (!gw.isEmpty() && !isIpv4(gw)) throw new IsapiException("网关格式不正确：" + gw);
        if (newIp.equals(ip)) throw new IsapiException("新 IP 与当前 IP 相同，无需修改");

        String xml = get(P_NETWORK);
        if (xml == null || !xml.contains("<IPAddress")) throw new IsapiException("未读到设备网络配置");
        String patched = xml.replaceAll("<addressingType>[^<]*</addressingType>", "<addressingType>static</addressingType>");
        Matcher block = Pattern.compile("(?s)(<IPAddress\\b[^>]*>)(.*?)(</IPAddress>)").matcher(patched);
        if (!block.find()) throw new IsapiException("设备网络配置格式无法识别");
        String inner = block.group(2);
        inner = inner.replaceFirst("<ipAddress>[^<]*</ipAddress>", "<ipAddress>" + newIp + "</ipAddress>");
        if (!mask.isEmpty()) inner = inner.replaceFirst("<subnetMask>[^<]*</subnetMask>", "<subnetMask>" + mask + "</subnetMask>");
        if (!gw.isEmpty()) {
            inner = Pattern.compile("(?s)(<DefaultGateway>\\s*<ipAddress>)[^<]*(</ipAddress>)")
                    .matcher(inner).replaceFirst("$1" + gw + "$2");
        }
        patched = patched.substring(0, block.start()) + block.group(1) + inner + block.group(3) + patched.substring(block.end());

        String response = putRaw(P_NETWORK, patched);
        String code = tag(response, "statusCode");
        if (!"1".equals(code) && !"7".equals(code)) {
            String sub = tag(response, "subStatusCode");
            String status = tag(response, "statusString");
            throw new IsapiException("设备拒绝修改网络参数：" + (status.isEmpty() ? (sub.isEmpty() ? "未知原因" : sub) : status));
        }
        // 下发重启让新地址生效（部分固件直接返回 1，这里都统一重启一次）
        try {
            reboot();
        } catch (IsapiException error) {
            if (!"7".equals(code)) throw error;
        }
        long deadline = System.currentTimeMillis() + 90000L;
        int waited = 0;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException ignored) {
            }
            waited += 2;
            if (new Isapi(newIp, user, pass).available()) {
                return "IP 已修改为 " + newIp + "（重启 " + waited + " 秒后生效）";
            }
        }
        throw new IsapiException("IP 已写入 " + newIp + "，但 90 秒内新地址未响应；请检查网段/掩码或稍后重新扫描");
    }

    private static boolean isIpv4(String text) {
        if (text == null) return false;
        String[] parts = text.trim().split("\\.");
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) return false;
            }
            int value = Integer.parseInt(part);
            if (value < 0 || value > 255) return false;
        }
        return true;
    }

    private static String nowLocal(String zone) {
        java.text.SimpleDateFormat formatter = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss");
        String offset = "CST-8:00:00".equals(zone) ? "+08:00" : "+08:00";
        return formatter.format(new java.util.Date()) + offset;
    }

    private static String prettyTime(String iso) {
        if (iso == null || iso.length() < 19) return iso == null ? "" : iso;
        return iso.substring(0, 10) + " " + iso.substring(11, 19);
    }

    // ===================================================== HTTP

    private String get(String path) throws IsapiException {
        return request("GET", path, null);
    }

    private void put(String path, String body) throws IsapiException {
        String response = request("PUT", path, body);
        if (response.contains("<statusCode>") && !response.contains("<statusCode>1</statusCode>")) {
            String sub = tag(response, "subStatusCode");
            String status = tag(response, "statusString");
            throw new IsapiException("设备拒绝写入：" + (status.isEmpty() ? sub : status) + (status.isEmpty() || sub.isEmpty() ? "" : "（" + sub + "）"));
        }
    }

    /** 原样 PUT 并返回响应体（改 IP 需要识别 statusCode 7 = Reboot Required）。 */
    private String putRaw(String path, String body) throws IsapiException {
        return request("PUT", path, body);
    }

    private String request(String method, String path, String body) throws IsapiException {
        try {
            Response first = send(method, path, body, null);
            if (first.code == 401) {
                String challenge = first.challenge == null ? "" : first.challenge;
                String realm = group(CHALLENGE_REALM, challenge, "");
                String nonce = group(CHALLENGE_NONCE, challenge, "");
                String qop = group(CHALLENGE_QOP, challenge, "");
                if (nonce.isEmpty()) {
                    throw new IsapiException("设备未返回认证挑战，无法完成 Digest 认证");
                }
                Response second = send(method, path, body, digestHeader(method, path, realm, nonce, qop));
                if (second.code == 401) {
                    throw new IsapiException("用户名或密码错误（ISAPI）");
                }
                if (second.code == 403) {
                    throw new IsapiException("该账号没有 ISAPI 写权限，请使用设备管理员账号");
                }
                if (second.code >= 400) {
                    throw new IsapiException("ISAPI 返回 HTTP " + second.code);
                }
                return second.body;
            }
            if (first.code == 403) {
                throw new IsapiException("该账号没有 ISAPI 权限，请使用设备管理员账号");
            }
            if (first.code >= 400) {
                throw new IsapiException("ISAPI 返回 HTTP " + first.code);
            }
            return first.body;
        } catch (IsapiException error) {
            throw error;
        } catch (Exception error) {
            throw new IsapiException("ISAPI 连接失败：" + shortMessage(error));
        }
    }

    private static final class Response {
        int code;
        String body = "";
        String challenge;
    }

    private Response send(String method, String path, String body, String authorization) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://" + ip + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(8000);
        conn.setRequestProperty("Content-Type", "application/xml; charset=utf-8");
        conn.setRequestProperty("Accept", "application/xml");
        if (authorization != null) conn.setRequestProperty("Authorization", authorization);
        if (body != null) {
            conn.setDoOutput(true);
            byte[] bytes = body.getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            OutputStream out = conn.getOutputStream();
            out.write(bytes);
            out.flush();
            out.close();
        }
        Response response = new Response();
        response.code = conn.getResponseCode();
        response.challenge = conn.getHeaderField("WWW-Authenticate");
        InputStream stream = response.code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (stream != null) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while ((read = stream.read(chunk)) > 0) {
                buffer.write(chunk, 0, read);
            }
            stream.close();
            response.body = buffer.toString("UTF-8");
        }
        conn.disconnect();
        return response;
    }

    private String digestHeader(String method, String path, String realm, String nonce, String qop) throws Exception {
        String ha1 = md5(user + ":" + realm + ":" + pass);
        String ha2 = md5(method + ":" + path);
        if (qop != null && qop.contains("auth")) {
            String cnonce = md5(String.valueOf(System.nanoTime()));
            String nc = "00000001";
            String resp = md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2);
            return "Digest username=\"" + user + "\", realm=\"" + realm + "\", nonce=\"" + nonce
                    + "\", uri=\"" + path + "\", qop=auth, nc=" + nc + ", cnonce=\"" + cnonce
                    + "\", response=\"" + resp + "\"";
        }
        String resp = md5(ha1 + ":" + nonce + ":" + ha2);
        return "Digest username=\"" + user + "\", realm=\"" + realm + "\", nonce=\"" + nonce
                + "\", uri=\"" + path + "\", response=\"" + resp + "\"";
    }

    // ===================================================== 工具

    private static String md5(String text) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("MD5");
        byte[] bytes = digest.digest(text.getBytes("UTF-8"));
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) {
            hex.append(String.format(Locale.US, "%02x", b));
        }
        return hex.toString();
    }

    private static String tag(String xml, String name) {
        if (xml == null) return "";
        Matcher m = Pattern.compile("<(?:" + "[\\w.-]+:)?" + name + "\\b[^>]*>(.*?)</(?:[\\w.-]+:)?" + name + ">",
                Pattern.DOTALL).matcher(xml);
        if (!m.find()) return "";
        return m.group(1).trim();
    }

    /** 取 <tag opt="a,b,c"> 里的 opt 属性值 */
    private static String tagAttr(String xml, String name) {
        if (xml == null) return "";
        Matcher m = Pattern.compile("<(?:[\\w.-]+:)?" + name + "\\b[^>]*\\bopt=\"([^\"]*)\"", Pattern.DOTALL).matcher(xml);
        return m.find() ? m.group(1) : "";
    }

    private static String replaceTag(String xml, String name, String value) {
        return xml.replaceAll("(<(?:[\\w.-]+:)?" + name + "\\b[^>]*>)(.*?)(</(?:[\\w.-]+:)?" + name + ">)",
                "$1" + Matcher.quoteReplacement(value) + "$3");
    }

    private static String group(Pattern pattern, String text, String fallback) {
        Matcher m = pattern.matcher(text == null ? "" : text);
        return m.find() ? m.group(1) : fallback;
    }

    private static int toInt(String text, int fallback) {
        try {
            return Integer.parseInt(text.trim());
        } catch (Exception error) {
            return fallback;
        }
    }

    private static String positionOf(int x, int y) {
        // 海康 overlays 的 y 轴原点在左下（y 越大越靠上），x 轴原点在左
        boolean left = x < 352;
        boolean top = y >= 288;
        if (left && top) return "UpperLeft";
        if (!left && top) return "UpperRight";
        if (left) return "LowerLeft";
        return "LowerRight";
    }

    private static int[] positionToXy(String position) {
        // 海康叠加坐标：x 向右增大，y 向上增大（原点左下）
        if ("UpperLeft".equals(position)) return new int[] {64, 512};
        if ("UpperRight".equals(position)) return new int[] {512, 512};
        if ("LowerLeft".equals(position)) return new int[] {64, 64};
        return new int[] {512, 64};
    }

    private static String positionLabel(String position) {
        if ("UpperLeft".equals(position)) return "左上";
        if ("UpperRight".equals(position)) return "右上";
        if ("LowerLeft".equals(position)) return "左下";
        if ("LowerRight".equals(position)) return "右下";
        return position;
    }

    private static String escapeXml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String shortMessage(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) return error.getClass().getSimpleName();
        return message.length() > 120 ? message.substring(0, 120) : message;
    }

    static String jsonValue(String json, String key, String fallback) {
        if (json == null) return fallback;
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\"[^\"]*\"|[^,}\\s]+)").matcher(json);
        if (!m.find()) return fallback;
        String value = m.group(1);
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String q(String text) {
        if (text == null) return "\"\"";
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ") + "\"";
    }

    public static class IsapiException extends Exception {
        public IsapiException(String message) {
            super(message);
        }
    }
}