package com.anfang.toolbox;

import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RTSP 地址探测：各品牌摄像机的取流路径互不相同，这里并发对候选路径做 DESCRIBE，
 * 命中 200 即认为找到了真实地址；401 说明路径存在但账号不对（作为次选记录）。
 * 纯 JDK 实现，可在 JVM 上直接联调。
 */
public class RtspProbe {

    public static class Result {
        public boolean ok;
        public String url = "";
        public String message = "";
        public boolean needsAuth;
        public final List<String> tried = new ArrayList<String>();
    }

    private static final Pattern STATUS = Pattern.compile("RTSP/1\\.[01]\\s+(\\d{3})");

    private RtspProbe() {
    }

    /** 并发探测候选路径，返回首个可播放地址。 */
    public static Result probe(String ip, int port, String user, String pass, String[] paths) {
        Result result = new Result();
        final List<String> candidates = new ArrayList<String>();
        for (String path : paths) {
            if (path == null) continue;
            String trimmed = path.trim();
            if (trimmed.isEmpty()) continue;
            String url = trimmed.startsWith("rtsp://") ? trimmed : "rtsp://" + ip + ":" + port + "/"
                    + (trimmed.startsWith("/") ? trimmed.substring(1) : trimmed);
            if (!candidates.contains(url)) candidates.add(url);
        }
        if (candidates.isEmpty()) {
            result.message = "没有可探测的候选地址";
            return result;
        }

        final CountDownLatch latch = new CountDownLatch(candidates.size());
        final AtomicBoolean found = new AtomicBoolean(false);
        // 任意一条路径明确 401 就停止继续探测：多条路径同时试错会被摄像头判定为暴力破解并锁定来源 IP
        final AtomicBoolean authRejected = new AtomicBoolean(false);
        final AtomicReference<String> good = new AtomicReference<String>();
        final AtomicReference<String> authOnly = new AtomicReference<String>();
        final List<String> tried = java.util.Collections.synchronizedList(new ArrayList<String>());
        // 低价 IPC（海康 B12 这类）同时扛不住十几条 RTSP 连接，一次打满会把它打到
        // "什么请求都回 401"的状态，所以限制同时在跑的探测数量
        final Semaphore guard = new Semaphore(4);

        for (final String url : candidates) {
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (found.get() || authRejected.get()) return;
                        guard.acquire();
                        try {
                            if (found.get() || authRejected.get()) return;
                            int code = describe(url, user, pass);
                            tried.add(pathOf(url) + " → " + code);
                            if (code == 200) {
                                good.compareAndSet(null, url);
                                found.set(true);
                            } else if (code == 401) {
                                authRejected.set(true);
                                if (authOnly.get() == null) authOnly.compareAndSet(null, url);
                            }
                        } finally {
                            guard.release();
                        }
                    } catch (Exception ignored) {
                        // 连接失败按不可用处理
                    } finally {
                        latch.countDown();
                    }
                }
            }, "rtsp-probe");
            thread.setDaemon(true);
            thread.start();
        }

        try {
            latch.await();
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        result.tried.addAll(tried);
        String hit = good.get();
        if (hit != null) {
            result.ok = true;
            result.url = hit;
            result.message = "已找到取流地址 " + pathOf(hit);
            return result;
        }
        String auth = authOnly.get();
        if (auth != null) {
            result.url = auth;
            result.needsAuth = true;
            result.message = "路径 " + pathOf(auth) + " 存在，但设备拒绝认证：密码可能不对，或连续失败过多已被临时锁定（约 30 分钟，断电重启可立即解除）";
            return result;
        }
        result.message = "所有候选路径都不可用，设备可能关闭了 RTSP 或使用私有端口";
        return result;
    }

    /** 只做一次 DESCRIBE，返回状态码；先匿名再按 401 挑战补认证。 */
    public static int describe(String url, String user, String pass) throws IOException {
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(hostOf(url), portOf(url)), 2600);
            socket.setSoTimeout(2600);
            String[] first = request(socket, url, "", 1);
            int code = Integer.parseInt(first[0]);
            Log.i("AnFangProbe", pathOf(url) + " 裸请求 → " + code);
            if (code != 401) return code;
            String challenge = first[1];
            if (challenge == null || challenge.isEmpty()) return code;
            Log.i("AnFangProbe", "挑战 → " + challenge);
            String auth = buildAuth(challenge, "DESCRIBE " + url, user == null ? "" : user, pass == null ? "" : pass);
            if (auth.isEmpty()) return code;
            Log.i("AnFangProbe", "认证头 → " + auth);
            int second = Integer.parseInt(request(socket, url, auth, 2)[0]);
            Log.i("AnFangProbe", pathOf(url) + " 带认证 → " + second);
            return second;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    /** 返回 {状态码, WWW-Authenticate 挑战}。 */
    private static String[] request(Socket socket, String url, String auth, int seq) throws IOException {
        OutputStream out = socket.getOutputStream();
        StringBuilder builder = new StringBuilder();
        builder.append("DESCRIBE ").append(url).append(" RTSP/1.0\r\n");
        builder.append("CSeq: ").append(seq).append("\r\n");
        builder.append("User-Agent: AnFangToolbox/1.4\r\n");
        builder.append("Accept: application/sdp\r\n");
        if (auth != null && !auth.isEmpty()) {
            builder.append("Authorization: ").append(auth).append("\r\n");
        }
        builder.append("\r\n");
        out.write(builder.toString().getBytes("UTF-8"));
        out.flush();

        InputStream in = socket.getInputStream();
        StringBuilder head = new StringBuilder();
        int read;
        while ((read = in.read()) >= 0) {
            head.append((char) (read & 0xFF));
            int size = head.length();
            if (size >= 4 && head.charAt(size - 1) == '\n' && head.charAt(size - 2) == '\r'
                    && head.charAt(size - 3) == '\n' && head.charAt(size - 4) == '\r') {
                break;
            }
            if (size > 8192) break;
        }
        String text = head.toString();
        Matcher status = STATUS.matcher(text);
        int code = status.find() ? Integer.parseInt(status.group(1)) : 0;
        String challenge = "";
        if (code == 401) {
            Matcher authHeader = Pattern.compile("WWW-Authenticate:\\s*([^\\r\\n]+)", Pattern.CASE_INSENSITIVE).matcher(text);
            challenge = authHeader.find() ? authHeader.group(1).trim() : "";
        }
        return new String[] {String.valueOf(code), challenge};
    }

    private static String buildAuth(String challenge, String requestLine, String user, String pass) {
        String lower = challenge.toLowerCase(Locale.US);
        if (!lower.startsWith("digest")) {
            return "Basic " + base64((user + ":" + pass).getBytes());
        }
        String realm = param(challenge, "realm");
        String nonce = param(challenge, "nonce");
        String qop = param(challenge, "qop");
        String target = requestLine.substring(requestLine.indexOf(' ') + 1);
        try {
            String ha1 = md5(user + ":" + realm + ":" + pass);
            String ha2 = md5("DESCRIBE:" + target);
            String nc = "00000001";
            String cnonce = md5(String.valueOf(System.currentTimeMillis()));
            String response = qop.toLowerCase(Locale.US).contains("auth")
                    ? md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2)
                    : md5(ha1 + ":" + nonce + ":" + ha2);
            StringBuilder value = new StringBuilder("Digest ");
            value.append("username=\"").append(user).append("\"");
            value.append(", realm=\"").append(realm).append("\"");
            value.append(", nonce=\"").append(nonce).append("\"");
            value.append(", uri=\"").append(target).append("\"");
            if (qop.toLowerCase(Locale.US).contains("auth")) {
                value.append(", qop=auth, nc=").append(nc).append(", cnonce=\"").append(cnonce).append("\"");
            }
            value.append(", response=\"").append(response).append("\"");
            String opaque = param(challenge, "opaque");
            if (!opaque.isEmpty()) value.append(", opaque=\"").append(opaque).append("\"");
            return value.toString();
        } catch (Exception error) {
            return "";
        }
    }

    private static String param(String challenge, String key) {
        Matcher matcher = Pattern.compile(key + "\\s*=\\s*\"?([^\",]+)\"?", Pattern.CASE_INSENSITIVE).matcher(challenge);
        return matcher.find() ? matcher.group(1).trim() : "";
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
        StringBuilder out = new StringBuilder();
        int index = 0;
        while (index + 2 < data.length) {
            int b0 = data[index++] & 0xFF;
            int b1 = data[index++] & 0xFF;
            int b2 = data[index++] & 0xFF;
            out.append(B64[b0 >> 2]);
            out.append(B64[((b0 & 0x03) << 4) | (b1 >> 4)]);
            out.append(B64[((b1 & 0x0F) << 2) | (b2 >> 6)]);
            out.append(B64[b2 & 0x3F]);
        }
        int rest = data.length - index;
        if (rest == 1) {
            int b0 = data[index] & 0xFF;
            out.append(B64[b0 >> 2]);
            out.append(B64[(b0 & 0x03) << 4]);
            out.append("==");
        } else if (rest == 2) {
            int b0 = data[index] & 0xFF;
            int b1 = data[index + 1] & 0xFF;
            out.append(B64[b0 >> 2]);
            out.append(B64[((b0 & 0x03) << 4) | (b1 >> 4)]);
            out.append(B64[(b1 & 0x0F) << 2]);
            out.append('=');
        }
        return out.toString();
    }

    private static String hostOf(String url) {
        String rest = url.substring("rtsp://".length());
        int slash = rest.indexOf('/');
        String hostPort = slash >= 0 ? rest.substring(0, slash) : rest;
        int colon = hostPort.indexOf(':');
        return colon >= 0 ? hostPort.substring(0, colon) : hostPort;
    }

    private static int portOf(String url) {
        String rest = url.substring("rtsp://".length());
        int slash = rest.indexOf('/');
        String hostPort = slash >= 0 ? rest.substring(0, slash) : rest;
        int colon = hostPort.indexOf(':');
        if (colon < 0) return 554;
        try {
            return Integer.parseInt(hostPort.substring(colon + 1));
        } catch (NumberFormatException error) {
            return 554;
        }
    }

    private static String pathOf(String url) {
        String rest = url.substring("rtsp://".length());
        int slash = rest.indexOf('/');
        return slash >= 0 ? rest.substring(slash) : "/";
    }
}