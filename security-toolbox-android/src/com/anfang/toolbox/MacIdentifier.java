package com.anfang.toolbox;

import android.content.Context;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 根据 MAC 地址识别设备：OUI 厂商库（离线 IEEE MA-L / MA-M / MA-S）+ 端口/SADP 交叉判断。
 *
 * 关键原理：
 * 1. OUI（MAC 前 3 字节）只能确定「网卡厂商」，不能直接确定「设备类型」；
 *    所以要把厂商倾向与开放端口、SADP 回报的型号一起打分，才能区分摄像机 / 路由器 / 手机 / 打印机。
 * 2. 第 1 字节第 2 位（0x02）为 1 表示本地管理地址，常见于手机随机 MAC、虚拟机、Docker 容器，
 *    此时 OUI 不代表真实厂商，必须降可信度，避免把 iPhone 随机地址误判成别的品牌。
 * 3. Android 无 root 不能直接发裸 ARP 帧，但 /proc/net/arp 是内核邻居表；
 *    端口探测 / Ping 触发 ARP 解析后，读这个文件就能拿到同网段设备的真实 MAC。
 */
public class MacIdentifier {

    /** 识别结果，直接序列化进 onIpMac 事件 */
    public static class Info {
        public String mac = "";
        public String vendor = "";      // IEEE 原始组织名
        public String brand = "";       // 归一化中文品牌
        public String kind = "unknown"; // camera / nvr / router / switch / printer / nas / pc / phone / access / iot / unknown
        public String kindLabel = "";   // 中文展示，如「海康威视 · 网络摄像机」
        public String confidence = "low"; // high / medium / low
        public String source = "ARP";   // ARP / SADP / ARP+SADP
        public String hint = "";        // 识别依据说明
        public boolean randomized = false;
    }

    private static final Pattern MAC_PATTERN = Pattern.compile("([0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5})");
    private static final Pattern NEIGH_PATTERN =
            Pattern.compile("^([0-9]{1,3}(?:\\.[0-9]{1,3}){3})\\s+dev\\s+\\S+\\s+lladdr\\s+([0-9a-fA-F:]{17})");

    private static volatile boolean loaded = false;
    private static final Map<String, String> OUI = new HashMap<String, String>(50000);

    /** 懒加载离线 OUI 库（assets/oui.tsv，约 4.9 万条），只加载一次。 */
    public static synchronized void load(Context context) {
        if (loaded || context == null) return;
        loaded = true;
        InputStream stream = null;
        try {
            stream = context.getAssets().open("oui.tsv");
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream, "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab < 6) continue;
                String prefix = line.substring(0, tab).trim().toUpperCase(Locale.US);
                String vendor = line.substring(tab + 1).trim();
                if (prefix.length() >= 6 && vendor.length() > 0) {
                    OUI.put(prefix, vendor);
                }
            }
            reader.close();
        } catch (Throwable ignored) {
            // 资源缺失时退化为「仅端口判断」，不影响扫描主流程
        } finally {
            if (stream != null) {
                try { stream.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 读取内核 ARP 邻居表，返回 IP(点分) -> MAC(大写冒号分隔)。 */
    public static Map<String, String> readArp() {
        Map<String, String> result = new LinkedHashMap<String, String>();
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(
                    new java.io.FileInputStream("/proc/net/arp"), "UTF-8"));
            String line;
            boolean header = true;
            while ((line = reader.readLine()) != null) {
                if (header) { header = false; continue; }
                String[] parts = line.trim().split("\\s+");
                // IP address / HW type / Flags / HW address / Mask / Device
                if (parts.length < 4) continue;
                if (!parts[2].contains("2")) continue; // 0x2 = ATF_COM，完整的邻居条目
                String mac = normalizeMac(parts[3]);
                if (mac == null || isZeroOrMulticast(mac)) continue;
                result.put(parts[0], mac);
            }
            reader.close();
        } catch (Throwable ignored) {
            // 个别 ROM 不允许读 /proc/net/arp，下面再试 ip neigh
        } finally {
            if (reader != null) {
                try { reader.close(); } catch (Throwable ignored) { }
            }
        }
        if (result.isEmpty()) {
            readNeigh(result);
        }
        return result;
    }

    /** /proc/net/arp 不可用时，用 toybox 的 ip neigh show 兜底。 */
    private static void readNeigh(Map<String, String> result) {
        BufferedReader reader = null;
        try {
            Process process = Runtime.getRuntime().exec("ip neigh show");
            reader = new BufferedReader(new InputStreamReader(process.getInputStream(), "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher matcher = NEIGH_PATTERN.matcher(line.trim());
                if (!matcher.find()) continue;
                String mac = normalizeMac(matcher.group(2));
                if (mac != null && !isZeroOrMulticast(mac)) result.put(matcher.group(1), mac);
            }
            reader.close();
            process.destroy();
        } catch (Throwable ignored) {
            // ignore
        } finally {
            if (reader != null) {
                try { reader.close(); } catch (Throwable ignored) { }
            }
        }
    }

    public static String normalizeMac(String raw) {
        if (raw == null) return null;
        Matcher matcher = MAC_PATTERN.matcher(raw.trim());
        if (!matcher.find()) return null;
        return matcher.group(1).toUpperCase(Locale.US);
    }

    private static boolean isZeroOrMulticast(String mac) {
        if ("00:00:00:00:00:00".equals(mac) || "FF:FF:FF:FF:FF:FF".equals(mac)) return true;
        int first = Integer.parseInt(mac.substring(0, 2), 16);
        return (first & 0x01) != 0; // 组播地址不可能是单播主机网卡
    }

    /** 查询 OUI：MA-S(9位) → MA-M(7位) → MA-L(6位)，长的优先。 */
    private static String lookupVendor(String mac) {
        String hex = mac.replace(":", "").toUpperCase(Locale.US);
        if (hex.length() >= 9) {
            String vendor = OUI.get(hex.substring(0, 9));
            if (vendor != null) return vendor;
        }
        if (hex.length() >= 7) {
            String vendor = OUI.get(hex.substring(0, 7));
            if (vendor != null) return vendor;
        }
        if (hex.length() >= 6) {
            return OUI.get(hex.substring(0, 6));
        }
        return null;
    }

    /**
     * 综合 MAC / OUI / 端口 / SADP 型号给出设备类型判断。
     *
     * @param ip         目标 IP
     * @param mac        网卡 MAC（可为空）
     * @param ports      开放端口
     * @param sadpModel  SADP 回报的型号（海康设备常有）
     * @param source     MAC 来源：ARP / SADP
     */
    public static Info identify(String ip, String mac, int[] ports, String sadpModel, String source) {
        Info info = new Info();
        info.mac = mac == null ? "" : normalizeMac(mac);
        info.source = source == null ? "ARP" : source;
        if (info.mac == null) info.mac = "";

        if (!info.mac.isEmpty()) {
            int first = Integer.parseInt(info.mac.substring(0, 2), 16);
            info.randomized = (first & 0x02) != 0;
        }

        String vendor = info.mac.isEmpty() ? "" : lookupVendor(info.mac);
        info.vendor = vendor == null ? "" : vendor;

        Brand brand = matchBrand(info.vendor);
        info.brand = brand == null ? "" : brand.label;

        boolean hasSadp = sadpModel != null && sadpModel.trim().length() > 0;
        boolean cameraPort = has(ports, 554) || has(ports, 8000) || has(ports, 37777)
                || has(ports, 34567) || has(ports, 2020) || has(ports, 8899) || has(ports, 8001);
        boolean webPort = has(ports, 80) || has(ports, 443) || has(ports, 8080) || has(ports, 81);
        boolean pcPort = has(ports, 445) || has(ports, 3389) || has(ports, 139) || has(ports, 22);
        boolean printerPort = has(ports, 9100) || has(ports, 631) || has(ports, 515);
        boolean nasPort = has(ports, 5000) || has(ports, 5001) || (has(ports, 445) && webPort);
        boolean gateway = ip != null && ip.endsWith(".1");

        String kind = "unknown";
        String confidence = "low";
        StringBuilder why = new StringBuilder();
        if (info.randomized) why.append("随机/虚拟 MAC");
        else if (info.vendor.isEmpty()) why.append("OUI 未收录");
        else why.append("OUI " + info.vendor);

        // 1) SADP 是设备自报型号，可信度最高
        if (hasSadp) {
            String model = sadpModel.toUpperCase(Locale.US);
            kind = (model.contains("NVR") || model.contains("DVR") || model.contains(" recorder")) ? "nvr" : "camera";
            confidence = "high";
            why.append(" + SADP 型号 " + sadpModel.trim());
        }
        // 2) 知名安防厂商 OUI + 常见端口（即便端口被改，也给出较高置信度）
        else if (brand != null && brand.camera && !info.randomized && (cameraPort || webPort || info.brand.contains("海康")
                || info.brand.contains("大华") || info.brand.contains("宇视") || info.brand.contains("天地伟业")
                || info.brand.contains("天视通"))) {
            kind = (has(ports, 8000) || has(ports, 37777) || has(ports, 34567)) ? "nvr" : "camera";
            confidence = cameraPort ? "high" : "medium";
            why.append(" + 端口 " + joinPorts(ports));
        }
        // 3) 打印机厂商 / 打印端口
        else if ((brand != null && brand.printer && !info.randomized) || printerPort) {
            kind = "printer";
            confidence = (brand != null && brand.printer && printerPort) ? "high" : "medium";
            why.append(" + 打印端口 " + joinPorts(ports));
        }
        // 4) NAS 厂商 / NAS 端口
        else if ((brand != null && brand.nas && !info.randomized) || (nasPort && brand != null && brand.nas)) {
            kind = "nas";
            confidence = "medium";
            why.append(" + 端口 " + joinPorts(ports));
        }
        // 5) 摄像头专用端口（厂商 OUI 未知也足以判定）
        else if (cameraPort) {
            kind = "camera";
            confidence = "medium";
            why.append(" + 安防端口 " + joinPorts(ports));
        }
        // 6) 网络厂商 OUI：区分路由 / 交换 / 网关
        else if (brand != null && brand.network && !info.randomized) {
            kind = brand.switchOnly ? "switch" : "router";
            confidence = gateway || cameraPort ? "high" : "medium";
            why.append(gateway ? " + 网关地址" : " + 端口 " + joinPorts(ports));
        }
        // 7) 门禁 / 对讲厂商
        else if (brand != null && brand.access && !info.randomized) {
            kind = "access";
            confidence = "medium";
            why.append(" + 端口 " + joinPorts(ports));
        }
        // 8) 手机 / 平板 OUI（随机 MAC 时不采信厂商）
        else if (brand != null && brand.phone && !info.randomized) {
            kind = "phone";
            confidence = pcPort ? "medium" : "low";
            why.append(" + 端口 " + joinPorts(ports));
        }
        // 9) 电脑 / 服务器 OUI
        else if (brand != null && brand.pc && !info.randomized) {
            kind = "pc";
            confidence = pcPort ? "high" : "low";
            why.append(" + 端口 " + joinPorts(ports));
        }
        // 10) 家电 / IoT
        else if (brand != null && brand.iot && !info.randomized) {
            kind = "iot";
            confidence = "low";
            why.append(" + 端口 " + joinPorts(ports));
        }
        // 11) 随机 MAC：只说明是隐私地址，不猜品牌
        else if (info.randomized) {
            kind = "phone";
            confidence = "low";
            why.append("，厂商不可信");
        }
        // 12) 有 OUI 但无端口特征
        else if (!info.vendor.isEmpty() && !"Private".equalsIgnoreCase(info.vendor)) {
            kind = pcPort ? "pc" : "unknown";
            confidence = "low";
            why.append(" + 端口 " + joinPorts(ports));
        }

        info.kind = kind;
        info.confidence = confidence;
        info.hint = why.toString();
        info.kindLabel = buildLabel(info, kind, source);
        return info;
    }

    private static String buildLabel(Info info, String kind, String source) {
        String category;
        if ("camera".equals(kind)) category = "网络摄像机";
        else if ("nvr".equals(kind)) category = "硬盘录像机 / NVR";
        else if ("router".equals(kind)) category = "路由器 / 网关";
        else if ("switch".equals(kind)) category = "交换机";
        else if ("printer".equals(kind)) category = "打印机";
        else if ("nas".equals(kind)) category = "NAS 存储";
        else if ("pc".equals(kind)) category = "电脑 / 服务器";
        else if ("phone".equals(kind)) category = "手机 / 移动终端";
        else if ("access".equals(kind)) category = "门禁 / 对讲设备";
        else if ("iot".equals(kind)) category = "智能家电 / IoT";
        else category = "未知设备";

        String prefix;
        if (info.randomized) {
            prefix = "随机 MAC 终端";
        } else if (info.brand.length() > 0) {
            prefix = info.brand;
        } else if (info.vendor.length() > 0 && !"Private".equalsIgnoreCase(info.vendor)) {
            prefix = shortVendor(info.vendor);
        } else {
            prefix = "";
        }
        if (prefix.isEmpty()) return category;
        if (prefix.contains(category)) return prefix;
        return prefix + " · " + category;
    }

    private static String shortVendor(String vendor) {
        String value = vendor.replace(" Co.,Ltd.", "").replace(" Co., Ltd.", "")
                .replace(" Corporation", "").replace(" Incorporated", "").replace(" Inc.", "")
                .replace(" TECHNOLOGIES", "").replace(" TECHNOLOGY", "").trim();
        return value.length() > 26 ? value.substring(0, 26) : value;
    }

    private static String joinPorts(int[] ports) {
        if (ports == null || ports.length == 0) return "无开放端口";
        StringBuilder builder = new StringBuilder();
        int limit = Math.min(ports.length, 5);
        for (int i = 0; i < limit; i++) {
            if (i > 0) builder.append(',');
            builder.append(ports[i]);
        }
        return builder.toString();
    }

    private static boolean has(int[] ports, int port) {
        if (ports == null) return false;
        for (int item : ports) if (item == port) return true;
        return false;
    }

    // --------------------------------------------------------------- 品牌知识库

    private static class Brand {
        final String label;
        boolean camera;
        boolean network;
        boolean switchOnly;
        boolean printer;
        boolean nas;
        boolean phone;
        boolean pc;
        boolean access;
        boolean iot;

        Brand(String label) { this.label = label; }
        Brand cam() { camera = true; return this; }
        Brand net() { network = true; return this; }
        Brand sw() { network = true; switchOnly = true; return this; }
        Brand prn() { printer = true; return this; }
        Brand storage() { nas = true; return this; }
        Brand mob() { phone = true; return this; }
        Brand computer() { pc = true; return this; }
        Brand door() { access = true; return this; }
        Brand iot() { iot = true; return this; }
    }

    /** 顺序敏感：先匹配具体的（如 Shenzhen Mercury），再匹配通用的。 */
    private static Brand matchBrand(String vendor) {
        if (vendor == null || vendor.isEmpty()) return null;
        String v = vendor.toLowerCase(Locale.US);
        if (v.contains("hikvision") || v.contains("海康")) return new Brand("海康威视").cam().door();
        if (v.contains("dahua") || v.contains("大华")) return new Brand("大华").cam().door();
        if (v.contains("uniview") || v.contains("宇视")) return new Brand("宇视").cam();
        if (v.contains("tiandy") || v.contains("天地伟业")) return new Brand("天地伟业").cam();
        if (v.contains("tvt co") || v.contains("topsee") || v.contains("天视通")) return new Brand("天视通").cam();
        if (v.contains("xiongmai") || v.contains("雄迈") || v.contains("full han") || v.contains("fullhan")) {
            return new Brand("雄迈 / 富翰").cam();
        }
        if (v.contains("axis communications")) return new Brand("安讯士 AXIS").cam();
        if (v.contains("hanwha") || v.contains("techwin")) return new Brand("韩华 / 三星泰科").cam();
        if (v.contains("bosch security")) return new Brand("博世").cam();
        if (v.contains("vivotek")) return new Brand("晶睿 VIVOTEK").cam();
        if (v.contains("mobotix") || v.contains("arecont") || v.contains("avtech")
                || v.contains("geovision") || v.contains("brickcom") || v.contains("pelco")) {
            return new Brand(shortVendor(vendor)).cam();
        }
        if (v.contains("tp-link") || v.contains("tplink") || v.contains("vigi")) {
            return new Brand("TP-LINK").cam().net();
        }
        if (v.contains("shenzhen mercury") || v.contains("mercury communication")) {
            return new Brand("水星 MERCURY").cam().net();
        }
        if (v.contains("mercury security")) return new Brand("Mercury Security").door();
        if (v.contains("zkteco") || v.contains("中控智慧") || v.contains("zkt")) return new Brand("中控智慧 ZKTeco").door();
        if (v.contains("grandstream")) return new Brand("潮流网络").door().mob();
        if (v.contains("fanvil") || v.contains("yealink") || v.contains("亿联")) return new Brand("亿联 / 方位通信").door().mob();
        if (v.contains("synology") || v.contains("群晖")) return new Brand("群晖 Synology").storage();
        if (v.contains("qnap") || v.contains("威联通")) return new Brand("威联通 QNAP").storage();
        if (v.contains("terramaster") || v.contains("铁威马")) return new Brand("铁威马").storage();
        if (v.contains("asustor") || v.contains("truenas") || v.contains("ixsystems")
                || v.contains("openmediavault") || v.contains("buffalo")) {
            return new Brand(shortVendor(vendor)).storage();
        }
        if (v.contains("seagate") || v.contains("western digital") || v.contains("wdc")) {
            return new Brand(shortVendor(vendor)).storage();
        }
        // 打印机
        if (v.contains("hewlett-packard") || v.contains("hp inc") || v.contains("hp laserjet")) {
            return new Brand("惠普 HP").prn().computer();
        }
        if (v.contains("seiko epson") || v.contains("epson")) return new Brand("爱普生 EPSON").prn();
        if (v.contains("brother industries") || v.contains("brother, brother")) return new Brand("兄弟 Brother").prn();
        if (v.contains("canon")) return new Brand("佳能 Canon").prn();
        if (v.contains("lexmark") || v.contains("xerox") || v.contains("kyocera")
                || v.contains("ricoh") || v.contains("pantum") || v.contains("奔图")) {
            return new Brand(shortVendor(vendor)).prn();
        }
        // 网络设备
        if (v.contains("tenda") || v.contains("腾达")) return new Brand("腾达 Tenda").net();
        if (v.contains("fasten") || v.contains("迅捷")) return new Brand("迅捷 FAST").net();
        if (v.contains("netcore") || v.contains("磊科")) return new Brand("磊科 Netcore").net();
        if (v.contains("d-link") || v.contains("dlink")) return new Brand("友讯 D-LINK").net();
        if (v.contains("netgear")) return new Brand("NETGEAR").net();
        if (v.contains("linksys")) return new Brand("Linksys").net();
        if (v.contains("ubiquiti") || v.contains("ubnt")) return new Brand("Ubiquiti").net();
        if (v.contains("mikrotik")) return new Brand("MikroTik").net();
        if (v.contains("ruijie") || v.contains("锐捷")) return new Brand("锐捷 Ruijie").net();
        if (v.contains("h3c") || v.contains("new h3c")) return new Brand("新华三 H3C").net().sw();
        if (v.contains("cisco") || v.contains("meraki")) return new Brand("思科 Cisco").net().sw();
        if (v.contains("aruba")) return new Brand("Aruba").net();
        if (v.contains("zte ") || v.contains("中兴")) return new Brand("中兴 ZTE").net();
        if (v.contains("huawei") || v.contains("华为")) return new Brand("华为 Huawei").net().mob();
        // 手机 / 电脑
        if (v.contains("apple, inc")) return new Brand("苹果 Apple").mob().computer();
        if (v.contains("xiaomi") || v.contains("小米")) return new Brand("小米 Xiaomi").mob().iot();
        if (v.contains("samsung electronics") || v.contains("samsung mobile")) return new Brand("三星 Samsung").mob();
        if (v.contains("oppo") || v.contains("vivo mobile") || v.contains("honor device")
                || v.contains("oneplus") || v.contains("realme") || v.contains("meizu")) {
            return new Brand(shortVendor(vendor)).mob();
        }
        if (v.contains("dell") || v.contains("lenovo") || v.contains("联想")
                || v.contains("micro-star") || v.contains("gigabyte") || v.contains("acer")
                || v.contains("asus") || v.contains("华硕") || v.contains("intel corporate")
                || v.contains("realtek") || v.contains("microsoft")) {
            return new Brand(shortVendor(vendor)).computer();
        }
        // 家电 / IoT
        if (v.contains("hisense") || v.contains("skyworth") || v.contains("changhong")
                || v.contains("haier") || v.contains("midea") || v.contains("gree")
                || v.contains("tcl") || v.contains("espressif") || v.contains("tuya")
                || v.contains("amazon technologies") || v.contains("google, inc")) {
            return new Brand(shortVendor(vendor)).iot();
        }
        return null;
    }
}
