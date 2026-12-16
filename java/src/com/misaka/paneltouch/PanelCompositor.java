package com.misaka.paneltouch;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.concurrent.CountDownLatch;

/**
 * Captures a panel's VirtualDisplay into a GL texture (SurfaceTexture) and
 * publishes each frame into a shared-memory file owned by xrshell's payload.
 *
 * The payload then renders the panel as a depth-tested 3D quad inside the
 * engine's own projection layer (where the system hand model is rendered),
 * so the real system hand model is naturally visible in front of the panel
 * and hidden when it passes behind it.
 */
final class PanelCompositor {
    private static final String TAG = "PTComp";
    private static final int HEADER = 64;
    private static final int MAGIC = 0x50544652; // 'PTFR'
    private static final float[] QUAD = {
            // x, y, u, v
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f,
    };

    final int panelId;
    final int width;
    final int height;
    private final PanelTouch.PanelService svc;
    private final File frameFile;

    private Thread thread;
    private volatile boolean running;
    private volatile Surface inputSurface;
    private final CountDownLatch readyLatch = new CountDownLatch(1);
    private final Object lock = new Object();
    private boolean frameAvail;

    private SurfaceTexture surfaceTexture;
    private EGLDisplay eglDpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglCtx = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurf = EGL14.EGL_NO_SURFACE;
    private EGLConfig eglCfg;

    private int prog, aPos, aTex, uTex, uST;
    private int texId;
    private int fbo, fboTex;
    private int texW, texH;
    private FloatBuffer quadBuf;
    private final float[] stMatrix = new float[16];
    private ByteBuffer pixelBuf;
    private MappedByteBuffer frameMap;
    private int seq;

    PanelCompositor(int panelId, int width, int height, Surface unusedOutput,
                    PanelTouch.PanelService svc) {
        this.panelId = panelId;
        this.width = width;
        this.height = height;
        this.svc = svc;
        this.texW = width;
        this.texH = height;
        this.frameFile = new File(PanelTouch.StateFile.DIR + "/pt_frame_" + panelId + ".bin");
    }

    void setWorldWidth(float w) {
        // panel world size is read from the shared state; nothing to do here
    }

    Surface start() {
        thread = new Thread(new Runnable() {
            @Override public void run() { runLoop(); }
        }, "PTComp-" + panelId);
        thread.start();
        try {
            readyLatch.await();
        } catch (InterruptedException ignored) {
        }
        return inputSurface;
    }

    void stop() {
        running = false;
        synchronized (lock) { lock.notifyAll(); }
        try {
            if (thread != null) thread.join(1500);
        } catch (InterruptedException ignored) {
        }
        try { frameFile.delete(); } catch (Throwable ignored) { }
    }

    private void signalReady() {
        readyLatch.countDown();
    }

    private void onFrameAvailable() {
        synchronized (lock) {
            frameAvail = true;
            lock.notifyAll();
        }
    }

    private void runLoop() {
        running = true;
        try {
            initEglAndGl();
            if (eglDpy == EGL14.EGL_NO_DISPLAY || eglCtx == EGL14.EGL_NO_CONTEXT) {
                Log.e(TAG, "EGL init failed, panel " + panelId);
                signalReady();
                return;
            }
            signalReady();
            int frames = 0;
            while (running) {
                boolean newFrame = false;
                synchronized (lock) {
                    if (!frameAvail) {
                        try { lock.wait(16); } catch (InterruptedException ignored) { }
                    }
                    if (frameAvail) {
                        frameAvail = false;
                        newFrame = true;
                    }
                }
                if (!newFrame) continue;
                try {
                    surfaceTexture.updateTexImage();
                    surfaceTexture.getTransformMatrix(stMatrix);
                } catch (Throwable t) {
                    Log.w(TAG, "updateTexImage failed", t);
                    continue;
                }
                try {
                    renderAndPublish();
                    frames++;
                    if (frames == 1 || frames % 600 == 0) {
                        Log.i(TAG, "frame " + frames + " panel=" + panelId);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "render frame failed panel=" + panelId, t);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "compositor loop failed panel=" + panelId, t);
            signalReady();
        } finally {
            releaseGl();
        }
    }

    private void initEglAndGl() {
        eglDpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(eglDpy, ver, 0, ver, 1)) {
            Log.e(TAG, "eglInitialize failed");
            eglDpy = EGL14.EGL_NO_DISPLAY;
            return;
        }
        int[] cfgAttrs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
        };
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(eglDpy, cfgAttrs, 0, cfgs, 0, 1, num, 0) || num[0] <= 0) {
            Log.e(TAG, "eglChooseConfig failed");
            return;
        }
        eglCfg = cfgs[0];
        int[] ctxAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglCtx = EGL14.eglCreateContext(eglDpy, eglCfg, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0);
        int[] pbAttrs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
        eglSurf = EGL14.eglCreatePbufferSurface(eglDpy, eglCfg, pbAttrs, 0);
        if (eglCtx == EGL14.EGL_NO_CONTEXT || eglSurf == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreateContext/Pbuffer failed ctx=" + eglCtx + " surf=" + eglSurf);
            return;
        }
        if (!EGL14.eglMakeCurrent(eglDpy, eglSurf, eglSurf, eglCtx)) {
            Log.e(TAG, "eglMakeCurrent failed");
            return;
        }

        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        texId = t[0];
        surfaceTexture = new SurfaceTexture(texId);
        surfaceTexture.setDefaultBufferSize(width, height);
        surfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override public void onFrameAvailable(SurfaceTexture st) {
                PanelCompositor.this.onFrameAvailable();
            }
        });
        inputSurface = new Surface(surfaceTexture);

        prog = buildProgram();
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        aTex = GLES20.glGetAttribLocation(prog, "aTex");
        uTex = GLES20.glGetUniformLocation(prog, "uTex");
        uST = GLES20.glGetUniformLocation(prog, "uST");

        // offscreen FBO
        GLES20.glGenTextures(1, t, 0);
        fboTex = t[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        int[] fb = new int[1];
        GLES20.glGenFramebuffers(1, fb, 0);
        fbo = fb[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, fboTex, 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "FBO incomplete: 0x" + Integer.toHexString(status));
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

        pixelBuf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
        try {
            RandomAccessFile f = new RandomAccessFile(frameFile, "rw");
            f.setLength(HEADER + (long) width * height * 4);
            frameMap = f.getChannel().map(FileChannel.MapMode.READ_WRITE, 0,
                    HEADER + (long) width * height * 4);
            frameMap.order(ByteOrder.LITTLE_ENDIAN);
            frameMap.putInt(0, MAGIC);
            frameMap.putInt(4, 1);
            frameMap.putInt(8, width);
            frameMap.putInt(12, height);
            frameMap.putInt(16, 0);
            frameMap.putInt(20, width * 4);
            frameMap.putInt(24, 0);
            f.close();
        } catch (Throwable t2) {
            Log.e(TAG, "frame file mmap failed", t2);
            frameMap = null;
        }

        quadBuf = ByteBuffer.allocateDirect(QUAD.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        quadBuf.put(QUAD);
        quadBuf.position(0);
        Log.i(TAG, "EGL ready panel=" + panelId + " " + width + "x" + height
                + " frameFile=" + frameFile.getAbsolutePath());
    }

    private static int compile(int type, String src) {
        int sh = GLES20.glCreateShader(type);
        GLES20.glShaderSource(sh, src);
        GLES20.glCompileShader(sh);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "shader compile: " + GLES20.glGetShaderInfoLog(sh));
            GLES20.glDeleteShader(sh);
            return 0;
        }
        return sh;
    }

    private static int buildProgram() {
        String vs = "attribute vec4 aPos; attribute vec4 aTex;" +
                "uniform mat4 uST; varying vec2 vTex;" +
                "void main(){ gl_Position=aPos;" +
                " vTex=(uST*vec4(aTex.xy,0.0,1.0)).xy;" +
                "}";
        String fs = "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;" +
                "uniform samplerExternalOES uTex; varying vec2 vTex;" +
                "void main(){ gl_FragColor=vec4(texture2D(uTex, vTex).rgb, 1.0); }";
        int v = compile(GLES20.GL_VERTEX_SHADER, vs);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "program link: " + GLES20.glGetProgramInfoLog(p));
        }
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }

    private void renderAndPublish() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(uTex, 0);
        GLES20.glUniformMatrix4fv(uST, 1, false, stMatrix, 0);
        quadBuf.position(0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quadBuf);
        GLES20.glEnableVertexAttribArray(aTex);
        quadBuf.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quadBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
        GLES20.glUseProgram(0);

        pixelBuf.clear();
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4);
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, pixelBuf);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

        if (frameMap != null) {
            int s = ++seq;
            frameMap.putInt(16, (s << 1) | 1); // odd: writing
            pixelBuf.position(0);
            pixelBuf.limit(width * height * 4);
            frameMap.position(HEADER);
            frameMap.put(pixelBuf);
            frameMap.putInt(16, (s << 1) & ~1); // even: stable
            frameMap.putInt(28, s);
        }
    }

    private void releaseGl() {
        try {
            if (surfaceTexture != null) surfaceTexture.release();
            if (inputSurface != null) inputSurface.release();
        } catch (Throwable ignored) { }
        surfaceTexture = null;
        inputSurface = null;
        try {
            if (eglDpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDpy, eglSurf);
                if (eglCtx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDpy, eglCtx);
                EGL14.eglTerminate(eglDpy);
            }
        } catch (Throwable ignored) { }
        eglSurf = EGL14.EGL_NO_SURFACE;
        eglCtx = EGL14.EGL_NO_CONTEXT;
        eglDpy = EGL14.EGL_NO_DISPLAY;
    }
}
