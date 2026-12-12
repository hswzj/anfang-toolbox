package com.anfang.toolbox;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * 摄像头实时预览：TextureView + MediaCodec 硬解。
 *
 * 用 TextureView 而不是 SurfaceView：SurfaceView 的画面是独立图层，叠在 WebView 上时
 * 容易遇到被网页层遮住、z-order 不生效的黑屏；TextureView 直接参与 View 绘制，
 * 遮挡关系由布局决定，位置稳定。RTSP 拉流由 {@link RtspClient} 完成。
 */
public class PreviewView extends TextureView implements TextureView.SurfaceTextureListener {

    public interface Callback {
        void onPreview(String state, String message, int width, int height);

        void onLog(String line);
    }

    private static final String TAG = "AnFangPreview";
    private static final int MAX_QUEUE = 90;
    /** 解码器启动后多久还看不到画面就判定失败。 */
    private static final long FIRST_FRAME_TIMEOUT = 12000;

    private Callback callback;
    private RtspClient client;
    private MediaCodec decoder;
    private Surface decodeSurface;
    private Thread decodeThread;
    private volatile boolean running;
    private final ArrayDeque<byte[]> queue = new ArrayDeque<byte[]>();
    private String pendingUrl;
    private String pendingUser;
    private String pendingPass;
    private boolean surfaceReady;
    private volatile int renderedFrames;
    private int videoWidth;
    private int videoHeight;

    public PreviewView(Context context) {
        super(context);
        // TextureView 不允许设置背景 drawable（会抛 UnsupportedOperationException），
        // 画面区的黑色由外层布局负责。
        setSurfaceTextureListener(this);
    }

    public void setCallback(Callback callback) {
        this.callback = callback;
    }

    public int videoWidth() {
        return videoWidth;
    }

    public int videoHeight() {
        return videoHeight;
    }

    // ------------------------------------------------------------ 对外

    public void play(String url, String user, String pass) {
        pendingUrl = url;
        pendingUser = user;
        pendingPass = pass;
        if (surfaceReady) {
            startStream();
        }
    }

    public void stop() {
        stopStream();
        pendingUrl = null;
    }

    public boolean isPlaying() {
        return running;
    }

    // ------------------------------------------------------------ 内部

    private void startStream() {
        stopStream();
        if (pendingUrl == null) return;
        running = true;
        renderedFrames = 0;
        report("connecting", "正在连接视频流…", 0, 0);
        log("开始拉流 " + pendingUrl);

        client = new RtspClient(pendingUrl, pendingUser, pendingPass, new RtspClient.Listener() {
            @Override
            public void onVideoConfig(String mime, byte[] vps, byte[] sps, byte[] pps) {
                prepareDecoder(mime, vps, sps, pps);
            }

            @Override
            public void onNal(byte[] nalu, boolean keyframe) {
                if (!running) return;
                synchronized (queue) {
                    if (queue.size() > MAX_QUEUE) {
                        queue.pollFirst();
                    }
                    queue.addLast(withStartCode(nalu));
                    queue.notifyAll();
                }
            }

            @Override
            public void onInfo(String message) {
                log(message);
                if (message.startsWith("接收中")) return;
                report(running ? "playing" : "stopped", message, videoWidth, videoHeight);
            }

            @Override
            public void onError(String message) {
                lastError = message == null ? "" : message;
                log("失败：" + message);
                report("error", message, 0, 0);
            }
        });
        client.start();
    }

    private void stopStream() {
        running = false;
        synchronized (queue) {
            queue.clear();
            queue.notifyAll();
        }
        if (client != null) {
            client.stop();
            client = null;
        }
        if (decodeThread != null) {
            try {
                decodeThread.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            decodeThread = null;
        }
        releaseDecoder();
    }

    private void prepareDecoder(String mime, byte[] vps, byte[] sps, byte[] pps) {
        try {
            releaseDecoder();
            MediaFormat format = MediaFormat.createVideoFormat(mime, 1920, 1080);
            boolean hevc = mime != null && mime.contains("hevc");
            if (hevc) {
                // H.265 各家实现差异较大，统一把 VPS/SPS/PPS 合成一个 csd-0
                ByteBuffer csd = concatConfig(vps, sps, pps);
                if (csd != null) format.setByteBuffer("csd-0", csd);
            } else {
                if (sps != null && sps.length > 0) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(sps)));
                }
                if (pps != null && pps.length > 0) {
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(pps)));
                }
            }
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024);

            SurfaceTexture texture = getSurfaceTexture();
            if (texture == null) {
                log("画面窗口尚未就绪");
                report("error", "视频窗口未就绪，请退出重进预览", 0, 0);
                return;
            }
            decodeSurface = new Surface(texture);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(format, decodeSurface, null, 0);
            decoder.start();
            decodeThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    drainDecoder();
                }
            }, "preview-decode");
            decodeThread.setDaemon(true);
            decodeThread.start();
            log("解码器已启动：" + mime);
            report("playing", "解码器就绪（" + ("video/hevc".equals(mime) ? "H.265" : "H.264") + "）", videoWidth, videoHeight);
            watchdog();
        } catch (Exception error) {
            Log.w(TAG, "prepareDecoder", error);
            String detail = error.getClass().getSimpleName()
                    + (error.getMessage() == null ? "" : " " + error.getMessage());
            log("解码器初始化失败：" + detail);
            report("error", "手机不支持该视频编码或解码器初始化失败：" + detail, 0, 0);
        }
    }

    private volatile String lastError = "";

    /** 连上了却迟迟没画面时，把原因说清楚，别让人对着黑屏猜。 */
    private void watchdog() {
        postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!running || renderedFrames > 0) return;
                int nals = client == null ? 0 : (int) client.frameCount();
                String codec = client == null ? "" : client.codecName();
                String detail;
                if (!lastError.isEmpty() && nals == 0) {
                    detail = lastError;
                } else if (nals == 0) {
                    detail = "已连上设备但没收到视频数据，可能流被占用或通道不对";
                } else {
                    detail = "已收到 " + nals + " 个" + (codec.isEmpty() ? "视频数据包" : " " + codec + " 数据包")
                            + "，但 " + (FIRST_FRAME_TIMEOUT / 1000) + " 秒内没有解码出画面";
                }
                log(detail);
                report("error", detail, 0, 0);
            }
        }, FIRST_FRAME_TIMEOUT);
    }

    /** 把 VPS/SPS/PPS 连成一段 Annex-B 配置数据。 */
    private static ByteBuffer concatConfig(byte[] vps, byte[] sps, byte[] pps) {
        int total = 0;
        for (byte[] item : new byte[][] {vps, sps, pps}) {
            if (item != null && item.length > 0) total += item.length + 4;
        }
        if (total == 0) return null;
        ByteBuffer buffer = ByteBuffer.allocate(total);
        for (byte[] item : new byte[][] {vps, sps, pps}) {
            if (item == null || item.length == 0) continue;
            buffer.put(withStartCode(item));
        }
        buffer.flip();
        return buffer;
    }

    private void releaseDecoder() {
        MediaCodec current = decoder;
        decoder = null;
        if (current != null) {
            try {
                current.stop();
            } catch (Exception ignored) {
                // ignore
            }
            try {
                current.release();
            } catch (Exception ignored) {
                // ignore
            }
        }
        if (decodeSurface != null) {
            try {
                decodeSurface.release();
            } catch (Exception ignored) {
                // ignore
            }
            decodeSurface = null;
        }
    }

    private static byte[] withStartCode(byte[] nalu) {
        byte[] out = new byte[nalu.length + 4];
        out[0] = 0;
        out[1] = 0;
        out[2] = 0;
        out[3] = 1;
        System.arraycopy(nalu, 0, out, 4, nalu.length);
        return out;
    }

    private void drainDecoder() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int failures = 0;
        while (running && decoder != null) {
            byte[] nalu;
            synchronized (queue) {
                while (queue.isEmpty() && running) {
                    try {
                        queue.wait(200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                nalu = queue.pollFirst();
            }
            if (!running) return;
            if (nalu != null) {
                try {
                    int index = decoder.dequeueInputBuffer(8000);
                    if (index >= 0) {
                        ByteBuffer buffer = decoder.getInputBuffer(index);
                        if (buffer != null) {
                            buffer.clear();
                            if (buffer.remaining() >= nalu.length) {
                                buffer.put(nalu);
                                decoder.queueInputBuffer(index, 0, nalu.length, System.nanoTime() / 1000, 0);
                            } else {
                                decoder.queueInputBuffer(index, 0, 0, System.nanoTime() / 1000, 0);
                            }
                        }
                    }
                } catch (Exception error) {
                    failures++;
                    if (failures > 30) {
                        log("送入解码器失败：" + error.getClass().getSimpleName());
                        report("error", "解码异常：" + error.getClass().getSimpleName(), 0, 0);
                        return;
                    }
                }
            }
            try {
                while (true) {
                    int outIndex = decoder.dequeueOutputBuffer(info, 0);
                    if (outIndex >= 0) {
                        boolean render = info.size > 0;
                        decoder.releaseOutputBuffer(outIndex, render);
                        if (render) {
                            renderedFrames++;
                            if (renderedFrames == 1) log("首帧已上屏");
                            maybeReportSize();
                        }
                    } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat format = decoder.getOutputFormat();
                        videoWidth = format.getInteger(MediaFormat.KEY_WIDTH);
                        videoHeight = format.getInteger(MediaFormat.KEY_HEIGHT);
                        log("解码尺寸 " + videoWidth + "×" + videoHeight);
                        report("playing", "画面 " + videoWidth + "×" + videoHeight, videoWidth, videoHeight);
                    } else {
                        break;
                    }
                }
            } catch (Exception error) {
                failures++;
                if (failures > 30) {
                    log("渲染失败：" + error.getClass().getSimpleName());
                    report("error", "渲染异常：" + error.getClass().getSimpleName(), 0, 0);
                    return;
                }
            }
        }
    }

    private long lastSizeReport;

    private void maybeReportSize() {
        long now = System.currentTimeMillis();
        if (now - lastSizeReport < 3000) return;
        lastSizeReport = now;
        report("playing", "画面 " + videoWidth + "×" + videoHeight, videoWidth, videoHeight);
    }

    private void report(final String state, final String message, final int width, final int height) {
        if (callback == null) return;
        post(new Runnable() {
            @Override
            public void run() {
                callback.onPreview(state, message == null ? "" : message, width, height);
            }
        });
    }

    private void log(final String line) {
        if (callback == null) return;
        post(new Runnable() {
            @Override
            public void run() {
                callback.onLog(line);
            }
        });
    }

    // ------------------------------------------------------------ SurfaceTexture

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        surfaceReady = true;
        log("预览窗口就绪 " + width + "×" + height);
        if (pendingUrl != null) {
            startStream();
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        log("预览窗口尺寸变化 " + width + "×" + height);
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        surfaceReady = false;
        stopStream();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
        // 帧由 MediaCodec 直接送入 SurfaceTexture，这里不需要额外处理
    }
}