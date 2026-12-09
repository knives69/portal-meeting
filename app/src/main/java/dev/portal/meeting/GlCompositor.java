package dev.portal.meeting;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenGL ES 2.0 GPU compositor for PortalCam v2.2.
 *
 * Pipeline per camera frame:
 *  1. OES camera SurfaceTexture -> frameFbo (1280x720) using SurfaceTexture transform matrix.
 *  2. frameFbo -> segFbo (256x144, Y-flipped for Bitmap) -> SegmenterEngine (async MediaPipe CPU).
 *  3. If bgMode == "blur": frameFbo -> blurFboA -> blurFboB (320x180 separable 9-tap Gaussian).
 *  4. frameFbo + uMask + (bgTex | blurFboB) -> compFbo (1280x720) with 3x3 colour-guided
 *     joint bilateral edge filter (ported from sgranman/portalsnap).
 *  5. Zero-copy GPU blit from compFbo -> previewSurface (TextureView) & encoderSurface (H264).
 *  6. Optional async glReadPixels -> JPEG only when HTTP /video or /shot.jpg has demand.
 */
public class GlCompositor {
    private static final String TAG = "GlCompositor";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final int SEG_W = 256;
    private static final int SEG_H = 144;
    private static final int BLUR_W = 320;
    private static final int BLUR_H = 180;
    private static final int DYN_W = 640;
    private static final int DYN_H = 360;
    private static final int JPEG_W = 640;
    private static final int JPEG_H = 360;
    private static final long JPEG_MIN_INTERVAL_MS = 66L; // ~15 fps cap for MJPEG
    private static final int MAX_BG_CACHE = 2;

    public interface DemandCheck {
        boolean hasJpegDemand();
        int getJpegQuality();
        void onJpegFrame(byte[] jpeg);
    }

    private final Context appContext;
    private final int frameW;
    private final int frameH;
    private final DemandCheck demandCheck;

    private final HandlerThread glThread;
    private final Handler glHandler;
    private final SegmenterEngine segmenter;
    private final ExecutorService jpegExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean jpegBusy = new AtomicBoolean(false);

    private volatile boolean released = false;
    private volatile String bgMode = "off";

    // EGL state (owned by glThread)
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLConfig eglConfig;
    private EGLSurface pbufferSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface previewEglSurface = EGL14.EGL_NO_SURFACE;
    private Surface previewSurfaceRef;
    private int previewW = 0;
    private int previewH = 0;
    private EGLSurface encoderEglSurface = EGL14.EGL_NO_SURFACE;
    private Surface encoderSurfaceRef;

    // Camera input
    private int oesTex = 0;
    private SurfaceTexture cameraSt;
    private Surface cameraSurface;
    private final float[] texM = new float[16];

    // GL programs & quad
    private FloatBuffer quadBuf;
    private int progOes = 0;
    private int progTex = 0;
    private int progSeg = 0;
    private int progBlur = 0;
    private int progDyn = 0;
    private int progComp = 0;

    // FBOs
    private int frameFbo = 0, frameTex = 0;
    private int segFbo = 0, segTex = 0;
    private int blurFboA = 0, blurTexA = 0;
    private int blurFboB = 0, blurTexB = 0;
    private int dynFbo = 0, dynTex = 0;
    private int compFbo = 0, compTex = 0;
    private int jpegFbo = 0, jpegTex = 0;
    private final long startTimeMs = SystemClock.elapsedRealtime();

    // Mask & synchronized ROI state
    private int maskTex = 0;
    private int maskW = 0;
    private int maskH = 0;
    private final Object maskLock = new Object();
    private byte[] pendingMaskBytes;
    private int pendingMaskW = 0;
    private int pendingMaskH = 0;
    private final float[] pendingMaskRoi = new float[]{0f, 0f, 1f, 1f};
    private final float[] nextSegRoi = new float[]{0f, 0f, 1f, 1f};
    private final float[] activeMaskRoi = new float[]{0f, 0f, 1f, 1f};
    private boolean maskDirty = false;
    private ByteBuffer maskUploadBuf;

    // Background image LRU cache (on glThread, capped at MAX_BG_CACHE to bound VRAM)
    private final Map<String, Integer> bgTextures = new LinkedHashMap<>(4, 0.75f, true);
    private int activeBgTex = 0;
    private String loadedBgMode = "";
    private long lastJpegCaptureMs = 0L;

    // Reusable readback buffers
    private ByteBuffer segReadBuf;
    private Bitmap segBitmap;
    private ByteBuffer jpegReadBuf;
    private Bitmap jpegBitmap;
    private ByteArrayOutputStream jpegOutStream;

    // Live FPS telemetry
    private int fpsCounter = 0;
    private long fpsWindowStart = 0L;
    private volatile int renderFps = 0;

    public GlCompositor(Context context, int width, int height, DemandCheck demandCheck) {
        this.appContext = context.getApplicationContext();
        this.frameW = width;
        this.frameH = height;
        this.demandCheck = demandCheck;
        this.segmenter = new SegmenterEngine(this.appContext);

        this.glThread = new HandlerThread("gl-render");
        this.glThread.start();
        this.glHandler = new Handler(this.glThread.getLooper());

        CountDownLatch initLatch = new CountDownLatch(1);
        glHandler.post(() -> {
            try {
                initGl();
            } catch (Throwable t) {
                Log.e(TAG, "initGl failed", t);
            } finally {
                initLatch.countDown();
            }
        });
        try {
            initLatch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {}
    }

    public Surface getCameraInputSurface() {
        return cameraSurface;
    }

    public int getRenderFps() {
        return renderFps;
    }

    public int getSegFps() {
        return segmenter.getSegFps();
    }

    public void setBgMode(String mode) {
        String m = mode != null ? mode : "off";
        this.bgMode = m;
        if ("off".equals(m)) {
            synchronized (maskLock) {
                nextSegRoi[0] = 0f; nextSegRoi[1] = 0f; nextSegRoi[2] = 1f; nextSegRoi[3] = 1f;
            }
        }
    }

    public void setPreviewSurface(final Surface surface, final int width, final int height) {
        if (released) return;
        if (surface == null) {
            // Synchronous release so TextureView never destroys ANativeWindow while EGL holds it
            CountDownLatch latch = new CountDownLatch(1);
            glHandler.post(() -> {
                releasePreviewEgl();
                latch.countDown();
            });
            try {
                latch.await(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {}
            return;
        }
        glHandler.post(() -> {
            if (released) return;
            if (previewSurfaceRef == surface && previewEglSurface != EGL14.EGL_NO_SURFACE) {
                previewW = width;
                previewH = height;
                return;
            }
            releasePreviewEgl();
            try {
                if (surface.isValid()) {
                    int[] attr = { EGL14.EGL_NONE };
                    previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attr, 0);
                    previewSurfaceRef = surface;
                    previewW = width > 0 ? width : frameW;
                    previewH = height > 0 ? height : frameH;
                }
            } catch (Throwable t) {
                Log.w(TAG, "create preview EGLSurface failed: " + t.getMessage());
                previewEglSurface = EGL14.EGL_NO_SURFACE;
                previewSurfaceRef = null;
            }
        });
    }

    /**
     * Destroys the preview EGLSurface on the GL thread first, then releases the Android Surface
     * and optional SurfaceTexture safely without blocking the UI thread or racing eglSwapBuffers.
     */
    public void detachPreviewAsync(final Surface surfaceToRelease, final SurfaceTexture stToRelease) {
        if (released) {
            if (surfaceToRelease != null) { try { surfaceToRelease.release(); } catch (Throwable ignored) {} }
            if (stToRelease != null) { try { stToRelease.release(); } catch (Throwable ignored) {} }
            return;
        }
        boolean posted = glHandler.post(() -> {
            if (surfaceToRelease == null || previewSurfaceRef == surfaceToRelease) {
                releasePreviewEgl();
            }
            if (surfaceToRelease != null) {
                try { surfaceToRelease.release(); } catch (Throwable ignored) {}
            }
            if (stToRelease != null) {
                try { stToRelease.release(); } catch (Throwable ignored) {}
            }
        });
        if (!posted) {
            if (surfaceToRelease != null) { try { surfaceToRelease.release(); } catch (Throwable ignored) {} }
            if (stToRelease != null) { try { stToRelease.release(); } catch (Throwable ignored) {} }
        }
    }

    public void setEncoderSurface(final Surface surface) {
        if (released) return;
        glHandler.post(() -> {
            if (released) return;
            if (encoderSurfaceRef == surface && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                return;
            }
            releaseEncoderEgl();
            if (surface != null && surface.isValid()) {
                try {
                    int[] attr = { EGL14.EGL_NONE };
                    encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attr, 0);
                    encoderSurfaceRef = surface;
                } catch (Throwable t) {
                    Log.w(TAG, "create encoder EGLSurface failed: " + t.getMessage());
                    encoderEglSurface = EGL14.EGL_NO_SURFACE;
                    encoderSurfaceRef = null;
                }
            }
        });
    }

    public void release() {
        if (released) return;
        released = true;
        renderFps = 0;
        segmenter.close();

        CountDownLatch latch = new CountDownLatch(1);
        glHandler.post(() -> {
            try {
                releaseGl();
            } finally {
                glThread.quitSafely();
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {}
        jpegExecutor.shutdownNow();
    }

    // ---- GL initialization & teardown ----

    private void initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1);

        int[] cfgAttr = {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] num = new int[1];
        EGL14.eglChooseConfig(eglDisplay, cfgAttr, 0, cfgs, 0, 1, num, 0);
        eglConfig = cfgs[0];

        int[] ctxAttr = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttr, 0);

        int[] pbAttr = { EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE };
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttr, 0);
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext);

        // Fullscreen quad: x, y, u, v
        float[] quad = {
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
        };
        quadBuf = ByteBuffer.allocateDirect(quad.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quadBuf.put(quad).position(0);

        progOes = createProgram(VERT_SIMPLE, FRAG_OES);
        progTex = createProgram(VERT_SIMPLE, FRAG_TEX);
        progSeg = createProgram(VERT_SIMPLE, FRAG_SEG);
        progBlur = createProgram(VERT_SIMPLE, FRAG_BLUR);
        progDyn = createProgram(VERT_SIMPLE, FRAG_DYN);
        progComp = createProgram(VERT_SIMPLE, FRAG_COMP);

        int[] fboOut = new int[2];
        createFbo(frameW, frameH, fboOut); frameFbo = fboOut[0]; frameTex = fboOut[1];
        createFbo(SEG_W, SEG_H, fboOut); segFbo = fboOut[0]; segTex = fboOut[1];
        createFbo(BLUR_W, BLUR_H, fboOut); blurFboA = fboOut[0]; blurTexA = fboOut[1];
        createFbo(BLUR_W, BLUR_H, fboOut); blurFboB = fboOut[0]; blurTexB = fboOut[1];
        createFbo(DYN_W, DYN_H, fboOut); dynFbo = fboOut[0]; dynTex = fboOut[1];
        createFbo(frameW, frameH, fboOut); compFbo = fboOut[0]; compTex = fboOut[1];
        createFbo(JPEG_W, JPEG_H, fboOut); jpegFbo = fboOut[0]; jpegTex = fboOut[1];

        maskTex = genTexture2D();
        segReadBuf = ByteBuffer.allocateDirect(SEG_W * SEG_H * 4).order(ByteOrder.nativeOrder());
        segBitmap = Bitmap.createBitmap(SEG_W, SEG_H, Bitmap.Config.ARGB_8888);

        int[] oes = new int[1];
        GLES20.glGenTextures(1, oes, 0);
        oesTex = oes[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        cameraSt = new SurfaceTexture(oesTex);
        cameraSt.setDefaultBufferSize(frameW, frameH);
        cameraSt.setOnFrameAvailableListener(st -> onCameraFrame(), glHandler);
        cameraSurface = new Surface(cameraSt);

        Matrix.setIdentityM(texM, 0);
        Log.i(TAG, "GlCompositor initialized " + frameW + "x" + frameH);
    }

    private void releaseGl() {
        releasePreviewEgl();
        releaseEncoderEgl();
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && pbufferSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext);
        }
        if (cameraSurface != null) { try { cameraSurface.release(); } catch (Throwable ignored) {} cameraSurface = null; }
        if (cameraSt != null) { try { cameraSt.release(); } catch (Throwable ignored) {} cameraSt = null; }

        for (Integer t : bgTextures.values()) {
            deleteTex(t);
        }
        bgTextures.clear();
        deleteTex(oesTex);
        deleteTex(maskTex);
        deleteFbo(frameFbo, frameTex);
        deleteFbo(segFbo, segTex);
        deleteFbo(blurFboA, blurTexA);
        deleteFbo(blurFboB, blurTexB);
        deleteFbo(dynFbo, dynTex);
        deleteFbo(compFbo, compTex);
        deleteFbo(jpegFbo, jpegTex);

        if (segBitmap != null) { segBitmap.recycle(); segBitmap = null; }
        if (jpegBitmap != null) { jpegBitmap.recycle(); jpegBitmap = null; }

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbufferSurface);
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglTerminate(eglDisplay);
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        pbufferSurface = EGL14.EGL_NO_SURFACE;
    }

    private void releasePreviewEgl() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext);
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface);
        }
        previewEglSurface = EGL14.EGL_NO_SURFACE;
        previewSurfaceRef = null;
    }

    private void releaseEncoderEgl() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext);
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface);
        }
        encoderEglSurface = EGL14.EGL_NO_SURFACE;
        encoderSurfaceRef = null;
    }

    // ---- Per-frame rendering ----

    private void onCameraFrame() {
        if (released || cameraSt == null) return;
        try {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext);
            cameraSt.updateTexImage();
            cameraSt.getTransformMatrix(texM);
        } catch (Throwable t) {
            Log.w(TAG, "updateTexImage failed: " + t.getMessage());
            return;
        }

        long frameTsNs = cameraSt.getTimestamp();
        String mode = bgMode;

        // 1. Camera OES -> frameFbo (upright GL bottom-up)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, frameFbo);
        GLES20.glViewport(0, 0, frameW, frameH);
        GLES20.glUseProgram(progOes);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progOes, "uTexM"), 1, false, texM, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progOes, "uTex"), 0);
        drawQuad(progOes);

        // 2. Submit downscaled ROI-cropped upright frame to MediaPipe Segmenter if idle
        if (!"off".equals(mode) && segmenter.isIdle()) {
            final float rx, ry, rw, rh;
            synchronized (maskLock) {
                rx = nextSegRoi[0];
                ry = nextSegRoi[1];
                rw = nextSegRoi[2];
                rh = nextSegRoi[3];
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, segFbo);
            GLES20.glViewport(0, 0, SEG_W, SEG_H);
            GLES20.glUseProgram(progSeg);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, frameTex);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progSeg, "uTex"), 0);
            GLES20.glUniform4f(GLES20.glGetUniformLocation(progSeg, "uRoi"), rx, ry, rw, rh);
            drawQuad(progSeg);

            segReadBuf.rewind();
            GLES20.glReadPixels(0, 0, SEG_W, SEG_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, segReadBuf);
            segReadBuf.rewind();
            if (segBitmap == null || segBitmap.isRecycled()) {
                segBitmap = Bitmap.createBitmap(SEG_W, SEG_H, Bitmap.Config.ARGB_8888);
            }
            segBitmap.copyPixelsFromBuffer(segReadBuf);

            long tsMs = SystemClock.elapsedRealtime();
            segmenter.submitFrame(segBitmap, tsMs, rx, ry, rw, rh,
                    (alphaBytes, w, h, mrx, mry, mrw, mrh, nrx, nry, nrw, nrh) -> {
                        synchronized (maskLock) {
                            if (pendingMaskBytes == null || pendingMaskBytes.length != alphaBytes.length) {
                                pendingMaskBytes = new byte[alphaBytes.length];
                            }
                            System.arraycopy(alphaBytes, 0, pendingMaskBytes, 0, alphaBytes.length);
                            pendingMaskW = w;
                            pendingMaskH = h;
                            pendingMaskRoi[0] = mrx;
                            pendingMaskRoi[1] = mry;
                            pendingMaskRoi[2] = mrw;
                            pendingMaskRoi[3] = mrh;
                            nextSegRoi[0] = nrx;
                            nextSegRoi[1] = nry;
                            nextSegRoi[2] = nrw;
                            nextSegRoi[3] = nrh;
                            maskDirty = true;
                        }
                    });
        }

        // 3. Upload latest mask if updated
        uploadMaskIfDirty();

        // 4. Composite frame -> compFbo (or direct blit if bg=off / mask not ready yet)
        int outTex = frameTex;
        if (!"off".equals(mode) && maskW > 0 && maskH > 0) {
            boolean isBlur = "blur".equals(mode);
            boolean isDyn = CamConfig.isDynamicBg(mode);
            int bgTexId = 0;
            if (isBlur) {
                renderBlur();
                bgTexId = blurTexB;
            } else if (isDyn) {
                renderDynamicBg(dynIndex(mode));
                bgTexId = dynTex;
            } else {
                ensureBgTexture(mode);
                bgTexId = activeBgTex;
            }

            if (bgTexId != 0) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, compFbo);
                GLES20.glViewport(0, 0, frameW, frameH);
                GLES20.glUseProgram(progComp);

                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, frameTex);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(progComp, "uTexture"), 0);

                GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(progComp, "uMask"), 1);

                GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexId);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(progComp, "uBg"), 2);

                // Refined joint bilateral parameters: 1.5 mask texel tap, cutLo=0.34, cutHi=0.62, colour=65, centre=2
                GLES20.glUniform2f(GLES20.glGetUniformLocation(progComp, "uTexel"), 1.5f / maskW, 1.5f / maskH);
                GLES20.glUniform4f(GLES20.glGetUniformLocation(progComp, "uCut"), 0.34f, 0.62f, 65.0f, 2.0f);
                GLES20.glUniform4f(GLES20.glGetUniformLocation(progComp, "uMaskRoi"),
                        activeMaskRoi[0], activeMaskRoi[1], activeMaskRoi[2], activeMaskRoi[3]);
                // Blur and dynamic FBOs are GL bottom-up (flip=0); Bitmap-loaded bgTex is top-down (flip=1)
                GLES20.glUniform1f(GLES20.glGetUniformLocation(progComp, "uFlipBg"), (isBlur || isDyn) ? 0.0f : 1.0f);
                drawQuad(progComp);
                outTex = compTex;
            }
        }

        // 5. Blit outTex -> previewSurface (TextureView)
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && previewSurfaceRef != null && previewSurfaceRef.isValid()) {
            if (EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                int[] vw = new int[1], vh = new int[1];
                EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_WIDTH, vw, 0);
                EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_HEIGHT, vh, 0);
                int dstW = vw[0] > 0 ? vw[0] : frameW;
                int dstH = vh[0] > 0 ? vh[0] : frameH;
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                GLES20.glViewport(0, 0, dstW, dstH);
                blitTex(outTex, 0.0f);
                EGL14.eglSwapBuffers(eglDisplay, previewEglSurface);
            }
        }

        // 6. Blit outTex -> encoderSurface (MediaCodec H.264)
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && encoderSurfaceRef != null && encoderSurfaceRef.isValid()) {
            if (EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                GLES20.glViewport(0, 0, frameW, frameH);
                blitTex(outTex, 0.0f);
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, frameTsNs);
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface);
            }
        }

        // Restore pbuffer current
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext);

        // 7. Optional HTTP JPEG readback (640x360 @ max 15 fps, only when /video or /shot.jpg has active demand)
        long nowMs = SystemClock.elapsedRealtime();
        if (demandCheck != null && demandCheck.hasJpegDemand()
                && (nowMs - lastJpegCaptureMs) >= JPEG_MIN_INTERVAL_MS
                && jpegBusy.compareAndSet(false, true)) {
            lastJpegCaptureMs = nowMs;
            try {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, jpegFbo);
                GLES20.glViewport(0, 0, JPEG_W, JPEG_H);
                blitTex(outTex, 1.0f); // flip Y so glReadPixels matches Bitmap top-down
                if (jpegReadBuf == null || jpegReadBuf.capacity() != JPEG_W * JPEG_H * 4) {
                    jpegReadBuf = ByteBuffer.allocateDirect(JPEG_W * JPEG_H * 4).order(ByteOrder.nativeOrder());
                }
                if (jpegBitmap == null || jpegBitmap.getWidth() != JPEG_W || jpegBitmap.getHeight() != JPEG_H) {
                    if (jpegBitmap != null) jpegBitmap.recycle();
                    jpegBitmap = Bitmap.createBitmap(JPEG_W, JPEG_H, Bitmap.Config.ARGB_8888);
                }
                jpegReadBuf.rewind();
                GLES20.glReadPixels(0, 0, JPEG_W, JPEG_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, jpegReadBuf);
                jpegReadBuf.rewind();
                jpegBitmap.copyPixelsFromBuffer(jpegReadBuf);
                final int q = demandCheck.getJpegQuality();
                jpegExecutor.execute(() -> {
                    try {
                        if (jpegOutStream == null) jpegOutStream = new ByteArrayOutputStream(96 * 1024);
                        jpegOutStream.reset();
                        jpegBitmap.compress(Bitmap.CompressFormat.JPEG, q, jpegOutStream);
                        demandCheck.onJpegFrame(jpegOutStream.toByteArray());
                    } catch (Throwable ignored) {
                    } finally {
                        jpegBusy.set(false);
                    }
                });
            } catch (Throwable t) {
                jpegBusy.set(false);
            }
        }

        updateRenderFps();
    }

    private void renderBlur() {
        // Horizontal pass: frameTex -> blurFboA
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFboA);
        GLES20.glViewport(0, 0, BLUR_W, BLUR_H);
        GLES20.glUseProgram(progBlur);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, frameTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progBlur, "uTex"), 0);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlur, "uDir"), 2.2f / BLUR_W, 0.0f);
        drawQuad(progBlur);

        // Vertical pass: blurTexA -> blurFboB
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFboB);
        GLES20.glViewport(0, 0, BLUR_W, BLUR_H);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blurTexA);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlur, "uDir"), 0.0f, 2.2f / BLUR_H);
        drawQuad(progBlur);
    }

    private static int dynIndex(String mode) {
        if ("dyn_01".equals(mode)) return 0;
        if ("dyn_02".equals(mode)) return 1;
        if ("dyn_03".equals(mode)) return 2;
        return 3;
    }

    private void renderDynamicBg(int idx) {
        float t = ((SystemClock.elapsedRealtime() - startTimeMs) % 600000L) * 0.001f;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dynFbo);
        GLES20.glViewport(0, 0, DYN_W, DYN_H);
        GLES20.glUseProgram(progDyn);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progDyn, "uTime"), t);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progDyn, "uMode"), (float) idx);
        drawQuad(progDyn);
    }

    private void uploadMaskIfDirty() {
        byte[] bytes = null;
        int w = 0, h = 0;
        synchronized (maskLock) {
            if (!maskDirty || pendingMaskBytes == null) return;
            w = pendingMaskW;
            h = pendingMaskH;
            bytes = pendingMaskBytes;
            activeMaskRoi[0] = pendingMaskRoi[0];
            activeMaskRoi[1] = pendingMaskRoi[1];
            activeMaskRoi[2] = pendingMaskRoi[2];
            activeMaskRoi[3] = pendingMaskRoi[3];
            maskDirty = false;
            if (maskUploadBuf == null || maskUploadBuf.capacity() != bytes.length) {
                maskUploadBuf = ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder());
            }
            maskUploadBuf.rewind();
            maskUploadBuf.put(bytes);
            maskUploadBuf.rewind();
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_ALPHA, w, h, 0,
                GLES20.GL_ALPHA, GLES20.GL_UNSIGNED_BYTE, maskUploadBuf);
        maskW = w;
        maskH = h;
    }

    private void ensureBgTexture(String mode) {
        if (mode.equals(loadedBgMode) && activeBgTex != 0) return;
        Integer cached = bgTextures.get(mode);
        if (cached != null) {
            activeBgTex = cached;
            loadedBgMode = mode;
            return;
        }
        String assetName = "backgrounds/" + mode + ".jpg";
        try (InputStream is = appContext.getAssets().open(assetName)) {
            Bitmap bmp = BitmapFactory.decodeStream(is);
            if (bmp != null) {
                int tex = genTexture2D();
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
                bmp.recycle();
                while (bgTextures.size() >= MAX_BG_CACHE) {
                    Iterator<Map.Entry<String, Integer>> it = bgTextures.entrySet().iterator();
                    if (!it.hasNext()) break;
                    Map.Entry<String, Integer> oldest = it.next();
                    deleteTex(oldest.getValue());
                    it.remove();
                }
                bgTextures.put(mode, tex);
                activeBgTex = tex;
                loadedBgMode = mode;
                Log.i(TAG, "Uploaded GPU bg texture: " + assetName);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to load bg texture " + assetName + ": " + t.getMessage());
        }
    }

    private void blitTex(int texId, float flipY) {
        GLES20.glUseProgram(progTex);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progTex, "uTex"), 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progTex, "uFlipY"), flipY);
        drawQuad(progTex);
    }

    private void drawQuad(int prog) {
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int aUv = GLES20.glGetAttribLocation(prog, "aUv");
        quadBuf.position(0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quadBuf);
        quadBuf.position(2);
        GLES20.glEnableVertexAttribArray(aUv);
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quadBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aUv);
    }

    private void updateRenderFps() {
        fpsCounter++;
        long now = SystemClock.elapsedRealtime();
        if (fpsWindowStart == 0L) {
            fpsWindowStart = now;
        } else if (now - fpsWindowStart >= 1000L) {
            renderFps = fpsCounter;
            fpsCounter = 0;
            fpsWindowStart = now;
        }
    }

    // ---- GL helpers ----

    private static int genTexture2D() {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        return t[0];
    }

    private static void createFbo(int w, int h, int[] out) {
        int tex = genTexture2D();
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        int[] fbo = new int[1];
        GLES20.glGenFramebuffers(1, fbo, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        out[0] = fbo[0];
        out[1] = tex;
    }

    private static void deleteFbo(int fbo, int tex) {
        if (fbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0);
        deleteTex(tex);
    }

    private static void deleteTex(int tex) {
        if (tex != 0) GLES20.glDeleteTextures(1, new int[]{tex}, 0);
    }

    private static int createProgram(String vertSrc, String fragSrc) {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glLinkProgram(p);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        return p;
    }

    private static int compileShader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "Shader compile error: " + GLES20.glGetShaderInfoLog(s));
        }
        return s;
    }

    // ---- Shaders ----

    private static final String VERT_SIMPLE =
            "attribute vec2 aPos;\n" +
            "attribute vec2 aUv;\n" +
            "varying vec2 vUv;\n" +
            "void main() {\n" +
            "  vUv = aUv;\n" +
            "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
            "}\n";

    private static final String FRAG_OES =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vUv;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform mat4 uTexM;\n" +
            "void main() {\n" +
            "  vec2 uv = (uTexM * vec4(vUv, 0.0, 1.0)).xy;\n" +
            "  gl_FragColor = texture2D(uTex, uv);\n" +
            "}\n";

    private static final String FRAG_TEX =
            "precision mediump float;\n" +
            "varying vec2 vUv;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform float uFlipY;\n" +
            "void main() {\n" +
            "  vec2 uv = vec2(vUv.x, uFlipY > 0.5 ? (1.0 - vUv.y) : vUv.y);\n" +
            "  gl_FragColor = texture2D(uTex, uv);\n" +
            "}\n";

    private static final String FRAG_SEG =
            "precision mediump float;\n" +
            "varying vec2 vUv;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform vec4 uRoi;\n" +
            "void main() {\n" +
            "  vec2 uv = vec2(uRoi.x + vUv.x * uRoi.z, 1.0 - (uRoi.y + vUv.y * uRoi.w));\n" +
            "  gl_FragColor = texture2D(uTex, uv);\n" +
            "}\n";

    private static final String FRAG_BLUR =
            "precision mediump float;\n" +
            "varying vec2 vUv;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform vec2 uDir;\n" +
            "void main() {\n" +
            "  vec4 sum = texture2D(uTex, vUv) * 0.227027;\n" +
            "  sum += texture2D(uTex, vUv + uDir * 1.384615) * 0.316216;\n" +
            "  sum += texture2D(uTex, vUv - uDir * 1.384615) * 0.316216;\n" +
            "  sum += texture2D(uTex, vUv + uDir * 3.230769) * 0.070270;\n" +
            "  sum += texture2D(uTex, vUv - uDir * 3.230769) * 0.070270;\n" +
            "  gl_FragColor = sum;\n" +
            "}\n";

    private static final String FRAG_DYN =
            "precision mediump float;\n" +
            "varying vec2 vUv;\n" +
            "uniform float uTime;\n" +
            "uniform float uMode;\n" +
            "float hash(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }\n" +
            "float noise(vec2 p) {\n" +
            "  vec2 i = floor(p), f = fract(p);\n" +
            "  vec2 u = f * f * (3.0 - 2.0 * f);\n" +
            "  return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), u.x),\n" +
            "             mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), u.x), u.y);\n" +
            "}\n" +
            "float fbm(vec2 p) {\n" +
            "  float v = 0.0, a = 0.5;\n" +
            "  for (int i = 0; i < 4; i++) { v += a * noise(p); p *= 2.02; a *= 0.5; }\n" +
            "  return v;\n" +
            "}\n" +
            "vec3 neonGrid(vec2 uv) {\n" +
            "  float horizon = 0.44;\n" +
            "  vec2 p = vec2((uv.x - 0.5) * 1.777, uv.y - horizon);\n" +
            "  vec3 sky = mix(vec3(0.06, 0.03, 0.16), vec3(0.32, 0.07, 0.34), smoothstep(0.55, 0.0, p.y));\n" +
            "  float sunDist = length(p - vec2(0.0, 0.16));\n" +
            "  float sun = smoothstep(0.24, 0.23, sunDist);\n" +
            "  float stripes = step(0.35, fract((p.y - 0.02) * 28.0 - uTime * 0.25)) + step(0.14, p.y);\n" +
            "  vec3 sunCol = mix(vec3(1.0, 0.25, 0.55), vec3(1.0, 0.85, 0.25), clamp((p.y + 0.02) * 3.0, 0.0, 1.0));\n" +
            "  sky += vec3(0.95, 0.25, 0.65) * exp(-sunDist * 5.0) * 0.55;\n" +
            "  sky = mix(sky, sunCol, sun * clamp(stripes, 0.0, 1.0) * step(0.0, p.y));\n" +
            "  if (uv.y >= horizon) return sky;\n" +
            "  float z = max(0.02, horizon - uv.y);\n" +
            "  vec2 g = vec2((uv.x - 0.5) * 1.777 / z, 0.55 / z + uTime * 1.8);\n" +
            "  vec2 f = abs(fract(g) - 0.5);\n" +
            "  float line = 1.0 - smoothstep(0.02, 0.07, min(f.x, f.y));\n" +
            "  float fade = smoothstep(0.0, 0.25, horizon - uv.y);\n" +
            "  vec3 floorCol = vec3(0.03, 0.02, 0.09) + vec3(0.0, 0.88, 1.0) * line * fade * 0.95;\n" +
            "  floorCol += vec3(0.9, 0.2, 0.6) * exp(-z * 12.0) * 0.65;\n" +
            "  return floorCol;\n" +
            "}\n" +
            "vec3 spaceWarp(vec2 uv) {\n" +
            "  vec2 p = vec2((uv.x - 0.5) * 1.777, uv.y - 0.5);\n" +
            "  float neb = fbm(p * 2.2 + vec2(uTime * 0.05, -uTime * 0.03));\n" +
            "  float neb2 = fbm(p * 3.8 - vec2(uTime * 0.04, uTime * 0.06));\n" +
            "  vec3 col = vec3(0.02, 0.03, 0.08);\n" +
            "  col += vec3(0.12, 0.35, 0.78) * smoothstep(0.35, 0.85, neb) * 0.55;\n" +
            "  col += vec3(0.55, 0.18, 0.78) * smoothstep(0.45, 0.90, neb2) * 0.45;\n" +
            "  for (int i = 0; i < 3; i++) {\n" +
            "    float layer = float(i) + 1.0;\n" +
            "    float scale = 12.0 * layer;\n" +
            "    vec2 sp = p * scale + vec2(uTime * 0.22 * layer, uTime * 0.08 * layer);\n" +
            "    vec2 id = floor(sp);\n" +
            "    vec2 gv = fract(sp) - 0.5;\n" +
            "    float rnd = hash(id + layer * 17.3);\n" +
            "    if (rnd > 0.82) {\n" +
            "      vec2 off = vec2(hash(id + 3.1) - 0.5, hash(id + 7.7) - 0.5) * 0.55;\n" +
            "      float d = length(gv - off);\n" +
            "      float tw = 0.65 + 0.35 * sin(uTime * 3.0 + rnd * 40.0);\n" +
            "      col += vec3(0.82, 0.92, 1.0) * smoothstep(0.14, 0.01, d) * tw;\n" +
            "    }\n" +
            "  }\n" +
            "  return col;\n" +
            "}\n" +
            "vec3 bokehStudio(vec2 uv) {\n" +
            "  vec2 p = vec2(uv.x * 1.777, uv.y);\n" +
            "  vec3 col = mix(vec3(0.09, 0.12, 0.18), vec3(0.20, 0.14, 0.12), uv.x * 0.6 + (1.0 - uv.y) * 0.4);\n" +
            "  col += vec3(0.22, 0.15, 0.09) * exp(-length(p - vec2(1.25, 0.65)) * 1.4);\n" +
            "  for (int i = 0; i < 8; i++) {\n" +
            "    float fi = float(i);\n" +
            "    float spd = 0.12 + 0.04 * mod(fi, 3.0);\n" +
            "    vec2 c = vec2(fract(0.13 * fi + uTime * 0.025 * (mod(fi, 2.0) * 2.0 - 1.0)) * 1.777,\n" +
            "                  fract(0.27 * fi + uTime * spd * 0.18));\n" +
            "    float r = 0.09 + 0.05 * mod(fi, 3.0);\n" +
            "    float d = length(p - c);\n" +
            "    float orb = smoothstep(r, r * 0.25, d);\n" +
            "    vec3 tint = mix(vec3(0.95, 0.68, 0.32), vec3(0.45, 0.72, 0.95), mod(fi, 2.0) * 0.6);\n" +
            "    col += tint * orb * 0.16;\n" +
            "  }\n" +
            "  return col;\n" +
            "}\n" +
            "vec3 skyClouds(vec2 uv) {\n" +
            "  vec3 sky = mix(vec3(0.62, 0.82, 0.96), vec3(0.18, 0.46, 0.78), smoothstep(0.05, 0.95, uv.y));\n" +
            "  vec2 p = vec2(uv.x * 1.777, uv.y);\n" +
            "  float sun = exp(-length(p - vec2(1.38, 0.78)) * 2.8);\n" +
            "  sky += vec3(1.0, 0.95, 0.82) * sun * 0.35;\n" +
            "  float c1 = fbm(vec2(p.x * 1.6 - uTime * 0.04, p.y * 2.4));\n" +
            "  float c2 = fbm(vec2(p.x * 2.8 - uTime * 0.07 + 4.1, p.y * 3.2 + 1.7));\n" +
            "  float cloud = smoothstep(0.46, 0.78, c1 * 0.65 + c2 * 0.35);\n" +
            "  vec3 cloudCol = mix(vec3(0.84, 0.90, 0.96), vec3(1.0, 0.99, 0.98), smoothstep(0.45, 0.85, c1));\n" +
            "  return mix(sky, cloudCol, cloud * 0.88);\n" +
            "}\n" +
            "void main() {\n" +
            "  vec3 c;\n" +
            "  if (uMode < 0.5) c = neonGrid(vUv);\n" +
            "  else if (uMode < 1.5) c = spaceWarp(vUv);\n" +
            "  else if (uMode < 2.5) c = bokehStudio(vUv);\n" +
            "  else c = skyClouds(vUv);\n" +
            "  gl_FragColor = vec4(c, 1.0);\n" +
            "}\n";

    // PortalSnap's 3x3 colour-guided joint bilateral mask composite shader with synchronized ROI mapping
    private static final String FRAG_COMP =
            "precision mediump float;\n" +
            "varying vec2 vUv;\n" +
            "uniform sampler2D uTexture;\n" +
            "uniform sampler2D uMask;\n" +
            "uniform sampler2D uBg;\n" +
            "uniform vec2 uTexel;\n" +
            "uniform vec4 uCut;\n" +
            "uniform vec4 uMaskRoi;\n" +
            "uniform float uFlipBg;\n" +
            "void main() {\n" +
            "  vec3 here = texture2D(uTexture, vUv).rgb;\n" +
            "  vec2 bgUv = vec2(vUv.x, uFlipBg > 0.5 ? (1.0 - vUv.y) : vUv.y);\n" +
            "  vec3 bg = texture2D(uBg, bgUv).rgb;\n" +
            "  vec2 img = vec2(vUv.x, 1.0 - vUv.y);\n" +
            "  vec2 m = (img - uMaskRoi.xy) / uMaskRoi.zw;\n" +
            "  if (m.x < 0.0 || m.x > 1.0 || m.y < 0.0 || m.y > 1.0) {\n" +
            "    gl_FragColor = vec4(bg, 1.0);\n" +
            "    return;\n" +
            "  }\n" +
            "  float a = 0.0;\n" +
            "  float wsum = 0.0;\n" +
            "  for (int i = -1; i <= 1; i++) {\n" +
            "    for (int j = -1; j <= 1; j++) {\n" +
            "      vec2 oMask = vec2(float(i), float(j)) * uTexel;\n" +
            "      vec2 oCam = oMask * uMaskRoi.zw;\n" +
            "      vec3 c = texture2D(uTexture, vUv + vec2(oCam.x, -oCam.y)).rgb - here;\n" +
            "      float w = exp(-dot(c, c) * uCut.z) * ((i == 0 && j == 0) ? uCut.w : 1.0);\n" +
            "      vec2 mp = m + oMask;\n" +
            "      float mv = (mp.x >= 0.0 && mp.x <= 1.0 && mp.y >= 0.0 && mp.y <= 1.0) ? texture2D(uMask, mp).a : 0.0;\n" +
            "      a += w * mv;\n" +
            "      wsum += w;\n" +
            "    }\n" +
            "  }\n" +
            "  a = smoothstep(uCut.x, uCut.y, a / wsum);\n" +
            "  gl_FragColor = vec4(mix(bg, here, a), 1.0);\n" +
            "}\n";
}
