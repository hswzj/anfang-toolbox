package com.anfang.toolbox.uvc;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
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
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 采集卡的画面先进自己的 GL 管线，再"一帧画两遍"：
 *
 *   摄像头(SurfaceTexture/OES) -> 着色器 -> ① 屏幕上的 SurfaceView（用户看到的预览）
 *                                       -> ② MediaCodec 编码器（录屏写文件）
 *
 * 好处是录屏拿到的是纯视频帧，跟屏幕上有没有按钮、HUD 完全无关，
 * 所以录屏期间按钮可以一直显示、可点，录出来的视频也不会带 UI。
 */
public final class UvcGlPipe implements SurfaceTexture.OnFrameAvailableListener {

    private static final String TAG = "AnFangUvc";

    public interface Listener {
        void onSaved(File file, long bytes, long frames);

        void onError(String message);
    }

    private static final float[] QUAD = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
    private static final float[] TEX = {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};

    private static final String VERTEX =
            "attribute vec4 aPos;\n"
                    + "attribute vec4 aTex;\n"
                    + "uniform mat4 uTexMat;\n"
                    + "varying vec2 vTex;\n"
                    + "void main() {\n"
                    + "  gl_Position = aPos;\n"
                    + "  vTex = (uTexMat * vec4(aTex.xy, 0.0, 1.0)).xy;\n"
                    + "}\n";

    private static final String FRAGMENT =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float;\n"
                    + "varying vec2 vTex;\n"
                    + "uniform samplerExternalOES uTex;\n"
                    + "void main() {\n"
                    + "  gl_FragColor = texture2D(uTex, vTex);\n"
                    + "}\n";

    private final HandlerThread thread;
    private final Handler handler;
    private final Listener listener;
    private final int width;
    private final int height;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLConfig eglConfig;
    private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
    private EGLSurface screenEgl = EGL14.EGL_NO_SURFACE;
    private EGLSurface encoderEgl = EGL14.EGL_NO_SURFACE;
    private int screenW = 1;
    private int screenH = 1;

    private SurfaceTexture cameraTexture;
    private Surface cameraSurface;
    private int oesTexture;
    private int program;
    private int aPos;
    private int aTex;
    private int uTexMat;
    private int uTex;
    private FloatBuffer quadBuf;
    private FloatBuffer texBuf;
    private final float[] texMatrix = new float[16];
    private final AtomicBoolean framePending = new AtomicBoolean(false);

    private MediaCodec encoder;
    private Surface encoderSurface;
    private MediaMuxer muxer;
    private int trackIndex = -1;
    private boolean muxerStarted;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private boolean recording;
    private File recordFile;
    private long recordFrames;

    private volatile boolean released;
    private long frameCount;

    public UvcGlPipe(final int width, final int height, final Listener listener) {
        this.width = width & ~1;
        this.height = height & ~1;
        this.listener = listener;
        this.thread = new HandlerThread("uvc-gl");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    initGl();
                } catch (Throwable error) {
                    Log.w(TAG, "gl init failed", error);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            // 继续，后面拿不到 surface 会各自降级
        }
    }

    /** 交给 UVCCamera.setPreviewDisplay() 的画面出口。 */
    public Surface getCameraSurface() {
        return cameraSurface;
    }

    public boolean isReady() {
        return cameraSurface != null && cameraTexture != null;
    }

    public boolean isRecording() {
        return recording;
    }

    //======================================================================================
    // 屏幕预览
    //======================================================================================

    public void setScreenHolder(final SurfaceHolder holder) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                attachScreen(holder);
            }
        });
    }

    public void clearScreen() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                detachScreen();
            }
        });
    }

    private void attachScreen(SurfaceHolder holder) {
        if (released || eglDisplay == EGL14.EGL_NO_DISPLAY) return;
        detachScreen();
        try {
            Surface surface = holder.getSurface();
            if (surface == null || !surface.isValid()) return;
            screenEgl = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface,
                    new int[]{EGL14.EGL_NONE}, 0);
            if (screenEgl == EGL14.EGL_NO_SURFACE) {
                Log.w(TAG, "screen egl surface null, err=" + EGL14.eglGetError());
                return;
            }
            refreshScreenSize();
        } catch (Throwable error) {
            Log.w(TAG, "attach screen failed", error);
        }
    }

    private void detachScreen() {
        if (screenEgl != EGL14.EGL_NO_SURFACE) {
            makeCurrent(pbuffer);
            EGL14.eglDestroySurface(eglDisplay, screenEgl);
            screenEgl = EGL14.EGL_NO_SURFACE;
        }
    }

    private void refreshScreenSize() {
        int[] value = new int[1];
        if (EGL14.eglQuerySurface(eglDisplay, screenEgl, EGL14.EGL_WIDTH, value, 0)) {
            screenW = Math.max(1, value[0]);
        }
        if (EGL14.eglQuerySurface(eglDisplay, screenEgl, EGL14.EGL_HEIGHT, value, 0)) {
            screenH = Math.max(1, value[0]);
        }
    }

    //======================================================================================
    // 录屏
    //======================================================================================

    public void startRecording(final File file, final int fps) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    startEncoder(file, fps);
                } catch (Throwable error) {
                    Log.w(TAG, "start encoder failed", error);
                    recordFile = null;
                    recording = false;
                    releaseEncoder();
                    if (listener != null) {
                        listener.onError("录屏启动失败：" + error.getClass().getSimpleName()
                                + (error.getMessage() == null ? "" : " · " + error.getMessage()));
                    }
                }
            }
        });
    }

    public void stopRecording() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                finishEncoder(true);
            }
        });
    }

    private void startEncoder(File file, int fps) throws Exception {
        if (released || eglDisplay == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("GL 未就绪");
        releaseEncoder();
        recordFile = file;
        recordFrames = 0;

        int bitrate = Math.max(4_000_000, width * height * 4);
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(15, Math.min(60, fps)));
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        encoder = MediaCodec.createEncoderByType("video/avc");
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoderSurface = encoder.createInputSurface();
        encoder.start();
        encoderEgl = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, encoderSurface,
                new int[]{EGL14.EGL_NONE}, 0);
        if (encoderEgl == EGL14.EGL_NO_SURFACE) {
            throw new IllegalStateException("编码器画面创建失败 err=" + EGL14.eglGetError());
        }
        muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        trackIndex = -1;
        muxerStarted = false;
        recording = true;
    }

    private void finishEncoder(boolean notify) {
        if (!recording && encoder == null) return;
        recording = false;
        File file = recordFile;
        long frames = recordFrames;
        String failure = null;
        try {
            drainEncoder(true);
        } catch (Throwable error) {
            failure = error.getClass().getSimpleName();
        }
        releaseEncoder();
        if (notify && listener != null) {
            if (failure != null) {
                listener.onError("录屏保存失败：" + failure);
            } else if (file == null || frames <= 0) {
                listener.onError("录屏没有拿到画面帧");
            } else if (!file.exists() || file.length() <= 0) {
                listener.onError("录屏文件为空");
            } else {
                listener.onSaved(file, file.length(), frames);
            }
        }
        recordFile = null;
    }

    private void releaseEncoder() {
        if (encoderEgl != EGL14.EGL_NO_SURFACE) {
            makeCurrent(pbuffer);
            EGL14.eglDestroySurface(eglDisplay, encoderEgl);
            encoderEgl = EGL14.EGL_NO_SURFACE;
        }
        if (encoder != null) {
            try {
                encoder.stop();
            } catch (Throwable ignored) {
                // 已经停了
            }
            try {
                encoder.release();
            } catch (Throwable ignored) {
                // 已经释放
            }
            encoder = null;
        }
        if (encoderSurface != null) {
            try {
                encoderSurface.release();
            } catch (Throwable ignored) {
                // 已经释放
            }
            encoderSurface = null;
        }
        if (muxer != null) {
            try {
                if (muxerStarted) muxer.stop();
            } catch (Throwable ignored) {
                // 没有样本时 stop 会抛，忽略
            }
            try {
                muxer.release();
            } catch (Throwable ignored) {
                // 已经释放
            }
            muxer = null;
        }
        trackIndex = -1;
        muxerStarted = false;
    }

    private void drainEncoder(boolean endOfStream) {
        if (encoder == null) return;
        if (endOfStream) {
            try {
                encoder.signalEndOfInputStream();
            } catch (Throwable ignored) {
                // 已经结束
            }
        }
        int guard = 0;
        while (!released) {
            int index;
            try {
                index = encoder.dequeueOutputBuffer(bufferInfo, endOfStream ? 10000 : 0);
            } catch (Throwable error) {
                return;
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return;
                if (++guard > 50) return;
                continue;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxer != null && !muxerStarted) {
                    trackIndex = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                }
                continue;
            }
            if (index < 0) continue;
            ByteBuffer buffer = encoder.getOutputBuffer(index);
            if (buffer != null && bufferInfo.size > 0 && muxerStarted
                    && (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                buffer.position(bufferInfo.offset);
                buffer.limit(bufferInfo.offset + bufferInfo.size);
                muxer.writeSampleData(trackIndex, buffer, bufferInfo);
            }
            encoder.releaseOutputBuffer(index, false);
            if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
        }
    }

    //======================================================================================
    // 帧循环
    //======================================================================================

    @Override
    public void onFrameAvailable(SurfaceTexture texture) {
        if (released) return;
        if (!framePending.compareAndSet(false, true)) return;
        handler.post(drawTask);
    }

    private final Runnable drawTask = new Runnable() {
        @Override
        public void run() {
            if (released || cameraTexture == null) {
                framePending.set(false);
                return;
            }
            try {
                cameraTexture.updateTexImage();
                cameraTexture.getTransformMatrix(texMatrix);
            } catch (Throwable error) {
                framePending.set(false);
                return;
            }
            framePending.set(false);
            frameCount++;
            long timestamp = cameraTexture.getTimestamp();
            if (frameCount == 1) {
                Log.i(TAG, "gl frame first " + width + "x" + height);
            }
            try {
                if (screenEgl != EGL14.EGL_NO_SURFACE) {
                    drawFrame(screenEgl, screenW, screenH);
                    EGL14.eglSwapBuffers(eglDisplay, screenEgl);
                } else if (pbuffer != EGL14.EGL_NO_SURFACE) {
                    // 屏幕还没就绪时也得让纹理正常消费
                    makeCurrent(pbuffer);
                }
            } catch (Throwable error) {
                Log.w(TAG, "draw screen failed", error);
            }
            if (recording && encoderEgl != EGL14.EGL_NO_SURFACE) {
                try {
                    drawFrame(encoderEgl, width, height);
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEgl, timestamp);
                    EGL14.eglSwapBuffers(eglDisplay, encoderEgl);
                    recordFrames++;
                    drainEncoder(false);
                } catch (Throwable error) {
                    Log.w(TAG, "draw encoder failed", error);
                }
            }
        }
    };

    private void drawFrame(EGLSurface target, int viewW, int viewH) {
        if (!makeCurrent(target)) return;
        GLES20.glViewport(0, 0, viewW, viewH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glUniform1i(uTex, 0);
        GLES20.glUniformMatrix4fv(uTexMat, 1, false, texMatrix, 0);

        quadBuf.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadBuf);
        GLES20.glEnableVertexAttribArray(aPos);
        texBuf.position(0);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuf);
        GLES20.glEnableVertexAttribArray(aTex);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
    }

    private boolean makeCurrent(EGLSurface surface) {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || surface == EGL14.EGL_NO_SURFACE) return false;
        if (EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) == surface) return true;
        return EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext);
    }

    //======================================================================================
    // 初始化 / 释放
    //======================================================================================

    private void initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("no egl display");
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
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, count, 0) || count[0] <= 0) {
            throw new IllegalStateException("no egl config");
        }
        eglConfig = configs[0];
        int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("no egl context");

        int[] pbAttribs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
        pbuffer = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs, 0);
        if (!makeCurrent(pbuffer)) throw new IllegalStateException("makeCurrent pbuffer failed");

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        oesTexture = textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        program = buildProgram();
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTexMat = GLES20.glGetUniformLocation(program, "uTexMat");
        uTex = GLES20.glGetUniformLocation(program, "uTex");

        quadBuf = floats(QUAD);
        texBuf = floats(TEX);

        cameraTexture = new SurfaceTexture(oesTexture);
        cameraTexture.setDefaultBufferSize(width, height);
        cameraTexture.setOnFrameAvailableListener(this, handler);
        cameraSurface = new Surface(cameraTexture);
        Log.i(TAG, "gl pipe ready " + width + "x" + height);
    }

    private static FloatBuffer floats(float[] data) {
        FloatBuffer buffer = ByteBuffer.allocateDirect(data.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        buffer.put(data).position(0);
        return buffer;
    }

    private static int buildProgram() {
        int vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX);
        int fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new IllegalStateException("link failed: " + log);
        }
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        return program;
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("compile failed: " + log);
        }
        return shader;
    }

    public void release() {
        released = true;
        handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    finishEncoder(false);
                } catch (Throwable ignored) {
                    // 退出时尽力而为
                }
                detachScreen();
                if (cameraSurface != null) {
                    try {
                        cameraSurface.release();
                    } catch (Throwable ignored) {
                        // 已经释放
                    }
                    cameraSurface = null;
                }
                if (cameraTexture != null) {
                    try {
                        cameraTexture.setOnFrameAvailableListener(null);
                        cameraTexture.release();
                    } catch (Throwable ignored) {
                        // 已经释放
                    }
                    cameraTexture = null;
                }
                if (oesTexture != 0) {
                    try {
                        GLES20.glDeleteTextures(1, new int[]{oesTexture}, 0);
                    } catch (Throwable ignored) {
                        // 已经没了
                    }
                    oesTexture = 0;
                }
                if (program != 0) {
                    try {
                        GLES20.glDeleteProgram(program);
                    } catch (Throwable ignored) {
                        // 已经没了
                    }
                    program = 0;
                }
                if (pbuffer != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, pbuffer);
                    pbuffer = EGL14.EGL_NO_SURFACE;
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    EGL14.eglDestroyContext(eglDisplay, eglContext);
                    eglContext = EGL14.EGL_NO_CONTEXT;
                }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglTerminate(eglDisplay);
                    eglDisplay = EGL14.EGL_NO_DISPLAY;
                }
                thread.quitSafely();
            }
        });
    }

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
}