package com.anfang.toolbox.uvc;

import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.projection.MediaProjection;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 只录「预览画面」的录像器。
 *
 * 投屏（MediaProjection）拿到的是整块屏幕，MediaRecorder 只能整屏录，按钮、HUD、黑边都会进去。
 * 这里换成：投屏 → SurfaceTexture（GPU 外部纹理）→ 按预览画面矩形裁剪 → MediaCodec 编码 → MediaMuxer 写 MP4。
 * 全程 GPU 拷贝，不经过 CPU 读像素，1080p30 也不掉帧。
 *
 * 裁剪矩形以「屏幕像素」给出，输出分辨率按裁剪区宽高比计算，所以画面不会被拉伸。
 */
final class PreviewRecorder {

    interface Listener {
        void onStopped(File file, String note);

        void onError(String message);
    }

    private static final String MIME = "video/avc";
    private static final int FRAME_RATE = 30;
    private static final int BIT_RATE = 8 * 1000 * 1000;

    private final MediaProjection projection;
    private final int displayWidth;
    private final int displayHeight;
    private final int densityDpi;
    private final float u0;
    private final float v0;
    private final float u1;
    private final float v1;
    private final int outWidth;
    private final int outHeight;
    private final File output;
    private final Listener listener;

    private HandlerThread thread;
    private Handler handler;
    private MediaCodec codec;
    private MediaMuxer muxer;
    private SurfaceTexture texture;
    private Surface textureSurface;
    private VirtualDisplay virtualDisplay;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private int program;
    private int aPosition;
    private int aTexCoord;
    private int uTexMatrix;
    private int uTexture;
    private final int[] textureIds = new int[1];
    private final float[] matrix = new float[16];
    private FloatBuffer quad;
    private FloatBuffer texCoords;

    private int trackIndex = -1;
    private boolean muxerStarted;
    private volatile boolean running;
    private boolean finished;

    private final Runnable renderTask = new Runnable() {
        @Override
        public void run() {
            renderFrame();
        }
    };

    PreviewRecorder(MediaProjection projection, int displayWidth, int displayHeight, int densityDpi,
                    int cropX, int cropY, int cropW, int cropH, File output, Listener listener) {
        this.projection = projection;
        this.displayWidth = displayWidth;
        this.displayHeight = displayHeight;
        this.densityDpi = densityDpi;
        this.output = output;
        this.listener = listener;

        int x = Math.max(0, Math.min(cropX, displayWidth - 2));
        int y = Math.max(0, Math.min(cropY, displayHeight - 2));
        int w = Math.max(2, Math.min(cropW, displayWidth - x));
        int h = Math.max(2, Math.min(cropH, displayHeight - y));
        this.u0 = x / (float) displayWidth;
        this.v0 = y / (float) displayHeight;
        this.u1 = (x + w) / (float) displayWidth;
        this.v1 = (y + h) / (float) displayHeight;

        int width = Math.min(w, 1920);
        width = width % 2 == 0 ? width : width - 1;
        int height = Math.round(width * (h / (float) w));
        height = height % 2 == 0 ? height : height - 1;
        this.outWidth = Math.max(2, width);
        this.outHeight = Math.max(2, height);
    }

    int getOutputHeight() {
        return outHeight;
    }

    void start() {
        thread = new HandlerThread("anfang-recorder");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    setup();
                } catch (Throwable error) {
                    fail("启动失败：" + error.getClass().getSimpleName() + " " + error.getMessage());
                }
            }
        });
    }

    void stop() {
        if (handler == null || finished) return;
        handler.post(new Runnable() {
            @Override
            public void run() {
                stopInternal();
            }
        });
    }

    // ------------------------------------------------------------------ 初始化

    private void setup() throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(MIME, outWidth, outHeight);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        codec = MediaCodec.createEncoderByType(MIME);
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface input = codec.createInputSurface();

        File parent = output.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

        setupEgl(input);
        codec.start();
        setupTexture();
        running = true;
    }

    private void setupEgl(Surface input) throws Exception {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("no EGL display");
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new IllegalStateException("eglInitialize failed");
        }
        int[] attribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw new IllegalStateException("no EGL config");
        }
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("no EGL context");
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], input,
                new int[]{EGL14.EGL_NONE}, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("no EGL window surface");
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new IllegalStateException("eglMakeCurrent failed");
        }

        String vertex = "uniform mat4 uTexMatrix;\n"
                + "attribute vec4 aPosition;\n"
                + "attribute vec4 aTextureCoord;\n"
                + "varying vec2 vTextureCoord;\n"
                + "void main() {\n"
                + "  gl_Position = aPosition;\n"
                + "  vTextureCoord = (uTexMatrix * aTextureCoord).xy;\n"
                + "}\n";
        String fragment = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "varying vec2 vTextureCoord;\n"
                + "uniform samplerExternalOES uTexture;\n"
                + "void main() { gl_FragColor = texture2D(uTexture, vTextureCoord); }\n";

        program = link(vertex, fragment);
        aPosition = GLES20.glGetAttribLocation(program, "aPosition");
        aTexCoord = GLES20.glGetAttribLocation(program, "aTextureCoord");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uTexture = GLES20.glGetUniformLocation(program, "uTexture");

        quad = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f);
        texCoords = floats(u0, v0, u1, v0, u0, v1, u1, v1);
    }

    private void setupTexture() {
        GLES20.glGenTextures(1, textureIds, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureIds[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        texture = new SurfaceTexture(textureIds[0]);
        texture.setDefaultBufferSize(displayWidth, displayHeight);
        texture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override
            public void onFrameAvailable(SurfaceTexture surfaceTexture) {
                handler.post(renderTask);
            }
        }, handler);
        textureSurface = new Surface(texture);

        virtualDisplay = projection.createVirtualDisplay("anfang-preview-record",
                displayWidth, displayHeight, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                textureSurface, null, handler);
    }

    // ------------------------------------------------------------------ 渲染 + 编码

    private void renderFrame() {
        if (!running) return;
        try {
            texture.updateTexImage();
            texture.getTransformMatrix(matrix);

            GLES20.glViewport(0, 0, outWidth, outHeight);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(program);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureIds[0]);
            GLES20.glUniform1i(uTexture, 0);
            GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, matrix, 0);

            quad.position(0);
            GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 8, quad);
            GLES20.glEnableVertexAttribArray(aPosition);
            texCoords.position(0);
            GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 8, texCoords);
            GLES20.glEnableVertexAttribArray(aTexCoord);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPosition);
            GLES20.glDisableVertexAttribArray(aTexCoord);

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, texture.getTimestamp());
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                throw new IllegalStateException("eglSwapBuffers failed");
            }
            drain(false);
        } catch (Throwable error) {
            fail("编码中断：" + error.getClass().getSimpleName());
        }
    }

    private void drain(boolean endOfStream) {
        if (codec == null) return;
        if (endOfStream) {
            try {
                codec.signalEndOfInputStream();
            } catch (Throwable ignored) {
                // 已经停了
            }
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int status = codec.dequeueOutputBuffer(info, endOfStream ? 10000 : 0);
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return;
                continue;
            }
            if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted) {
                    trackIndex = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                }
                continue;
            }
            if (status < 0) return; // INFO_OUTPUT_BUFFERS_CHANGED 之类
            ByteBuffer buffer = codec.getOutputBuffer(status);
            if (buffer != null && info.size > 0 && muxerStarted) {
                buffer.position(info.offset);
                buffer.limit(info.offset + info.size);
                muxer.writeSampleData(trackIndex, buffer, info);
            }
            codec.releaseOutputBuffer(status, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
        }
    }

    // ------------------------------------------------------------------ 收尾

    private void stopInternal() {
        if (finished) return;
        finished = true;
        running = false;
        if (texture != null) {
            try {
                texture.setOnFrameAvailableListener(null);
            } catch (Throwable ignored) {
                // 忽略
            }
        }
        if (virtualDisplay != null) {
            try {
                virtualDisplay.release();
            } catch (Throwable ignored) {
                // 忽略
            }
            virtualDisplay = null;
        }
        try {
            drain(true);
        } catch (Throwable ignored) {
            // 收尾失败不影响已写入的帧
        }
        releaseAll();
        if (listener != null) {
            listener.onStopped(output, outWidth + "×" + outHeight);
        }
        if (thread != null) thread.quitSafely();
    }

    private void fail(String message) {
        if (finished) return;
        finished = true;
        running = false;
        releaseAll();
        try {
            if (output.exists() && output.length() == 0) output.delete();
        } catch (Throwable ignored) {
            // 忽略
        }
        if (listener != null) listener.onError(message);
        if (thread != null) thread.quitSafely();
    }

    private void releaseAll() {
        try {
            if (codec != null) {
                codec.stop();
                codec.release();
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        codec = null;
        try {
            if (muxer != null) {
                if (muxerStarted) muxer.stop();
                muxer.release();
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        muxer = null;
        muxerStarted = false;
        try {
            if (texture != null) texture.release();
        } catch (Throwable ignored) {
            // 忽略
        }
        texture = null;
        try {
            if (textureSurface != null) textureSurface.release();
        } catch (Throwable ignored) {
            // 忽略
        }
        textureSurface = null;
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglTerminate(eglDisplay);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        eglSurface = EGL14.EGL_NO_SURFACE;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        if (textureIds[0] != 0) {
            GLES20.glDeleteTextures(1, textureIds, 0);
            textureIds[0] = 0;
        }
        if (program != 0) {
            GLES20.glDeleteProgram(program);
            program = 0;
        }
    }

    // ------------------------------------------------------------------ 工具

    private static int link(String vertex, String fragment) {
        int vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(vs, vertex);
        GLES20.glCompileShader(vs);
        int fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(fs, fragment);
        GLES20.glCompileShader(fs);
        int id = GLES20.glCreateProgram();
        GLES20.glAttachShader(id, vs);
        GLES20.glAttachShader(id, fs);
        GLES20.glLinkProgram(id);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, linked, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (linked[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(id);
            GLES20.glDeleteProgram(id);
            throw new IllegalStateException("program link failed: " + log);
        }
        return id;
    }

    private static FloatBuffer floats(float... values) {
        FloatBuffer buffer = ByteBuffer.allocateDirect(values.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        buffer.put(values);
        buffer.position(0);
        return buffer;
    }
}