package com.anfang.toolbox;

import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;

/**
 * 极简本地静态服务器：把 assets/www 以 http://127.0.0.1:port 提供出来。
 * 这样 WebView 里跑的是标准同源页面，ES module、fetch、localStorage 都正常。
 */
public class LocalServer {

    private static final Map<String, String> MIME = new HashMap<>();

    static {
        MIME.put("html", "text/html; charset=utf-8");
        MIME.put("js", "application/javascript; charset=utf-8");
        MIME.put("mjs", "application/javascript; charset=utf-8");
        MIME.put("css", "text/css; charset=utf-8");
        MIME.put("json", "application/json; charset=utf-8");
        MIME.put("svg", "image/svg+xml");
        MIME.put("png", "image/png");
        MIME.put("jpg", "image/jpeg");
        MIME.put("jpeg", "image/jpeg");
        MIME.put("webp", "image/webp");
        MIME.put("ico", "image/x-icon");
        MIME.put("woff", "font/woff");
        MIME.put("woff2", "font/woff2");
        MIME.put("ttf", "font/ttf");
        MIME.put("map", "application/json; charset=utf-8");
    }

    private final AssetManager assets;
    private ServerSocket serverSocket;
    private volatile boolean running;

    public LocalServer(AssetManager assets) {
        this.assets = assets;
    }

    public int start() throws IOException {
        // 固定端口：WebView 的 localStorage 按 origin(含端口) 隔离，端口每次变化会丢密码库
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        serverSocket = null;
        for (int port = 47821; port < 47831; port++) {
            try {
                serverSocket = new ServerSocket(port, 16, loopback);
                break;
            } catch (IOException busy) {
                serverSocket = null;
            }
        }
        if (serverSocket == null) {
            serverSocket = new ServerSocket(0, 16, loopback);
        }
        running = true;
        final ServerSocket socket = serverSocket;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        final Socket client = socket.accept();
                        Thread worker = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handle(client);
                            }
                        });
                        worker.setDaemon(true);
                        worker.start();
                    } catch (IOException error) {
                        if (!running) break;
                    }
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return serverSocket.getLocalPort();
    }

    private void handle(Socket client) {
        try {
            client.setSoTimeout(4000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), "UTF-8"));
            String requestLine = reader.readLine();
            while (true) {
                String header = reader.readLine();
                if (header == null || header.isEmpty()) break;
            }
            if (requestLine == null) {
                client.close();
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                client.close();
                return;
            }
            String path = URLDecoder.decode(parts[1], "UTF-8");
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);
            if (path.endsWith("/")) path = path + "index.html";

            String assetPath = "www" + path;
            byte[] body = readAsset(assetPath);
            if (body == null) {
                body = readAsset("www/index.html");
                assetPath = "www/index.html";
            }
            if (body == null) {
                write(client, 404, "text/plain; charset=utf-8", "not found".getBytes("UTF-8"));
                return;
            }
            write(client, 200, mimeOf(assetPath), body);
        } catch (Exception ignored) {
            try {
                client.close();
            } catch (IOException ignored2) {
                // ignore
            }
        }
    }

    private void write(Socket client, int code, String type, byte[] body) throws IOException {
        OutputStream out = client.getOutputStream();
        String head = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(body);
        out.flush();
        client.close();
    }

    private byte[] readAsset(String path) {
        InputStream input = null;
        try {
            input = assets.open(path);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) > 0) {
                buffer.write(chunk, 0, read);
            }
            return buffer.toByteArray();
        } catch (Exception error) {
            return null;
        } finally {
            if (input != null) {
                try {
                    input.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }

    private String mimeOf(String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        String type = MIME.get(path.substring(dot + 1).toLowerCase());
        return type == null ? "application/octet-stream" : type;
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
            // ignore
        }
    }
}