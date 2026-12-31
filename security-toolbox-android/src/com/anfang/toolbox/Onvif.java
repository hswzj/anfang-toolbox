package com.anfang.toolbox;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 极简 ONVIF 客户端（纯 Java，不依赖 Android API，便于单独测试）。
 *
 * 设计要点：
 * 1. 用 WS-Security UsernameToken + PasswordDigest 认证；
 * 2. 通过 GetCapabilities 发现 Media / Imaging 服务地址，取不到时回落到常见路径；
 * 3. 修改参数采用「先取原始节点、正则打补丁、再整段回写」的方式，
 *    这样设备要求的必填子节点不会因为手写不全而被拒绝。
 */
public class Onvif {

    private static final String NS_DEFAULT =
            "xmlns:SOAP-ENV=\"http://www.w3.org/2003/05/soap-envelope\""
                    + " xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\""
                    + " xmlns:tt=\"http://www.onvif.org/ver10/schema\""
                    + " xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\""
                    + " xmlns:timg=\"http://www.onvif.org/ver20/imaging/wsdl\""
                    + " xmlns:wsse=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\""
                    + " xmlns:wsu=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\"";

    private final String ip;
    private final String user;
    private final String pass;

    private String deviceUrl;
    private String mediaUrl;
    private String imagingUrl;

    private String profileToken = "";
    private String videoSourceToken = "";
    private String videoSourceIdToken = "";
    private String encoderToken = "";
    private String osdToken = "";
    private String ptzUrl = "";
    private String ptzConfigToken = "";
    private String panTiltSpace = "http://www.onvif.org/ver10/tptz/PanTiltSpaces/VelocityGenericSpace";
    private String zoomSpace = "http://www.onvif.org/ver10/tptz/ZoomSpaces/VelocityGenericSpace";
    private boolean ptzSupported;
    private String streamUri = "";
    private boolean zoomSupported;

    private String netIfToken = "";

    private String netInner = "";
    private String encoderInner = "";
    private String osdInner = "";
    private String imagingInner = "";

    private String manufacturer = "";
    private String model = "";
    private String firmware = "";
    private String serial = "";
    private String hardware = "";

    private String address = "";
    private String prefix = "24";
    private String gateway = "";
    private boolean dhcp = true;

    private int width;
    private int height;
    private int fps;
    private int bitrate;
    private String encoding = "";

    private String osdText = "";
    private String osdPosition = "UpperRight";
    private String irCut = "";

    /** 维护信息（GetSystemDateAndTime）：对时方式 / 本地时间 / 时区 / NTP 服务器 */
    private boolean maintSupported;
    private String maintMode = "";
    private String maintTime = "";
    private String maintZone = "";
    private String maintNtp = "";

    /** 用户管理（GetUsers）：能否读到用户列表，代表这套 ONVIF 账号是否够管理员级 */
    private boolean usersSupported;
    private boolean usersWritable;
    private String usersJson = "[]";

    public Onvif(String ip, String user, String pass) {
        this.ip = ip;
        this.user = user == null ? "" : user;
        this.pass = pass == null ? "" : pass;
    }

    public static class OnvifException extends Exception {
        OnvifException(String message) {
            super(message);
        }
    }

    // ===================================================== 对外入口

    /** 连接并一次性读取设备信息、网络、编码、OSD、成像参数，返回 JSON。 */
    public String connect() throws OnvifException {
        deviceUrl = "http://" + ip + "/onvif/device_service";
        readDeviceInfo();
        readCapabilities();
        readProfile();
        readStreamUri();
        readNetwork();
        readEncoder();
        readOsd();
        readImaging();
        readPtz();
        readMaint();
        readUsers();
        return infoJson();
    }

    /** 下发参数。what: network / encoder / osd / imaging */
    public String set(String what, String payload) throws OnvifException {
        if (deviceUrl == null) {
            connect();
        }
        if ("network".equals(what)) {
            return setNetwork(payload);
        }
        if ("encoder".equals(what)) {
            return setEncoder(payload);
        }
        if ("osd".equals(what)) {
            return setOsd(payload);
        }
        if ("imaging".equals(what)) {
            return setImaging(payload);
        }
        if ("ptz".equals(what)) {
            return ptz(toInt(jsonValue(payload, "pan", "0"), 0) / 100.0,
                    toInt(jsonValue(payload, "tilt", "0"), 0) / 100.0,
                    toInt(jsonValue(payload, "zoom", "0"), 0) / 100.0);
        }
        if ("ptzstop".equals(what)) {
            return ptzStop();
        }
        if ("time".equals(what)) {
            return setTime(payload);
        }
        if ("reboot".equals(what)) {
            return systemReboot();
        }
        if ("password".equals(what)) {
            return setPassword(payload);
        }
        if ("factory".equals(what)) {
            return setFactoryDefault(payload);
        }
        throw new OnvifException("不支持的操作: " + what);
    }

    // ===================================================== 读取

    private void readDeviceInfo() throws OnvifException {
        String xml = call(deviceUrl, "<tds:GetDeviceInformation/>",
                "http://www.onvif.org/ver10/device/wsdl/GetDeviceInformation");
        manufacturer = text(xml, "Manufacturer");
        model = text(xml, "Model");
        firmware = text(xml, "FirmwareVersion");
        serial = text(xml, "SerialNumber");
        hardware = text(xml, "HardwareId");
        if (manufacturer.isEmpty() && model.isEmpty()) {
            throw new OnvifException("设备未返回标准 ONVIF 信息，可能未开启 ONVIF 或账号无权限");
        }
    }

    private void readCapabilities() {
        try {
            String xml = call(deviceUrl,
                    "<tds:GetCapabilities><tds:Category>All</tds:Category></tds:GetCapabilities>",
                    "http://www.onvif.org/ver10/device/wsdl/GetCapabilities");
            String media = innerOf(xml, "Media");
            String imaging = innerOf(xml, "Imaging");
            String mediaAddr = media == null ? "" : text(media, "XAddr");
            String imagingAddr = imaging == null ? "" : text(imaging, "XAddr");
            String ptz = innerOf(xml, "PTZ");
            String ptzAddr = ptz == null ? "" : text(ptz, "XAddr");
            if (ptzAddr != null && !ptzAddr.isEmpty()) ptzUrl = ptzAddr;
            mediaUrl = mediaAddr.isEmpty() ? "http://" + ip + "/onvif/media_service" : mediaAddr;
            imagingUrl = imagingAddr.isEmpty() ? "http://" + ip + "/onvif/imaging_service" : imagingAddr;
        } catch (Exception error) {
            mediaUrl = "http://" + ip + "/onvif/media_service";
            imagingUrl = "http://" + ip + "/onvif/imaging_service";
        }
    }

    private void readProfile() throws OnvifException {
        String xml = call(mediaUrl, "<trt:GetProfiles/>", "http://www.onvif.org/ver10/media/wsdl/GetProfiles");
        Matcher tag = Pattern.compile("<(?:[\\w.-]+:)?Profiles\\b([^>]*)>").matcher(xml);
        if (!tag.find()) {
            throw new OnvifException("设备没有返回媒体配置文件（Profile）");
        }
        profileToken = attr(tag.group(1), "token");
        String profile = innerOf(xml, "Profiles");
        if (profile == null) profile = "";
        String vsc = innerOf(profile, "VideoSourceConfiguration");
        String vec = innerOf(profile, "VideoEncoderConfiguration");
        videoSourceToken = vsc == null ? "" : attr(openTagAttrs(profile, "VideoSourceConfiguration"), "token");
        videoSourceIdToken = vsc == null ? "" : text(vsc, "SourceToken");
        if (videoSourceIdToken.isEmpty()) videoSourceIdToken = videoSourceToken;
        encoderToken = vec == null ? "" : attr(openTagAttrs(profile, "VideoEncoderConfiguration"), "token");
    }

    /** 取主码流的 RTSP 地址，供应用内实时预览使用。 */
    private void readStreamUri() {
        if (profileToken.isEmpty()) return;
        try {
            String xml = call(mediaUrl,
                    "<trt:GetStreamUri><trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream>"
                            + "<tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup>"
                            + "<trt:ProfileToken>" + profileToken + "</trt:ProfileToken></trt:GetStreamUri>",
                    "http://www.onvif.org/ver10/media/wsdl/GetStreamUri");
            String uri = text(xml, "Uri");
            if (uri != null && uri.toLowerCase(Locale.US).startsWith("rtsp")) {
                streamUri = uri;
            }
        } catch (Exception ignored) {
            // 部分设备不支持 GetStreamUri，前端会退回按品牌拼地址
        }
    }

    /** 读设备时间与对时方式：GetSystemDateAndTime 是 ONVIF 必选服务，绝大多数机型都能读。 */
    private void readMaint() {
        try {
            String xml = call(deviceUrl, "<tds:GetSystemDateAndTime/>",
                    "http://www.onvif.org/ver10/device/wsdl/GetSystemDateAndTime");
            String sys = innerOf(xml, "SystemDateAndTime");
            if (sys == null) return;
            maintMode = text(sys, "DateTimeType");
            String zone = innerOf(sys, "TimeZone");
            maintZone = zone == null ? "" : text(zone, "TZ");
            String local = innerOf(sys, "LocalDateTime");
            if (local == null) local = innerOf(sys, "UTCDateTime");
            if (local == null) local = "";
            String time = innerOf(local, "Time");
            String date = innerOf(local, "Date");
            if (time == null) time = "";
            if (date == null) date = "";
            maintTime = String.format(Locale.US, "%04d-%02d-%02dT%02d:%02d:%02d",
                    toInt(text(date, "Year"), 1970), toInt(text(date, "Month"), 1), toInt(text(date, "Day"), 1),
                    toInt(text(time, "Hour"), 0), toInt(text(time, "Minute"), 0), toInt(text(time, "Second"), 0));
            maintSupported = true;
        } catch (Exception ignored) {
            maintSupported = false;
        }
        if (!maintSupported) return;
        try {
            String xml = call(deviceUrl, "<tds:GetNTP/>", "http://www.onvif.org/ver10/device/wsdl/GetNTP");
            String info = innerOf(xml, "NTPInformation");
            if (info == null) info = xml;
            String manual = innerOf(info, "NTPManual");
            String host = manual == null ? "" : text(manual, "IPv4Address");
            if (host.isEmpty() && manual != null) host = text(manual, "DNSname");
            maintNtp = host;
        } catch (Exception ignored) {
            maintNtp = "";
        }
    }

    /** 对时：mode=manual 用手机当前时间写 UTC，mode=NTP 让设备自己走 NTP。 */
    private String setTime(String payload) throws OnvifException {
        String mode = jsonValue(payload, "mode", "manual");
        boolean ntp = "NTP".equalsIgnoreCase(mode);
        String zone = jsonValue(payload, "timeZone", "");
        if (zone.isEmpty()) zone = maintZone.isEmpty() ? "CST-8:00:00" : maintZone;

        StringBuilder body = new StringBuilder("<tds:SetSystemDateAndTime>");
        body.append("<tds:DateTimeType>").append(ntp ? "NTP" : "Manual").append("</tds:DateTimeType>");
        body.append("<tds:DaylightSavings>false</tds:DaylightSavings>");
        body.append("<tds:TimeZone><tt:TZ>").append(escape(zone)).append("</tt:TZ></tds:TimeZone>");
        if (!ntp) {
            Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            body.append("<tds:UTCDateTime><tt:Time>")
                    .append("<tt:Hour>").append(utc.get(Calendar.HOUR_OF_DAY)).append("</tt:Hour>")
                    .append("<tt:Minute>").append(utc.get(Calendar.MINUTE)).append("</tt:Minute>")
                    .append("<tt:Second>").append(utc.get(Calendar.SECOND)).append("</tt:Second>")
                    .append("</tt:Time><tt:Date>")
                    .append("<tt:Year>").append(utc.get(Calendar.YEAR)).append("</tt:Year>")
                    .append("<tt:Month>").append(utc.get(Calendar.MONTH) + 1).append("</tt:Month>")
                    .append("<tt:Day>").append(utc.get(Calendar.DAY_OF_MONTH)).append("</tt:Day>")
                    .append("</tt:Date></tds:UTCDateTime>");
        }
        body.append("</tds:SetSystemDateAndTime>");
        call(deviceUrl, body.toString(), "http://www.onvif.org/ver10/device/wsdl/SetSystemDateAndTime");

        // 回读设备，确认真的写进去了（不接受「假下发」）
        String before = maintTime;
        readMaint();
        String label = maintTime.isEmpty() ? "" : " · 设备时间 " + maintTime.replace("T", " ").substring(0, Math.min(19, maintTime.length()));
        if (ntp) {
            if (!"NTP".equalsIgnoreCase(maintMode)) {
                throw new OnvifException("设备没有接受 NTP 对时设置（回读为 "
                        + (maintMode.isEmpty() ? "未知" : maintMode) + "）");
            }
            return "已切换为自动对时（NTP）" + label;
        }
        if (!maintTime.isEmpty() && maintTime.equals(before)) {
            throw new OnvifException("设备未接受手动对时（时间没有变化）");
        }
        return "对时完成" + (label.isEmpty() ? "" : label);
    }

    private String systemReboot() throws OnvifException {
        String xml = call(deviceUrl, "<tds:SystemReboot/>", "http://www.onvif.org/ver10/device/wsdl/SystemReboot");
        String message = text(xml, "Message");
        return message.isEmpty() ? "重启指令已下发，设备正在重启" : message;
    }

    /**
     * 读 ONVIF 用户列表：TP-Link / 水星这类只有一套账号的设备，读到就说明当前账号是管理员级，
     * 后面改密码、恢复出厂才有戏；读不到（NotAuthorized）就把相关入口在界面上藏掉。
     */
    private void readUsers() {
        usersJson = "[]";
        usersSupported = false;
        usersWritable = false;
        try {
            String xml = call(deviceUrl, "<tds:GetUsers/>", "http://www.onvif.org/ver10/device/wsdl/GetUsers");
            StringBuilder list = new StringBuilder();
            Matcher matcher = Pattern.compile(
                    "<(?:[\\w.-]+:)?User>((?:(?!<(?:[\\w.-]+:)?User>).)*)</(?:[\\w.-]+:)?User>",
                    Pattern.DOTALL).matcher(xml);
            while (matcher.find()) {
                String item = matcher.group(1);
                String name = text(item, "Username");
                if (name.isEmpty()) continue;
                String level = text(item, "UserLevel");
                if (list.length() > 0) list.append(",");
                list.append("{\"name\":").append(q(name))
                        .append(",\"level\":").append(q(level)).append("}");
            }
            usersJson = "[" + list + "]";
            usersSupported = list.length() > 0;
        } catch (Exception ignored) {
            usersSupported = false;
            usersJson = "[]";
        }
        if (usersSupported) {
            // 连接阶段只发只读请求：绝不能在这里探测 SetUser。
            // 以前为了判断能否改密码，会在连接时发一个空 <tds:SetUser/>；天视通（TVT）等
            // 固件会把它当成一次真实写操作并整机重启，表现就是每次连接后摄像头自动重启。
            // ONVIF 的 SetUser 是用户管理必选接口，但 TP-Link / 水星这一代只实现 GetUsers，
            // 改密码会直接 500，这里按厂商藏掉改密码入口，不再靠写请求探测；
            // 其余设备标记为可写，等用户主动改密码时再做真正的 SetUser 校验。
            usersWritable = !isReadOnlyUsersVendor();
        }
    }

    /** TP-Link / 水星这一代 ONVIF 只有 GetUsers、没有 SetUser；仅用于界面判断，不发送任何写请求。 */
    private boolean isReadOnlyUsersVendor() {
        String vendor = ((manufacturer == null ? "" : manufacturer) + " "
                + (model == null ? "" : model)).toLowerCase(Locale.US);
        return vendor.contains("tp-link") || vendor.contains("tplink")
                || vendor.contains("mercury") || vendor.contains("水星");
    }

    /** 改 ONVIF 账号密码：SetUser 下发后立刻用新密码重新认证，确认设备真的换了。 */
    private String setPassword(String payload) throws OnvifException {
        String name = jsonValue(payload, "user", "");
        if (name.isEmpty()) name = user;
        String next = jsonValue(payload, "password", "");
        String level = jsonValue(payload, "level", "");
        if (name.isEmpty()) throw new OnvifException("用户名不能为空");
        if (next.length() < 8) throw new OnvifException("多数机型要求密码 8–32 位，太短会被设备拒绝");
        if (next.length() > 32) throw new OnvifException("密码不要超过 32 位");

        StringBuilder body = new StringBuilder("<tds:SetUser><tds:User>");
        body.append("<tt:Username>").append(escape(name)).append("</tt:Username>");
        body.append("<tt:Password>").append(escape(next)).append("</tt:Password>");
        if (!level.isEmpty()) body.append("<tt:UserLevel>").append(escape(level)).append("</tt:UserLevel>");
        body.append("</tds:User></tds:SetUser>");
        try {
            call(deviceUrl, body.toString(), "http://www.onvif.org/ver10/device/wsdl/SetUser");
        } catch (OnvifException error) {
            String why = error.getMessage() == null ? "" : error.getMessage();
            if (why.contains("HTTP 5") || why.contains("500") || why.contains("连接失败")) {
                throw new OnvifException("这台设备的固件没有实现 ONVIF 改密码（SetUser 被直接拒绝），"
                        + "TP-Link / 水星这一代都这样，只能去设备网页或官方 App 里改");
            }
            throw error;
        }

        // 回读校验：旧密码必须失效、新密码能用
        boolean newOk;
        try {
            Onvif probe = new Onvif(ip, name, next);
            probe.connect();
            newOk = true;
        } catch (Exception error) {
            newOk = false;
        }
        if (!newOk) {
            throw new OnvifException("设备回了成功，但用新密码连不上，密码可能没真正生效——请用设备网页确认");
        }
        String others = "";
        try {
            Onvif old = new Onvif(ip, name, this.pass);
            old.connect();
            others = "（旧密码仍可用，说明设备保留了两套凭据）";
        } catch (Exception ignored) {
            others = "";
        }
        readUsers();
        return "密码已修改并用新密码回连成功" + others;
    }

    /** 恢复出厂：ONVIF SetSystemFactoryDefault，soft 保留网络与 IP，hard 连网络一起清。 */
    private String setFactoryDefault(String payload) throws OnvifException {
        String mode = jsonValue(payload, "mode", "soft");
        String type = "hard".equalsIgnoreCase(mode) ? "Hard" : "Soft";
        call(deviceUrl,
                "<tds:SetSystemFactoryDefault><tds:FactoryDefault>" + type + "</tds:FactoryDefault></tds:SetSystemFactoryDefault>",
                "http://www.onvif.org/ver10/device/wsdl/SetSystemFactoryDefault");
        return ("Hard".equals(type)
                ? "已下发彻底恢复出厂（含网络与 IP），设备重启后需要重新配网"
                : "已下发恢复出厂（保留网络与 IP），设备正在重启")
                + "；账号、编码、OSD 等会回到默认值";
    }

    private void readNetwork() throws OnvifException {
        String xml = call(deviceUrl, "<tds:GetNetworkInterfaces/>",
                "http://www.onvif.org/ver10/device/wsdl/GetNetworkInterfaces");
        Matcher tag = Pattern.compile("<(?:[\\w.-]+:)?NetworkInterfaces\\b([^>]*)>").matcher(xml);
        if (!tag.find()) {
            throw new OnvifException("设备未返回网络接口信息");
        }
        netIfToken = attr(tag.group(1), "token");
        netInner = innerOf(xml, "NetworkInterfaces");
        if (netInner == null) netInner = "";
        String ipv4 = innerOf(netInner, "IPv4");
        String config = ipv4 == null ? netInner : ipv4;
        address = text(config, "Address");
        String len = text(config, "PrefixLength");
        if (!len.isEmpty()) prefix = len;
        dhcp = "true".equalsIgnoreCase(stripTags(innerOf(config, "DHCP")));
        if (!dhcp) {
            // 部分设备 DHCP 节点只在启用时出现，Manual 存在即视为静态
            dhcp = innerOf(config, "Manual") == null;
        }
        try {
            String gw = call(deviceUrl, "<tds:GetNetworkDefaultGateway/>",
                    "http://www.onvif.org/ver10/device/wsdl/GetNetworkDefaultGateway");
            String gwBody = innerOf(gw, "GetNetworkDefaultGatewayResponse");
            gateway = text(gwBody == null ? gw : gwBody, "IPv4Address");
        } catch (Exception ignored) {
            gateway = "";
        }
    }

    private void readEncoder() throws OnvifException {
        String xml = call(mediaUrl, "<trt:GetVideoEncoderConfigurations/>",
                "http://www.onvif.org/ver10/media/wsdl/GetVideoEncoderConfigurations");
        List<String[]> list = elements(xml, "Configurations");
        if (list.isEmpty()) {
            throw new OnvifException("设备未返回编码配置");
        }
        // 设备会同时返回主码流和子码流，必须挑和当前 Profile 绑定的那一个，
        // 否则子码流（640x480 / H264）会顶掉主码流的真实参数。
        String[] chosen = null;
        for (String[] item : list) {
            String token = attr(item[0], "token");
            if (!token.isEmpty() && !encoderToken.isEmpty() && token.equals(encoderToken)) {
                chosen = item;
                break;
            }
        }
        if (chosen == null) {
            int bestArea = -1;
            for (String[] item : list) {
                String resolution = innerOf(item[1], "Resolution");
                int area = toInt(text(resolution == null ? "" : resolution, "Width"), 0)
                        * toInt(text(resolution == null ? "" : resolution, "Height"), 0);
                if (area > bestArea) {
                    bestArea = area;
                    chosen = item;
                }
            }
        }
        if (chosen == null) chosen = list.get(0);
        String token = attr(chosen[0], "token");
        if (!token.isEmpty()) encoderToken = token;
        encoderInner = chosen[1];
        String resolution = innerOf(encoderInner, "Resolution");
        width = toInt(text(resolution == null ? "" : resolution, "Width"), 0);
        height = toInt(text(resolution == null ? "" : resolution, "Height"), 0);
        fps = toInt(text(encoderInner, "FrameRateLimit"), 0);
        bitrate = toInt(text(encoderInner, "BitrateLimit"), 0);
        encoding = text(encoderInner, "Encoding");
        String vendor = vendorEncoding(chosen[0], token);
        if (!vendor.isEmpty()) encoding = vendor;
    }

    /** 部分机型（如 TP-Link）标准字段恒报 H264，真实编码在厂商扩展 anyAttribute 里。 */
    private static String vendorEncoding(String attrs, String token) {
        Matcher matcher = Pattern.compile("anyAttribute\\s*=\\s*\"([^\"]*)\"").matcher(attrs == null ? "" : attrs);
        if (!matcher.find()) return "";
        String raw = matcher.group(1).replace("&quot;", "\"").replace("&amp;", "&");
        String value = "";
        if (token != null && !token.isEmpty()) {
            int at = raw.indexOf("\"" + token + "\":{");
            if (at < 0) at = raw.indexOf("\"" + token + "\": {");
            if (at >= 0) {
                Matcher enc = Pattern.compile("\"encode_type\"\\s*:\\s*\"([^\"]+)\"").matcher(raw);
                if (enc.find(at)) value = enc.group(1);
            }
        }
        if (value.isEmpty()) {
            java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
            Matcher enc = Pattern.compile("\"encode_type\"\\s*:\\s*\"([^\"]+)\"").matcher(raw);
            while (enc.find()) all.add(enc.group(1));
            if (all.size() == 1) value = all.iterator().next();
        }
        return normalizeEncoding(value);
    }

    private static String normalizeEncoding(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.US);
        if (value.isEmpty()) return "";
        if (value.contains("265") || value.contains("HEVC")) return "H265";
        if (value.contains("264") || value.contains("AVC")) return "H264";
        return "";
    }

    /** 取同名节点列表（每项为 [属性串, 内部内容]），用于区分主/子码流等多条配置。 */
    private static List<String[]> elements(String xml, String localName) {
        List<String[]> out = new java.util.ArrayList<String[]>();
        if (xml == null || xml.isEmpty()) return out;
        Pattern open = Pattern.compile("<" + TAG_PREFIX + localName + "\\b([^>]*)>");
        Matcher matcher = open.matcher(xml);
        int from = 0;
        while (matcher.find(from)) {
            String attrs = matcher.group(1);
            int end = closeOf(xml, localName, matcher.end());
            if (end < 0) break;
            out.add(new String[] {attrs, xml.substring(matcher.end(), end)});
            from = end;
        }
        return out;
    }

    /** 从 start 起找同名节点的闭合位置，找不到（自闭合标签）返回 -1。 */
    private static int closeOf(String xml, String localName, int start) {
        Matcher close = Pattern.compile("</" + TAG_PREFIX + localName + ">").matcher(xml);
        if (!close.find(start)) return -1;
        return close.start();
    }

    private void readOsd() {
        try {
            String xml = call(mediaUrl,
                    "<trt:GetOSDs><trt:ConfigurationToken>" + videoSourceToken + "</trt:ConfigurationToken></trt:GetOSDs>",
                    "http://www.onvif.org/ver10/media/wsdl/GetOSDs");
            Matcher tag = Pattern.compile("<(?:[\\w.-]+:)?OSDs\\b([^>]*)>").matcher(xml);
            if (!tag.find()) return;
            osdToken = attr(tag.group(1), "token");
            osdInner = innerOf(xml, "OSDs");
            if (osdInner == null) return;
            String textString = innerOf(osdInner, "TextString");
            osdText = textString == null ? "" : text(textString, "PlainText");
            String position = innerOf(osdInner, "Position");
            String type = position == null ? "" : text(position, "Type");
            if (!type.isEmpty()) osdPosition = type;
        } catch (Exception ignored) {
            // 部分设备未实现 GetOSDs，忽略
        }
    }

    private void readImaging() {
        try {
            String xml = call(imagingUrl,
                    "<timg:GetImagingSettings><timg:VideoSourceToken>" + videoSourceIdToken
                            + "</timg:VideoSourceToken></timg:GetImagingSettings>",
                    "http://www.onvif.org/ver20/imaging/wsdl/GetImagingSettings");
            imagingInner = innerOf(xml, "ImagingSettings");
            if (imagingInner == null) imagingInner = "";
            irCut = text(imagingInner, "IrCutFilter").toUpperCase(Locale.US);
        } catch (Exception ignored) {
            imagingInner = "";
            irCut = "";
        }
    }

    // ===================================================== 写入

    private String setNetwork(String payload) throws OnvifException {
        String newIp = jsonValue(payload, "ip", address);
        String newPrefix = jsonValue(payload, "prefix", prefix);
        String newGateway = jsonValue(payload, "gateway", gateway);
        boolean useDhcp = "true".equals(jsonValue(payload, "dhcp", String.valueOf(dhcp)));

        if (netInner.isEmpty()) {
            throw new OnvifException("未取得网络接口原始配置，无法安全下发");
        }
        String patched = replaceValue(netInner, "Address", newIp);
        patched = replaceValue(patched, "PrefixLength", newPrefix);
        patched = replaceValue(patched, "DHCP", useDhcp ? "true" : "false");
        if (!useDhcp && !newGateway.isEmpty()) {
            try {
                call(deviceUrl,
                        "<tds:SetNetworkDefaultGateway><tds:IPv4Address>" + newGateway
                                + "</tds:IPv4Address></tds:SetNetworkDefaultGateway>",
                        "http://www.onvif.org/ver10/device/wsdl/SetNetworkDefaultGateway");
            } catch (Exception ignored) {
                // 网关单独设置失败不阻塞地址下发，交由返回信息说明
            }
        }
        call(deviceUrl,
                "<tds:SetNetworkInterfaces><tds:InterfaceToken>" + netIfToken + "</tds:InterfaceToken>"
                        + "<tds:NetworkInterface>" + patched + "</tds:NetworkInterface></tds:SetNetworkInterfaces>",
                "http://www.onvif.org/ver10/device/wsdl/SetNetworkInterfaces");

        address = newIp;
        prefix = newPrefix;
        gateway = newGateway;
        dhcp = useDhcp;
        return "网络参数已下发，设备可能重启网络服务，请用新地址 " + newIp + " 重新访问";
    }

    private String setEncoder(String payload) throws OnvifException {
        if (encoderInner.isEmpty()) {
            throw new OnvifException("未取得编码配置原始内容，无法下发");
        }
        int newWidth = toInt(jsonValue(payload, "width", String.valueOf(width)), width);
        int newHeight = toInt(jsonValue(payload, "height", String.valueOf(height)), height);
        int newFps = toInt(jsonValue(payload, "fps", String.valueOf(fps)), fps);
        int newBitrate = toInt(jsonValue(payload, "bitrate", String.valueOf(bitrate)), bitrate);
        String wanted = jsonValue(payload, "encoding", "").trim().toUpperCase(Locale.US);

        if (!wanted.isEmpty() && innerOf(encoderInner, "Encoding") == null) {
            throw new OnvifException("该设备未返回编码格式节点，无法通过 ONVIF 切换 H.264 / H.265");
        }

        String patched = replaceValue(encoderInner, "Width", String.valueOf(newWidth));
        patched = replaceValue(patched, "Height", String.valueOf(newHeight));
        patched = replaceValue(patched, "FrameRateLimit", String.valueOf(newFps));
        patched = replaceValue(patched, "BitrateLimit", String.valueOf(newBitrate));

        String applied = encoding;
        OnvifException firstError = null;
        String[] tokens;
        if ("H265".equals(wanted) || "HEVC".equals(wanted)) {
            tokens = new String[] {"H265", "HEVC"};
        } else if ("H264".equals(wanted) || "AVC".equals(wanted)) {
            tokens = new String[] {"H264"};
        } else {
            tokens = new String[] {encoding};
        }

        boolean done = false;
        for (String token : tokens) {
            if (token == null || token.isEmpty()) continue;
            try {
                sendEncoderConfiguration(replaceValue(patched, "Encoding", token));
                applied = token;
                done = true;
                break;
            } catch (OnvifException error) {
                if (firstError == null) firstError = error;
            }
        }
        if (!done) {
            if (firstError != null) throw firstError;
            throw new OnvifException("设备拒绝了编码参数");
        }

        width = newWidth;
        height = newHeight;
        fps = newFps;
        bitrate = newBitrate;
        encoding = applied;
        // 回读一次，不接受「假下发」：设备可能收下请求却仍跑原编码
        try {
            readEncoder();
        } catch (Exception ignored) {
            // 回读失败不改判，按设备返回的请求结果处理
        }
        if (!wanted.isEmpty() && !normalizeEncoding(wanted).isEmpty()
                && !normalizeEncoding(wanted).equals(normalizeEncoding(encoding))) {
            throw new OnvifException("设备没有接受编码切换，回读仍为 "
                    + (encoding.isEmpty() ? "未知" : encoding));
        }
        String label = "H265".equals(normalizeEncoding(encoding)) ? "H.265" : "H.264";
        return "编码参数已生效：" + label + " · " + newWidth + "x" + newHeight + " · " + newFps + "fps · "
                + newBitrate + "kbps（设备重建码流约 3–5 秒）";
    }

    private void sendEncoderConfiguration(String inner) throws OnvifException {
        call(mediaUrl,
                "<trt:SetVideoEncoderConfiguration><trt:Configuration token=\"" + encoderToken + "\">"
                        + inner + "</trt:Configuration><trt:ForcePersistence>true</trt:ForcePersistence>"
                        + "</trt:SetVideoEncoderConfiguration>",
                "http://www.onvif.org/ver10/media/wsdl/SetVideoEncoderConfiguration");
    }

    private String setOsd(String payload) throws OnvifException {
        if (osdInner.isEmpty() || osdToken.isEmpty()) {
            throw new OnvifException("设备未提供 OSD 配置项（部分机型仅支持厂商私有接口）");
        }
        String newText = jsonValue(payload, "text", osdText);
        String newPosition = jsonValue(payload, "position", osdPosition);

        String patched = replaceValue(osdInner, "PlainText", newText);
        String positionBlock = innerOf(patched, "Position");
        if (positionBlock == null) {
            throw new OnvifException("该设备的 OSD 位置不支持通过 ONVIF 修改");
        }
        patched = replaceInner(patched, "Position", replaceValue(positionBlock, "Type", newPosition));

        call(mediaUrl,
                "<trt:SetOSD><trt:OSD token=\"" + osdToken + "\">" + patched + "</trt:OSD></trt:SetOSD>",
                "http://www.onvif.org/ver10/media/wsdl/SetOSD");

        osdText = newText;
        osdPosition = newPosition;
        return "OSD 已更新：\"" + newText + "\" · " + positionLabel(newPosition);
    }

    private String setImaging(String payload) throws OnvifException {
        if (imagingInner.isEmpty()) {
            throw new OnvifException("设备未提供成像服务，红外模式需在厂商私有界面设置");
        }
        String mode = jsonValue(payload, "irCut", irCut.isEmpty() ? "AUTO" : irCut);
        String patched = replaceValue(imagingInner, "IrCutFilter", mode);
        call(imagingUrl,
                "<timg:SetImagingSettings><timg:VideoSourceToken>" + videoSourceIdToken
                        + "</timg:VideoSourceToken><timg:ImagingSettings>" + patched
                        + "</timg:ImagingSettings><timg:ForcePersistence>true</timg:ForcePersistence>"
                        + "</timg:SetImagingSettings>",
                "http://www.onvif.org/ver20/imaging/wsdl/SetImagingSettings");
        irCut = mode;
        return "红外滤光片已设为 " + mode;
    }

    // ===================================================== 结果 JSON

    // ===================================================== 云台（PTZ）

    private void readPtz() {
        if (ptzUrl == null || ptzUrl.isEmpty()) {
            ptzUrl = "http://" + ip + "/onvif/ptz_service";
        }
        try {
            String xml = call(ptzUrl, "<tptz:GetNodes/>", "http://www.onvif.org/ver20/ptz/wsdl/GetNodes");
            boolean hasNode = xml.contains("PTZNode") || xml.contains("ptz:PTZNode");
            if (!hasNode) return;
            ptzSupported = true;
            Matcher spaces = Pattern.compile("(http://www\\.onvif\\.org/ver10/tptz/PanTiltSpaces/[A-Za-z]+)").matcher(xml);
            String genericPanTilt = "";
            String genericZoom = "";
            while (spaces.find()) {
                String uri = spaces.group(1);
                if (uri.contains("Velocity") && genericPanTilt.isEmpty()) genericPanTilt = uri;
            }
            Matcher zspaces = Pattern.compile("(http://www\\.onvif\\.org/ver10/tptz/ZoomSpaces/[A-Za-z]+)").matcher(xml);
            while (zspaces.find()) {
                String uri = zspaces.group(1);
                if (uri.contains("Speed") || uri.contains("Velocity")) {
                    if (genericZoom.isEmpty()) genericZoom = uri;
                }
            }
            if (!genericPanTilt.isEmpty()) panTiltSpace = genericPanTilt;
            if (!genericZoom.isEmpty()) {
                zoomSpace = genericZoom;
                zoomSupported = true;
            } else {
                zoomSupported = true;
            }
        } catch (Exception error) {
            ptzSupported = false;
        }
        if (!ptzSupported) return;
        try {
            String configs = call(ptzUrl, "<tptz:GetConfigurations/>",
                    "http://www.onvif.org/ver20/ptz/wsdl/GetConfigurations");
            Matcher m = Pattern.compile("<(?:[\\w.-]+:)?PTZConfiguration\\b([^>]*)>").matcher(configs);
            while (m.find()) {
                String attrs = m.group(1);
                String uses = attr(attrs, "UseCount");
                String token = attr(attrs, "token");
                if (token.isEmpty()) continue;
                if (ptzConfigToken.isEmpty() || "0".equals(uses)) {
                    ptzConfigToken = token;
                    if ("0".equals(uses)) break;
                }
            }
        } catch (Exception ignored) {
            // 部分设备不支持 GetConfigurations，改走带 ProfileToken 的简化调用
        }
    }

    /** 云台连续移动；stop=true 时下发停止。pan/tilt 取值 -1~1，zoom 取值 -1~1。 */
    public String ptz(double pan, double tilt, double zoom) throws OnvifException {
        if (deviceUrl == null) connect();
        if (!ptzSupported) {
            throw new OnvifException("该设备未开放 ONVIF 云台服务");
        }
        StringBuilder velocity = new StringBuilder();
        velocity.append("<tptz:Velocity>");
        if (pan != 0 || tilt != 0) {
            velocity.append("<tptz:PanTilt x=\"").append(fmt(pan)).append("\" y=\"").append(fmt(tilt))
                    .append("\" space=\"").append(panTiltSpace).append("\"/>");
        }
        if (zoom != 0) {
            velocity.append("<tptz:Zoom x=\"").append(fmt(zoom)).append("\" space=\"").append(zoomSpace).append("\"/>");
        }
        velocity.append("</tptz:Velocity>");

        String body = "<tptz:ContinuousMove><tptz:ProfileToken>" + profileToken + "</tptz:ProfileToken>"
                + velocity + "</tptz:ContinuousMove>";
        try {
            call(ptzUrl, body, "http://www.onvif.org/ver20/ptz/wsdl/ContinuousMove");
        } catch (OnvifException error) {
            // 部分设备不接受 Space 属性，去掉后重试一次
            String plain = body.replaceAll(" space=\"[^\"]*\"", "");
            call(ptzUrl, plain, "http://www.onvif.org/ver20/ptz/wsdl/ContinuousMove");
        }
        return "云台已移动";
    }

    public String ptzStop() throws OnvifException {
        if (deviceUrl == null) connect();
        String body = "<tptz:Stop><tptz:ProfileToken>" + profileToken + "</tptz:ProfileToken>"
                + "<tptz:PanTilt>true</tptz:PanTilt><tptz:Zoom>true</tptz:Zoom></tptz:Stop>";
        call(ptzUrl, body, "http://www.onvif.org/ver20/ptz/wsdl/Stop");
        return "云台已停止";
    }

    public boolean ptzSupported() {
        return ptzSupported;
    }

    public boolean zoomSupported() {
        return zoomSupported;
    }

    private static String fmt(double value) {
        String text = String.format(java.util.Locale.US, "%.2f", value);
        if (text.endsWith("0")) text = text.substring(0, text.length() - 1);
        return text;
    }

    private String infoJson() {
        StringBuilder json = new StringBuilder("{");
        json.append("\"manufacturer\":").append(q(manufacturer));
        json.append(",\"model\":").append(q(model));
        json.append(",\"firmware\":").append(q(firmware));
        json.append(",\"serial\":").append(q(serial));
        json.append(",\"hardware\":").append(q(hardware));
        json.append(",\"profileToken\":").append(q(profileToken));
        json.append(",\"mediaUrl\":").append(q(mediaUrl));
        json.append(",\"imagingUrl\":").append(q(imagingUrl));
        json.append(",\"network\":{");
        json.append("\"ip\":").append(q(address));
        json.append(",\"prefix\":").append(q(prefix));
        json.append(",\"gateway\":").append(q(gateway));
        json.append(",\"dhcp\":").append(dhcp);
        json.append("}");
        json.append(",\"encoder\":{");
        json.append("\"width\":").append(width);
        json.append(",\"height\":").append(height);
        json.append(",\"fps\":").append(fps);
        json.append(",\"bitrate\":").append(bitrate);
        json.append(",\"encoding\":").append(q(encoding));
        json.append("}");
        json.append(",\"osd\":{");
        json.append("\"text\":").append(q(osdText));
        json.append(",\"position\":").append(q(osdPosition));
        json.append(",\"supported\":").append(!osdToken.isEmpty());
        json.append("}");
        json.append(",\"imaging\":{\"irCut\":").append(q(irCut)).append("}");
        json.append(",\"maint\":{");
        json.append("\"supported\":").append(maintSupported);
        json.append(",\"timeMode\":").append(q(maintMode));
        json.append(",\"localTime\":").append(q(maintTime));
        json.append(",\"timeZone\":").append(q(maintZone));
        json.append(",\"uptime\":").append(-1);
        json.append(",\"ntpServer\":").append(q(maintNtp));
        json.append("}");
        json.append(",\"users\":{\"supported\":").append(usersSupported)
                .append(",\"writable\":").append(usersWritable)
                .append(",\"list\":").append(usersJson).append("}");
        json.append(",\"streamUri\":").append(q(streamUri));
        json.append(",\"ptz\":{\"supported\":").append(ptzSupported)
                .append(",\"zoom\":").append(zoomSupported)
                .append(",\"token\":").append(q(profileToken)).append("}");
        json.append("}");
        return json.toString();
    }

    private static String positionLabel(String position) {
        if ("UpperLeft".equals(position)) return "左上";
        if ("UpperRight".equals(position)) return "右上";
        if ("LowerLeft".equals(position)) return "左下";
        if ("LowerRight".equals(position)) return "右下";
        return position;
    }

    // ===================================================== SOAP 传输

    private String call(String url, String body, String action) throws OnvifException {
        String xml = envelope(body);
        int code = 0;
        String response = "";
        String usedContentType = "application/soap+xml; charset=utf-8";
        try {
            response = post(url, xml, action, usedContentType);
            code = lastCode;
        } catch (OnvifException error) {
            throw error;
        } catch (Exception error) {
            throw new OnvifException("连接失败：" + error.getClass().getSimpleName());
        }
        if (code >= 400) {
            String reason = faultReason(response);
            if (reason.isEmpty()) reason = "HTTP " + code;
            // 海康等设备对「账号级别不够」的写操作统一回 ter:NotAuthorized，别让用户以为是密码错了
            if (reason.contains("requires authorization") || reason.contains("NotAuthorized")
                    || response.contains("NotAuthorized")) {
                throw new OnvifException("该 ONVIF 账号没有写权限：需要在设备里把用户级别设为「管理员」，"
                        + "或直接改设备 Web 后台。应用会对海康设备自动改用 ISAPI 下发");
            }
            if (code == 401 || code == 400 && reason.contains("auth")) {
                throw new OnvifException("设备拒绝认证：密码可能不对，或连续失败过多已被临时锁定（约 30 分钟，断电重启可立即解除）");
            }
            throw new OnvifException(reason);
        }
        return response;
    }

    private int lastCode;

    private String post(String url, String xml, String action, String contentType) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(8000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", contentType);
        if (action != null && !action.isEmpty()) {
            connection.setRequestProperty("SOAPAction", "\"" + action + "\"");
        }
        byte[] payload = xml.getBytes("UTF-8");
        connection.setFixedLengthStreamingMode(payload.length);
        OutputStream out = connection.getOutputStream();
        out.write(payload);
        out.flush();
        out.close();

        lastCode = connection.getResponseCode();
        InputStream stream = lastCode >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (stream == null) return "";
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = stream.read(chunk)) > 0) {
            buffer.write(chunk, 0, read);
        }
        stream.close();
        connection.disconnect();
        return new String(buffer.toByteArray(), "UTF-8");
    }

    private String envelope(String body) {
        String created = isoNow();
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        String nonceB64 = base64(nonce);
        String digest = base64(sha1(concat(nonce, created.getBytes(java.nio.charset.Charset.forName("UTF-8")))));

        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<SOAP-ENV:Envelope " + NS_DEFAULT + ">"
                + "<SOAP-ENV:Header>"
                + "<wsse:Security SOAP-ENV:mustUnderstand=\"true\">"
                + "<wsse:UsernameToken>"
                + "<wsse:Username>" + escape(user) + "</wsse:Username>"
                + "<wsse:Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">"
                + digest + "</wsse:Password>"
                + "<wsse:Nonce EncodingType=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary\">"
                + nonceB64 + "</wsse:Nonce>"
                + "<wsu:Created>" + created + "</wsu:Created>"
                + "</wsse:UsernameToken></wsse:Security>"
                + "</SOAP-ENV:Header>"
                + "<SOAP-ENV:Body>" + body + "</SOAP-ENV:Body>"
                + "</SOAP-ENV:Envelope>";
    }

    private byte[] sha1(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(data);
            digest.update(pass.getBytes(java.nio.charset.Charset.forName("UTF-8")));
            return digest.digest();
        } catch (Exception error) {
            return new byte[0];
        }
    }

    private static byte[] concat(byte[] nonce, byte[] created) {
        byte[] result = new byte[nonce.length + created.length];
        System.arraycopy(nonce, 0, result, 0, nonce.length);
        System.arraycopy(created, 0, result, nonce.length, created.length);
        return result;
    }

    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private static String base64(byte[] data) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < data.length; i += 3) {
            int b0 = data[i] & 0xFF;
            int b1 = i + 1 < data.length ? data[i + 1] & 0xFF : -1;
            int b2 = i + 2 < data.length ? data[i + 2] & 0xFF : -1;
            out.append(B64[b0 >> 2]);
            out.append(B64[((b0 & 0x03) << 4) | (b1 < 0 ? 0 : b1 >> 4)]);
            out.append(b1 < 0 ? '=' : B64[((b1 & 0x0F) << 2) | (b2 < 0 ? 0 : b2 >> 6)]);
            out.append(b2 < 0 ? '=' : B64[b2 & 0x3F]);
        }
        return out.toString();
    }

    private static String isoNow() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }

    // ===================================================== XML 工具

    private static final String TAG_PREFIX = "(?:[\\w.-]+:)?";

    static String innerOf(String xml, String localName) {
        if (xml == null || xml.isEmpty()) return null;
        Pattern open = Pattern.compile("<" + TAG_PREFIX + localName + "\\b[^>]*?(/?)>");
        Matcher matcher = open.matcher(xml);
        while (matcher.find()) {
            if ("/".equals(matcher.group(1))) return "";
            Pattern close = Pattern.compile("</" + TAG_PREFIX + localName + ">");
            Matcher closeMatcher = close.matcher(xml);
            if (closeMatcher.find(matcher.end())) {
                return xml.substring(matcher.end(), closeMatcher.start());
            }
        }
        return null;
    }

    static String openTagAttrs(String xml, String localName) {
        Matcher matcher = Pattern.compile("<" + TAG_PREFIX + localName + "\\b([^>]*)>").matcher(xml);
        return matcher.find() ? matcher.group(1) : "";
    }

    static String attr(String attrs, String name) {
        Matcher matcher = Pattern.compile(name + "\\s*=\\s*\"([^\"]*)\"").matcher(attrs == null ? "" : attrs);
        return matcher.find() ? matcher.group(1) : "";
    }

    static String text(String xml, String localName) {
        String inner = innerOf(xml, localName);
        if (inner == null) return "";
        return stripTags(inner).trim();
    }

    static String stripTags(String value) {
        if (value == null) return "";
        String cleaned = value.replaceAll("<[^>]+>", " ");
        return cleaned.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("&quot;", "\"")
                .replaceAll("\\s+", " ").trim();
    }

    static String replaceValue(String xml, String localName, String value) {
        Pattern pattern = Pattern.compile("(<" + TAG_PREFIX + localName + "\\b[^>]*>)(.*?)(</" + TAG_PREFIX
                + localName + ">)", Pattern.DOTALL);
        Matcher matcher = pattern.matcher(xml);
        if (matcher.find()) {
            return matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + escape(value) + matcher.group(3)));
        }
        return xml;
    }

    static String replaceInner(String xml, String localName, String newInner) {
        Pattern open = Pattern.compile("(<" + TAG_PREFIX + localName + "\\b[^>]*>)");
        Matcher openMatcher = open.matcher(xml);
        if (!openMatcher.find()) return xml;
        Pattern close = Pattern.compile("(</" + TAG_PREFIX + localName + ">)");
        Matcher closeMatcher = close.matcher(xml);
        if (!closeMatcher.find(openMatcher.end())) return xml;
        return xml.substring(0, openMatcher.end()) + newInner + xml.substring(closeMatcher.start());
    }

    private String faultReason(String xml) {
        if (xml == null) return "";
        Matcher matcher = Pattern.compile("<" + TAG_PREFIX + "Text\\b[^>]*>(.*?)</" + TAG_PREFIX + "Text>",
                Pattern.DOTALL).matcher(xml);
        if (matcher.find()) return stripTags(matcher.group(1));
        Matcher sub = Pattern.compile("<" + TAG_PREFIX + "faultstring\\b[^>]*>(.*?)</" + TAG_PREFIX
                + "faultstring>", Pattern.DOTALL).matcher(xml);
        if (sub.find()) return stripTags(sub.group(1));
        return "";
    }

    private static int toInt(String value, int fallback) {
        try {
            return (int) Double.parseDouble(value.trim());
        } catch (Exception error) {
            return fallback;
        }
    }

    static String jsonValue(String json, String key, String fallback) {
        if (json == null) return fallback;
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\"([^\"]*)\"|[^,}\\s]+)")
                .matcher(json);
        if (!matcher.find()) return fallback;
        String raw = matcher.group(1);
        if (raw.startsWith("\"")) return matcher.group(2);
        return raw;
    }

    static String escape(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String q(String value) {
        StringBuilder builder = new StringBuilder("\"");
        String safe = value == null ? "" : value;
        for (int i = 0; i < safe.length(); i++) {
            char c = safe.charAt(i);
            if (c == '"' || c == '\\') builder.append('\\').append(c);
            else if (c == '\n') builder.append("\\n");
            else if (c == '\r') continue;
            else if (c < 0x20) builder.append(' ');
            else builder.append(c);
        }
        return builder.append('"').toString();
    }
}