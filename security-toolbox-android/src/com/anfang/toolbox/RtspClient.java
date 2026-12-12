package com.anfang.toolbox;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 极简 RTSP 客户端：TCP 交错的 RTP 收流 + H.264 / H.265 解包。
 * 纯 JDK 实现（不依赖 Android），便于在主机上用 JVM 联调。
 *
 * 只做必需的四步：DESCRIBE / SETUP(interleaved) / PLAY / TEARDOWN，
 * 认证支持 Basic 与 Digest(MD5)。
 */
public class RtspClient {

    public interface Listener {
        /** 拿到 SPS/PPS（H.265 还有 VPS），用于初始化解码器。 */
        void onVideoConfig(String mime, byte[] vps, byte[] sps, byte[] pps);

        /** 一帧 NALU（不含起始码）。 */
        void onNal(byte[] nalu, boolean keyframe);

        void onInfo(String message);

        void onError(String message);
    }

    private static final Pattern RTSP_OK = Pattern.compile("RTSP/1\\.[01]\\s+(\\d{3})");
    private static final Pattern SDP_VIDEO = Pattern.compile("m=video[^\\r\\n]*", Pattern.CASE_INSENSITIVE);
    private static final Pattern RTPMAP = Pattern.compile("a=rtpmap:(\\d+)\\s+([A-Za-z0-9\\-]+)/90000", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTROL = Pattern.compile("a=control:([^\\r\\n]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FMT = Pattern.compile("a=fmtp:[^\\r\\n]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPROP = Pattern.compile("sprop-parameter-sets=([^;\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPROP_HEVC = Pattern.compile("sprop-(vps|sps|pps)=([^;\\s]+)", Pattern.CASE_INSENSITIVE);

    private final String url;
    private final String user;
    private final String password;
    private final Listener listener;

    private Socket socket;
    private DatagramSocket udpSocket;
    private volatile boolean udpMode;
    private InputStream in;
    private OutputStream out;
    private volatile boolean running;
    private volatile boolean closed;
    private int seq = 0;
    private String session = "";
    private String authHeader = "";
    private String challenge = "";
    private int ncCounter = 0;
    private String cnonce = "";
    private String contentBase = "";
    private Thread thread;

    private String codec = "";
    private String trackUrl = "";
    private String videoControl = "";
    private byte[] vps;
    private byte[] sps;
    private byte[] pps;

    // 解包缓冲：一帧可能跨多个 NAL，且 FU-A 需要拼接
    private long frames;
    private long bytes;

    public RtspClient(String url, String user, String password, Listener listener) {
        this.url = url;
        this.user = user == null ? "" : user;
        this.password = password == null ? "" : password;
        this.listener = listener;
    }

    public long frameCount() {
        return frames;
    }

    public long byteCount() {
        return bytes;
    }

    public String codecName() {
        return codec;
    }

    /** 后台拉流。 */
    /** 统一出口：同时写 logcat 与页面日志，方便真机排查。 */
    private void info(String message) {
        try {
            android.util.Log.i("AnFangRtsp", message);
        } catch (Throwable ignored) {
        }
        // 调试期旁路：把完整报文落到应用私有目录，便于 adb run-as 直接取原文字节
        try {
            java.io.FileWriter w = new java.io.FileWriter(
                    "/data/data/com.anfang.toolbox/files/rtsp-debug.log", true);
            w.write(new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date()) + "  " + message + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
        try {
            listener.onInfo(message);
        } catch (Throwable ignored) {
        }
    }

    public void start() {
        if (thread != null) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    loop();
                } catch (Exception error) {
                    if (!closed) {
                        listener.onError(readable(error));
                    }
                } finally {
                    running = false;
                    closeQuietly();
                    if (!closed) {
                        info("已断开");
                    }
                }
            }
        }, "rtsp-client");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        closed = true;
        running = false;
        try {
            if (out != null && !session.isEmpty()) {
                sendRequest("TEARDOWN " + trackUrl + " RTSP/1.0", null);
            }
        } catch (Exception ignored) {
            // ignore
        }
        closeQuietly();
        Thread current = thread;
        thread = null;
        if (current != null && current != Thread.currentThread()) {
            try {
                current.join(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ------------------------------------------------------------ 主流程

    private void loop() throws Exception {
        open();

        String sdp;
        try {
            sdp = describe();
        } catch (IOException first) {
            String msg = first.getMessage() == null ? "" : first.getMessage();
            boolean authIssue = msg.contains("密码") || msg.contains("认证") || msg.contains("401");
            if (!running || !authIssue) throw first;
            // 海康这类设备有时把第一轮的 Digest 直接判失效（尤其刚被别的客户端连过），
            // 换一条新连接重新挑战一次通常就通了
            info("首次认证被拒（" + msg + "），换新连接再试一次");
            closeQuietly();
            resetAuth();
            Thread.sleep(500);
            if (!running) return;
            open();
            sdp = describe();
        }
        if (!running) return;
        parseSdp(sdp);
        if (codec.isEmpty()) {
            throw new IOException("该地址没有可解码的视频轨道（仅支持 H.264 / H.265）");
        }
        info("编码 " + codec);
        notifyConfig();

        setup();
        play();
        if (udpMode) {
            while (running) {
                Thread.sleep(8000);
                keepAlive();
            }
        } else {
            readLoop();
        }
    }

    private void open() throws Exception {
        URI uri = URI.create(url);
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 554;
        socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.connect(new InetSocketAddress(host, port), 6000);
        socket.setSoTimeout(15000);
        in = socket.getInputStream();
        out = socket.getOutputStream();
        info("已连接 " + host + ":" + port);
    }

    private void resetAuth() {
        authHeader = "";
        challenge = "";
        session = "";
        cnonce = "";
        ncCounter = 0;
        seq = 0;
    }

    private String describe() throws Exception {
        String body = sendRequest("DESCRIBE " + url + " RTSP/1.0", "Accept: application/sdp\r\n");
        if (!running) return "";
        return body;
    }

    private void setup() throws Exception {
        try {
            setupInterleaved();
        } catch (IOException tcpError) {
            info("TCP 交织被拒：" + tcpError.getMessage() + "，改试 UDP");
            session = "";
            setupUdp();
        }
    }

    private void setupInterleaved() throws Exception {
        info("SETUP " + trackUrl + "（TCP 交织）");
        sendRequest("SETUP " + trackUrl + " RTSP/1.0",
                "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
        if (session.isEmpty()) {
            throw new IOException("未返回会话号");
        }
        udpMode = false;
        info("SETUP 完成（TCP 交织）");
    }

    private void setupUdp() throws Exception {
        closeUdp();
        udpSocket = new DatagramSocket(0);
        udpSocket.setReceiveBufferSize(1024 * 1024);
        final DatagramSocket receiver = udpSocket;
        int port = receiver.getLocalPort();
        info("SETUP " + trackUrl + "（UDP " + port + "）");
        sendRequest("SETUP " + trackUrl + " RTSP/1.0",
                "Transport: RTP/AVP;unicast;client_port=" + port + "-" + (port + 1) + "\r\n");
        if (session.isEmpty()) {
            throw new IOException("设备拒绝了 TCP 与 UDP 两种传输方式");
        }
        udpMode = true;
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buffer = new byte[65536];
                while (running) {
                    try {
                        DatagramPacket datagram = new DatagramPacket(buffer, buffer.length);
                        receiver.receive(datagram);
                        int size = datagram.getLength();
                        if (size > 12) {
                            if (bytes == 0) info("收到 RTP 包（UDP）len=" + size);
                            bytes += size;
                            handleRtp(datagram.getData(), size);
                        }
                    } catch (Exception stop) {
                        return;
                    }
                }
            }
        }, "rtsp-udp");
        worker.setDaemon(true);
        worker.start();
        info("SETUP 完成（UDP），等待数据包");
    }

    private void closeUdp() {
        DatagramSocket socket = udpSocket;
        udpSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void play() throws Exception {
        String target = contentBase.isEmpty() ? url : contentBase;
        info("PLAY " + target);
        sendRequest("PLAY " + target + " RTSP/1.0", "Range: npt=0.000-\r\n");
        info("开始收流");
    }

    private void readLoop() throws Exception {
        byte[] head = new byte[4];
        byte[] packet = new byte[65536];
        int sinceKeepAlive = 0;
        long lastInfo = System.currentTimeMillis();

        while (running) {
            if (!readFully(head, 4)) break;
            if (head[0] == '$') {
                int channel = head[1] & 0xFF;
                int length = ((head[2] & 0xFF) << 8) | (head[3] & 0xFF);
                if (length <= 0 || length > packet.length) {
                    throw new IOException("RTP 包长度异常: " + length);
                }
                if (!readFully(packet, length)) break;
                if (channel % 2 == 0) {
                    if (bytes == 0) info("收到 RTP 包 ch=" + channel + " len=" + length);
                    bytes += length;
                    handleRtp(packet, length);
                }
                sinceKeepAlive += length;
                if (sinceKeepAlive > 1024 * 512) {
                    sinceKeepAlive = 0;
                    keepAlive();
                }
                long now = System.currentTimeMillis();
                if (now - lastInfo > 4000) {
                    lastInfo = now;
                    info("接收中 · " + (bytes / 1024) + " KB / " + frames + " 帧");
                }
                continue;
            }
            // 服务端主动塞过来的 RTSP 响应（如 ANNOUNCE），读掉整段
            readResponseBody(head, packet);
        }
    }

    /** 保活只发不读：响应由收流循环按普通 RTSP 报文吞掉，避免和交错 RTP 抢流。 */
    private void keepAlive() {
        try {
            String target = contentBase.isEmpty() ? url : contentBase;
            StringBuilder request = new StringBuilder();
            request.append("OPTIONS ").append(target).append(" RTSP/1.0\r\n");
            request.append("CSeq: ").append(++seq).append("\r\n");
            if (!session.isEmpty()) request.append("Session: ").append(session).append("\r\n");
            if (!challenge.isEmpty()) {
                authHeader = buildAuth(challenge, "OPTIONS " + target + " RTSP/1.0");
                request.append("Authorization: ").append(authHeader).append("\r\n");
            }
            request.append("\r\n");
            out.write(request.toString().getBytes("UTF-8"));
            out.flush();
        } catch (Exception ignored) {
            // ignore
        }
    }

    // ------------------------------------------------------------ RTSP 报文

    private String sendRequest(String requestLine, String extra) throws Exception {
        return sendRequest(requestLine, extra, false);
    }

    private String sendRequest(String requestLine, String extra, boolean quiet) throws Exception {
        String response = exchange(requestLine, extra, quiet, false);
        if (response == null) return "";
        int code = statusOf(response);
        if (code == 401 || (code == 400 && header(response, "WWW-Authenticate") != null)) {
            String head = digestChallenge(response);
            if (head == null || head.isEmpty()) {
                throw new IOException("设备要求认证，但未返回认证方式");
            }
            challenge = head;
            ncCounter = 0;
            cnonce = md5(String.valueOf(System.nanoTime()));
            authHeader = buildAuth(challenge, requestLine);
            info("挑战：" + clip(challenge, 150));
            info("认证头：" + clip(authHeader, 200));
            response = exchange(requestLine, extra, quiet, true);
            if (response == null) return "";
            code = statusOf(response);
            if (code == 401 || code == 400) {
                // 有些设备第一次挑战给的 nonce 已失效，会再回一个 401 + 新挑战（stale）。
                // 这种情况要拿新挑战重算，而不是直接判密码错。
                String again = digestChallenge(response);
                if (again != null && !again.isEmpty() && !again.equals(challenge)) {
                    info("设备给了新的认证挑战，重算后再试");
                    challenge = again;
                    ncCounter = 0;
                    cnonce = md5(String.valueOf(System.nanoTime()));
                    authHeader = buildAuth(challenge, requestLine);
                    response = exchange(requestLine, extra, quiet, true);
                    if (response != null) code = statusOf(response);
                    else return "";
                }
            }
            if (code == 401 || code == 400) {
                // 凭证被拒时先清空再看设备是否给新的认证要求，避免"400 死循环"
                info("应答：" + brief(response));
                info("401原文：" + response.replace("\r", "").replace("\n", " | "));
                info("密码长度：" + password.length());
                if (code == 401) throw new IOException("用户名或密码错误");
                throw new IOException("设备拒绝了取流请求（400），已尝试 Digest 认证");
            }
        }
        if (code >= 400) {
            String reason = statusText(response);
            info("应答：" + brief(response));
            if (code == 404) reason = "通道地址不存在（" + requestLine.split(" ")[1] + "）";
            if (code == 401) reason = "用户名或密码错误";
            if (code == 453) reason = "设备流数量已达上限";
            if (code == 503) reason = "设备忙（同时连接数过多）";
            throw new IOException(reason.isEmpty() ? "RTSP " + code : reason);
        }
        return response;
    }

    private static String esc(String text) {
        if (text == null) return "";
        return text.replace("\r", "\\r").replace("\n", "\\n");
    }

    private static String clip(String text, int max) {
        if (text == null) return "";
        return text.length() > max ? text.substring(0, max) + "…" : text;
    }

    private String brief(String response) {
        String raw = response.replace('\r', ' ').replace('\n', '/');
        return raw.length() > 200 ? raw.substring(0, 200) : raw;
    }

    /** 设备可能同时下发 Basic 与 Digest，优先用 Digest。 */
    private String digestChallenge(String response) {
        String digestLine = null;
        String anyLine = null;
        for (String line : response.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.toLowerCase(Locale.US).startsWith("www-authenticate:")) continue;
            String value = trimmed.substring("www-authenticate:".length()).trim();
            if (anyLine == null) anyLine = value;
            if (value.toLowerCase(Locale.US).startsWith("digest")) {
                digestLine = value;
                break;
            }
        }
        return digestLine != null ? digestLine : anyLine;
    }

    private String exchange(String requestLine, String extra, boolean quiet, boolean withAuth) throws Exception {
        StringBuilder request = new StringBuilder();
        request.append(requestLine).append("\r\n");
        request.append("CSeq: ").append(++seq).append("\r\n");
        request.append("User-Agent: AnFangToolbox/1.5\r\n");
        if (!session.isEmpty() && !requestLine.startsWith("DESCRIBE") && !requestLine.startsWith("SETUP")) {
            request.append("Session: ").append(session).append("\r\n");
        }
        if (withAuth && !authHeader.isEmpty()) {
            request.append("Authorization: ").append(authHeader).append("\r\n");
        }
        if (extra != null) request.append(extra);
        request.append("\r\n");
        out.write(request.toString().getBytes("UTF-8"));
        out.flush();
        if (withAuth) info("发出：" + esc(request.toString()));

        String response = readMessage();
        if (response == null) {
            if (quiet) return null;
            throw new IOException("设备无响应");
        }
        if (!withAuth || statusOf(response) >= 400) info("收到：" + esc(response));
        String sid = header(response, "Session");
        if (sid != null && !sid.isEmpty()) {
            int semi = sid.indexOf(';');
            session = semi > 0 ? sid.substring(0, semi).trim() : sid.trim();
        }
        String base = header(response, "Content-Base");
        if (base != null && !base.isEmpty() && "DESCRIBE".equals(requestLine.substring(0, 8))) {
            contentBase = base.trim();
        }
        return response;
    }

    private String readMessage() throws Exception {
        StringBuilder builder = new StringBuilder();
        byte[] one = new byte[1];
        while (true) {
            int read = in.read(one);
            if (read < 0) return null;
            char c = (char) (one[0] & 0xFF);
            builder.append(c);
            int size = builder.length();
            if (c == '\n' && size >= 4
                    && builder.charAt(size - 2) == '\r'
                    && builder.charAt(size - 3) == '\n'
                    && builder.charAt(size - 4) == '\r') {
                builder.setLength(size - 4);
                break;
            }
            if (size > 16384) throw new IOException("RTSP 响应头过长");
        }
        String head = builder.toString();
        String lengthValue = header(head, "Content-Length");
        int length = 0;
        if (lengthValue != null) {
            try {
                length = Integer.parseInt(lengthValue.trim());
            } catch (NumberFormatException ignored) {
                length = 0;
            }
        }
        String body = "";
        if (length > 0 && length < 512 * 1024) {
            byte[] buf = new byte[length];
            if (!readFully(buf, length)) return head;
            body = new String(buf, "UTF-8");
        }
        return head + "\n" + body;
    }

    /** 读取服务端主动下发的 RTSP 报文（例如 OPTIONS 响应、ANNOUNCE），避免流水线错位。 */
    private void readResponseBody(byte[] head, byte[] buffer) throws Exception {
        StringBuilder line = new StringBuilder();
        line.append((char) (head[0] & 0xFF)).append((char) (head[1] & 0xFF))
                .append((char) (head[2] & 0xFF)).append((char) (head[3] & 0xFF));
        byte[] one = new byte[1];
        while (!line.toString().endsWith("\r\n\r\n")) {
            int read = in.read(one);
            if (read < 0) return;
            line.append((char) (one[0] & 0xFF));
            if (line.length() > 8192) break;
        }
        Matcher m = Pattern.compile("Content-Length:\\s*(\\d+)", Pattern.CASE_INSENSITIVE).matcher(line);
        if (m.find()) {
            int length = Integer.parseInt(m.group(1));
            if (length > 0 && length < buffer.length) readFully(buffer, length);
        }
    }

    private boolean readFully(byte[] buffer, int length) throws Exception {
        int offset = 0;
        while (offset < length) {
            int read = in.read(buffer, offset, length - offset);
            if (read < 0) return false;
            offset += read;
        }
        return true;
    }

    private int statusOf(String response) {
        Matcher m = RTSP_OK.matcher(response);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private String statusText(String response) {
        int index = response.indexOf('\n');
        String line = index > 0 ? response.substring(0, index) : response;
        String[] parts = line.trim().split("\\s+", 3);
        return parts.length >= 3 ? parts[2] : line;
    }

    private String header(String response, String name) {
        String[] lines = response.split("\n");
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            if (line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 认证

    private String buildAuth(String challenge, String requestLine) throws Exception {
        String[] parts = requestLine.split(" ");
        String method = parts[0];
        String target = parts.length > 1 ? parts[1] : url;
        String lower = challenge.toLowerCase(Locale.US);
        if (lower.startsWith("basic")) {
            return "Basic " + base64((user + ":" + password).getBytes("UTF-8"));
        }
        if (!lower.startsWith("digest")) {
            return "Basic " + base64((user + ":" + password).getBytes("UTF-8"));
        }
        String realm = param(challenge, "realm");
        String nonce = param(challenge, "nonce");
        String opaque = param(challenge, "opaque");
        String qopRaw = param(challenge, "qop");
        String algorithm = param(challenge, "algorithm");

        String ha1 = md5(user + ":" + realm + ":" + password);
        String ha2 = md5(method + ":" + target);
        ncCounter++;
        String nc = String.format(Locale.US, "%08x", ncCounter);
        if (cnonce == null || cnonce.isEmpty()) {
            cnonce = md5(String.valueOf(System.currentTimeMillis()));
        }

        StringBuilder value = new StringBuilder("Digest ");
        value.append("username=\"").append(user).append("\"");
        value.append(", realm=\"").append(realm).append("\"");
        value.append(", nonce=\"").append(nonce).append("\"");
        value.append(", uri=\"").append(target).append("\"");

        String response;
        if (qopRaw != null && qopRaw.toLowerCase(Locale.US).contains("auth")) {
            response = md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2);
            value.append(", qop=auth, nc=").append(nc);
            value.append(", cnonce=\"").append(cnonce).append("\"");
        } else {
            response = md5(ha1 + ":" + nonce + ":" + ha2);
        }
        value.append(", response=\"").append(response).append("\"");
        if (algorithm != null && !algorithm.isEmpty()) {
            value.append(", algorithm=").append(algorithm);
        }
        if (opaque != null && !opaque.isEmpty()) {
            value.append(", opaque=\"").append(opaque).append("\"");
        }
        return value.toString();
    }

    private static String param(String challenge, String key) {
        Matcher m = Pattern.compile(key + "\\s*=\\s*\"?([^\",]+)\"?", Pattern.CASE_INSENSITIVE).matcher(challenge);
        return m.find() ? m.group(1).trim() : "";
    }

    private static String md5(String text) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("MD5");
        byte[] bytes = digest.digest(text.getBytes("UTF-8"));
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private static String base64(byte[] data) {
        StringBuilder out = new StringBuilder((data.length + 2) / 3 * 4);
        for (int i = 0; i < data.length; i += 3) {
            int a = data[i] & 0xFF;
            int b = i + 1 < data.length ? data[i + 1] & 0xFF : 0;
            int c = i + 2 < data.length ? data[i + 2] & 0xFF : 0;
            out.append(B64[a >> 2]);
            out.append(B64[((a & 0x03) << 4) | (b >> 4)]);
            out.append(i + 1 < data.length ? B64[((b & 0x0F) << 2) | (c >> 6)] : '=');
            out.append(i + 2 < data.length ? B64[c & 0x3F] : '=');
        }
        return out.toString();
    }

    private static byte[] decodeBase64(String text) {
        if (text == null || text.isEmpty()) return null;
        StringBuilder clean = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (indexOf(c) >= 0) clean.append(c);
        }
        return decodeClean(clean);
    }

    private static int indexOf(char c) {
        for (int i = 0; i < B64.length; i++) {
            if (B64[i] == c) return i;
        }
        return -1;
    }

    private static byte[] decodeClean(CharSequence clean) {
        int length = clean.length();
        if (length < 4) return null;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(length * 3 / 4 + 3);
        int buffer = 0;
        int bits = 0;
        for (int i = 0; i < length; i++) {
            int value = indexOf(clean.charAt(i));
            if (value < 0) continue;
            buffer = (buffer << 6) | value;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------ SDP

    private void parseSdp(String sdp) {
        if (sdp == null || sdp.isEmpty()) return;
        String body = sdp;
        int index = sdp.indexOf("v=");
        if (index > 0) body = sdp.substring(index);

        String[] lines = body.split("\r?\n");
        String currentControl = "";
        String videoSection = "";
        boolean inVideo = false;
        List<String> videoLines = new ArrayList<String>();
        for (String line : lines) {
            line = line.trim();
            if (line.startsWith("m=")) {
                if (inVideo) break;
                inVideo = line.startsWith("m=video");
                if (inVideo) videoLines.add(line);
                continue;
            }
            if (inVideo) videoLines.add(line);
        }
        if (videoLines.isEmpty()) return;
        StringBuilder section = new StringBuilder();
        for (String line : videoLines) section.append(line).append('\n');
        videoSection = section.toString();

        Matcher rm = RTPMAP.matcher(videoSection);
        int payloadType = -1;
        while (rm.find()) {
            String name = rm.group(2).toUpperCase(Locale.US);
            if ("H264".equals(name) || "H265".equals(name) || "HEVC".equals(name)) {
                payloadType = Integer.parseInt(rm.group(1));
                codec = "H265".equals(name) || "HEVC".equals(name) ? "H265" : "H264";
                break;
            }
        }
        if (payloadType < 0) {
            // 没有 rtpmap 时按常用动态载荷猜测
            codec = videoSection.contains("H265") || videoSection.contains("h265") ? "H265" : "H264";
        }

        Matcher cm = CONTROL.matcher(videoSection);
        while (cm.find()) {
            currentControl = cm.group(1).trim();
        }
        videoControl = currentControl;
        if (videoControl.isEmpty()) {
            videoControl = "track1";
        }
        if (videoControl.startsWith("rtsp://")) {
            trackUrl = videoControl;
        } else {
            String base = contentBase.isEmpty() ? url : contentBase;
            if (videoControl.startsWith("/")) {
                URI uri = URI.create(base);
                trackUrl = uri.getScheme() + "://" + uri.getAuthority() + videoControl;
            } else {
                trackUrl = base.endsWith("/") ? base + videoControl : base + "/" + videoControl;
            }
        }

        String fmtp = "";
        Matcher fm = FMT.matcher(videoSection);
        while (fm.find()) fmtp += fm.group();

        if ("H265".equals(codec)) {
            Matcher hm = SPROP_HEVC.matcher(fmtp);
            while (hm.find()) {
                byte[] value = decodeBase64(hm.group(2));
                if ("vps".equalsIgnoreCase(hm.group(1))) vps = value;
                if ("sps".equalsIgnoreCase(hm.group(1))) sps = value;
                if ("pps".equalsIgnoreCase(hm.group(1))) pps = value;
            }
        } else {
            Matcher sm = SPROP.matcher(fmtp);
            if (sm.find()) {
                String raw = sm.group(1);
                String[] items = raw.split(",");
                if (items.length >= 2) {
                    sps = decodeBase64(items[0]);
                    pps = decodeBase64(items[1]);
                } else if (items.length == 1) {
                    sps = decodeBase64(items[0]);
                }
            }
        }
    }

    private void notifyConfig() {
        listener.onVideoConfig("H265".equals(codec) ? "video/hevc" : "video/avc", vps, sps, pps);
    }

    // ------------------------------------------------------------ RTP / RTP 解包

    private void handleRtp(byte[] packet, int length) {
        if (length < 12) return;
        int version = (packet[0] >> 6) & 0x03;
        if (version != 2) return;
        int cc = packet[0] & 0x0F;
        boolean extension = (packet[0] & 0x10) != 0;
        int offset = 12 + cc * 4;
        if (extension) {
            if (offset + 4 > length) return;
            int extLength = ((packet[offset + 2] & 0xFF) << 8) | (packet[offset + 3] & 0xFF);
            offset += 4 + extLength * 4;
        }
        if (offset >= length) return;
        if ("H265".equals(codec)) {
            depacketizeH265(packet, offset, length);
        } else {
            depacketizeH264(packet, offset, length);
        }
    }

    private void emit(byte[] nalu, boolean keyframe) {
        if (nalu == null || nalu.length == 0) return;
        frames++;
        listener.onNal(nalu, keyframe);
    }

    // ---- H.264

    private void depacketizeH264(byte[] data, int offset, int length) {
        int end = length;
        int type = data[offset] & 0x1F;
        if (type >= 1 && type <= 23) {
            byte[] nalu = new byte[end - offset];
            System.arraycopy(data, offset, nalu, 0, nalu.length);
            emit(nalu, type == 5);
            return;
        }
        if (type == 24) { // STAP-A
            int cursor = offset + 1;
            while (cursor + 2 <= end) {
                int size = ((data[cursor] & 0xFF) << 8) | (data[cursor + 1] & 0xFF);
                cursor += 2;
                if (size <= 0 || cursor + size > end) break;
                byte[] nalu = new byte[size];
                System.arraycopy(data, cursor, nalu, 0, size);
                emit(nalu, (nalu[0] & 0x1F) == 5);
                cursor += size;
            }
            return;
        }
        if (type == 28) { // FU-A
            int fuHeader = data[offset + 1] & 0xFF;
            boolean start = (fuHeader & 0x80) != 0;
            boolean stop = (fuHeader & 0x40) != 0;
            int nalType = fuHeader & 0x1F;
            int payloadStart = offset + 2;
            if (start) {
                pending = new byte[end - payloadStart + 1];
                pending[0] = (byte) ((data[offset] & 0xE0) | nalType);
                System.arraycopy(data, payloadStart, pending, 1, end - payloadStart);
                pendingKeyframe = nalType == 5;
                return;
            }
            if (pending != null) {
                int old = pending.length;
                byte[] merged = new byte[old + (end - payloadStart)];
                System.arraycopy(pending, 0, merged, 0, old);
                System.arraycopy(data, payloadStart, merged, old, end - payloadStart);
                pending = merged;
                if (stop) {
                    byte[] nalu = pending;
                    pending = null;
                    emit(nalu, pendingKeyframe);
                }
            }
        }
    }

    // ---- H.265

    private void depacketizeH265(byte[] data, int offset, int length) {
        int end = length;
        int type = (data[offset] >> 1) & 0x3F;
        if (type < 48) { // 单 NAL
            byte[] nalu = new byte[end - offset];
            System.arraycopy(data, offset, nalu, 0, nalu.length);
            emit(nalu, isHevcKeyframe(type));
            return;
        }
        if (type == 48) { // AP
            int cursor = offset + 2;
            while (cursor + 2 <= end) {
                int size = ((data[cursor] & 0xFF) << 8) | (data[cursor + 1] & 0xFF);
                cursor += 2;
                if (size <= 0 || cursor + size > end) break;
                byte[] nalu = new byte[size];
                System.arraycopy(data, cursor, nalu, 0, size);
                int nalType = (nalu[0] >> 1) & 0x3F;
                emit(nalu, isHevcKeyframe(nalType));
                cursor += size;
            }
            return;
        }
        if (type == 49) { // FU
            int fuHeader = data[offset + 2] & 0xFF;
            boolean start = (fuHeader & 0x80) != 0;
            boolean stop = (fuHeader & 0x40) != 0;
            int nalType = fuHeader & 0x3F;
            int payloadStart = offset + 3;
            if (start) {
                pending = new byte[end - payloadStart + 2];
                pending[0] = (byte) ((data[offset] & 0x81) | (nalType << 1));
                pending[1] = data[offset + 1];
                System.arraycopy(data, payloadStart, pending, 2, end - payloadStart);
                pendingKeyframe = isHevcKeyframe(nalType);
                return;
            }
            if (pending != null) {
                int old = pending.length;
                byte[] merged = new byte[old + (end - payloadStart)];
                System.arraycopy(pending, 0, merged, 0, old);
                System.arraycopy(data, payloadStart, merged, old, end - payloadStart);
                pending = merged;
                if (stop) {
                    byte[] nalu = pending;
                    pending = null;
                    emit(nalu, pendingKeyframe);
                }
            }
        }
    }

    private static boolean isHevcKeyframe(int nalType) {
        return nalType >= 16 && nalType <= 21;
    }

    private byte[] pending;
    private boolean pendingKeyframe;

    private void closeQuietly() {
        closeUdp();
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
            // ignore
        }
        socket = null;
        in = null;
        out = null;
    }

    private static String readable(Exception error) {
        String message = error.getMessage();
        if (message == null || message.isEmpty()) return "预览失败：" + error.getClass().getSimpleName();
        if (message.contains("ECONNREFUSED")) return "设备拒绝连接，请确认 RTSP 端口已开启";
        if (message.contains("No route") || message.contains("unreachable")) return "网络不可达，请检查与设备是否同网段";
        if (message.contains("timeout") || message.contains("timed out")) return "连接超时，设备无响应";
        return message;
    }
}