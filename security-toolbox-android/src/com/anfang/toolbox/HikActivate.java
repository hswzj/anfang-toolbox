package com.anfang.toolbox;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * 海康未激活设备的 ISAPI 激活。
 *
 * 流程：GET /SDK/activateStatus 确认未激活 → 生成 RSA-1024 密钥对，把模数（128 字节）的
 * 十六进制字符串再 Base64 后放进 <PublicKey><key> POST /ISAPI/Security/challenge →
 * 设备返回 <Challenge><key>（base64→hex→RSA 密文），用私钥解密得到 32 字符十六进制随机串 →
 * AES-128-ECB：key = hex 解码后的 16 字节；明文 = 随机串前 16 个字符 + 密码（补 0 到 16 倍数）→
 * 密文转 hex 再 Base64 放进 <password> PUT /ISAPI/System/activate。
 */
public class HikActivate {

    private static final Pattern KEY_TAG = Pattern.compile("<key>([^<]*)</key>");
    private static final Pattern ACTIVATED = Pattern.compile("<Activated>\\s*(true|false)\\s*</Activated>", Pattern.CASE_INSENSITIVE);

    public static boolean isActivated(String ip) throws Exception {
        Boolean state = activationStatus(ip, 4000, 6000);
        if (state == null) throw new Exception("设备不支持 ISAPI 激活（未返回激活状态）");
        return state;
    }

    /**
     * 查询海康设备激活状态；返回 null 表示设备不支持 / 超时 / 非海康，
     * 供扫描阶段标注「未激活」，不要把未知状态误判成未激活。
     */
    public static Boolean activationStatus(String ip, int connectMs, int readMs) {
        try {
            String body = request(ip, "GET", "/SDK/activateStatus", null, connectMs, readMs);
            Matcher matcher = ACTIVATED.matcher(body);
            if (!matcher.find()) return null;
            return Boolean.valueOf("true".equalsIgnoreCase(matcher.group(1)));
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 激活设备并设置管理员 admin 的密码。 */
    public static String activate(String ip, String password) throws Exception {
        if (password == null || password.length() < 8) throw new Exception("激活密码至少 8 位");
        if (password.length() > 16) throw new Exception("海康激活密码最长 16 位");
        if (isActivated(ip)) throw new Exception("设备已激活，无需重复激活（改密码请用批量改密码）");

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        KeyPair pair = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) pair.getPublic();
        byte[] modulus = publicKey.getModulus().toByteArray();
        if (modulus.length > 128) {
            modulus = Arrays.copyOfRange(modulus, modulus.length - 128, modulus.length);
        } else if (modulus.length < 128) {
            byte[] padded = new byte[128];
            System.arraycopy(modulus, 0, padded, 128 - modulus.length, modulus.length);
            modulus = padded;
        }
        String keyB64 = Base64.encodeToString(hex(modulus).getBytes("UTF-8"), Base64.NO_WRAP);

        String publicKeyXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<PublicKey version=\"2.0\" xmlns=\"http://www.isapi.org/ver20/XMLSchema\">"
                + "<key>" + keyB64 + "</key></PublicKey>";
        String challenge = request(ip, "POST", "/ISAPI/Security/challenge", publicKeyXml);
        Matcher matcher = KEY_TAG.matcher(challenge);
        if (!matcher.find()) throw new Exception("设备未返回激活挑战数据");
        byte[] encrypted = unhex(new String(Base64.decode(matcher.group(1).trim(), Base64.DEFAULT), "UTF-8"));

        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.DECRYPT_MODE, pair.getPrivate());
        byte[] decrypted = rsa.doFinal(encrypted);
        if (decrypted.length > 32) {
            decrypted = Arrays.copyOfRange(decrypted, decrypted.length - 32, decrypted.length);
        }
        String random = new String(decrypted, "UTF-8");
        if (!random.matches("[0-9a-fA-F]{32}")) throw new Exception("设备返回的随机串格式异常");

        byte[] passwordBytes = password.getBytes("UTF-8");
        int blocks = (16 + passwordBytes.length + 15) / 16;
        byte[] plain = new byte[blocks * 16];
        System.arraycopy(random.getBytes("UTF-8"), 0, plain, 0, 16);
        System.arraycopy(passwordBytes, 0, plain, 16, passwordBytes.length);
        Cipher aes = Cipher.getInstance("AES/ECB/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(unhex(random), "AES"));
        String passwordB64 = Base64.encodeToString(hex(aes.doFinal(plain)).getBytes("UTF-8"), Base64.NO_WRAP);

        String activateXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<ActivateInfo version=\"2.0\" xmlns=\"http://www.isapi.org/ver20/XMLSchema\">"
                + "<password>" + passwordB64 + "</password></ActivateInfo>";
        String response = request(ip, "PUT", "/ISAPI/System/activate", activateXml);
        String code = tag(response, "statusCode");
        if (!"1".equals(code)) {
            String status = tag(response, "statusString");
            if (status.isEmpty()) status = tag(response, "subStatusCode");
            throw new Exception("设备拒绝激活：" + (status.isEmpty() ? "未知原因" : status));
        }
        if (!isActivated(ip)) throw new Exception("激活接口返回成功，但设备状态仍未激活");
        if (!new Isapi(ip, "admin", password).available()) {
            throw new Exception("设备已激活，但用新密码回连校验失败");
        }
        return "激活成功，管理员 admin 密码已设置";
    }

    private static String request(String ip, String method, String path, String body) throws Exception {
        return request(ip, method, path, body, 4000, 6000);
    }

    private static String request(String ip, String method, String path, String body,
                                  int connectMs, int readMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://" + ip + path).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestProperty("Content-Type", "application/xml; charset=utf-8");
            conn.setRequestProperty("Accept", "application/xml");
            if (body != null) {
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes("UTF-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream out = conn.getOutputStream();
                out.write(bytes);
                out.flush();
                out.close();
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = "";
            if (stream != null) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int read;
                while ((read = stream.read(chunk)) > 0) buffer.write(chunk, 0, read);
                stream.close();
                text = buffer.toString("UTF-8");
            }
            if (code >= 400) {
                String status = tag(text, "statusString");
                throw new Exception("设备返回 HTTP " + code + (status.isEmpty() ? "" : "（" + status + "）"));
            }
            return text;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String tag(String xml, String name) {
        if (xml == null) return "";
        Matcher matcher = Pattern.compile("<" + name + ">([^<]*)</" + name + ">").matcher(xml);
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    private static String hex(byte[] data) {
        StringBuilder out = new StringBuilder();
        for (byte b : data) out.append(String.format(Locale.US, "%02x", b & 0xff));
        return out.toString();
    }

    private static byte[] unhex(String text) {
        if (text == null) return new byte[0];
        String clean = text.trim();
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i + 1 < clean.length(); i += 2) {
            out[i / 2] = (byte) Integer.parseInt(clean.substring(i, i + 2), 16);
        }
        return out;
    }
}
