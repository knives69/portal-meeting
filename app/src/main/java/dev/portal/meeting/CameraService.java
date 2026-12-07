package dev.portal.meeting;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Portal Meeting Foreground Service (0 root / 0 uid 0):
 *  - On-Demand hardware capture: camera & mic stay CLOSED (0% CPU, returns Device 1 to aiservice)
 *    when no clients or preview are active; opens automatically in ~300ms on first connection.
 *  - Dual Camera2 support: Device 0 (Meta AI Smart Camera 720p) & Device 1 (12MP 1080p/4K + ISP zoom).
 *  - Hardware H.264 (MediaCodec Surface, zero-copy) + real Portal Mic (AAC/WAV) via RTSP :8554.
 *  - Backward-compatible HTTP :8080 (/video, /shot.jpg, /audio.wav, /status, web panel).
 */
public class CameraService extends Service implements MjpegServer.Controller, RtspServer.StreamDemandCallback {
    private static final String TAG = "PortalMeeting";
    private static final String CHANNEL_ID = "portal_meeting";
    private static final int NOTIF_ID = 1;

    private static final int MAX_OPEN_ATTEMPTS = 12;
    private static final long RETRY_DELAY_MS = 1200L;
    private static final long IDLE_SHUTDOWN_MS = 8000L;
    private static final long SHOT_DEMAND_TTL_MS = 4000L;

    private static volatile CameraService sInstance;

    private CamConfig config;
    private HandlerThread camThread;
    private Handler camHandler;

    private CameraManager cameraManager;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private Rect sensorActiveArray;

    private H264Encoder h264Encoder;
    private AudioEngine audioEngine;
    private GlCompositor glCompositor;
    private MjpegServer.FrameHolder frameHolder;
    private MjpegServer httpServer;
    private RtspServer rtspServer;
    private PowerManager.WakeLock wakeLock;

    private volatile Surface previewSurface;
    private volatile boolean cameraOpen = false;
    private volatile boolean openingCamera = false;
    private volatile int openAttempts = 0;
    private volatile String lastError = "";
    private volatile long lastShotDemandMs = 0L;

    // FPS counter
    private int fpsCounter = 0;
    private long fpsWindowStart = 0L;
    private volatile int measuredFps = 0;

    // Reusable JPEG buffers (avoids 42MB/s GC churn of v1)
    private byte[] reusableNv21;
    private final ByteArrayOutputStream reusableJpegOut = new ByteArrayOutputStream(256 * 1024);

    private final Runnable idleCheckRunnable = this::checkIdleShutdown;

    public static CameraService getInstance() {
        return sInstance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        config = CamConfig.load(this);
        startForegroundNotification("Standby (On-Demand · :" + CamConfig.HTTP_PORT + " / :" + CamConfig.RTSP_PORT + ")");

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PortalMeeting::stream");
            wakeLock.setReferenceCounted(false);
        }

        camThread = new HandlerThread("portalcam-hw");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());

        frameHolder = new MjpegServer.FrameHolder();
        h264Encoder = new H264Encoder();
        audioEngine = new AudioEngine();
        httpServer = new MjpegServer(CamConfig.HTTP_PORT, frameHolder, this);
        rtspServer = new RtspServer(CamConfig.RTSP_PORT, this);

        try {
            httpServer.start();
        } catch (Exception e) {
            lastError = "HTTP bind failed: " + e.getMessage();
            Log.e(TAG, lastError, e);
        }
        try {
            rtspServer.start();
        } catch (Exception e) {
            lastError = "RTSP bind failed: " + e.getMessage();
            Log.e(TAG, lastError, e);
        }

        if (config.alwaysOn) {
            camHandler.post(this::ensureStreamingStarted);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String profile = intent.getStringExtra("profile");
            if (profile != null) {
                Map<String, String> m = new java.util.HashMap<>();
                m.put("profile", profile);
                applyConfigParams(m);
            }
        }
        return START_STICKY;
    }

    public CamConfig getConfigCopy() {
        synchronized (this) {
            return config.copy();
        }
    }

    public void setPreviewSurface(Surface surface) {
        camHandler.post(() -> {
            if (previewSurface == surface) return;
            previewSurface = surface;
            if (glCompositor != null) {
                glCompositor.setPreviewSurface(surface, config.getWidth(), config.getHeight());
            }
            if (surface != null) {
                if (!cameraOpen) {
                    ensureStreamingStarted();
                }
            } else {
                if (cameraOpen && !hasAnyVideoDemand()) {
                    scheduleIdleCheck();
                }
            }
        });
    }

    private boolean hasHttpShotDemand() {
        return (System.currentTimeMillis() - lastShotDemandMs) < SHOT_DEMAND_TTL_MS;
    }

    private boolean hasJpegDemand() {
        return (httpServer != null && httpServer.getMjpegClientCount() > 0) || hasHttpShotDemand();
    }

    private boolean hasRtspDemand() {
        return rtspServer != null && rtspServer.getActiveClients() > 0;
    }

    private boolean hasAnyVideoDemand() {
        return config.alwaysOn || previewSurface != null || hasJpegDemand() || hasRtspDemand();
    }

    private boolean hasAnyAudioDemand() {
        if (!config.audioEnabled) return false;
        return config.alwaysOn
                || previewSurface != null
                || hasRtspDemand()
                || (httpServer != null && httpServer.getAudioClientCount() > 0);
    }

    // ---- Demand callbacks from HTTP / RTSP servers ----

    @Override
    public void onHttpVideoDemand(boolean active) {
        camHandler.post(() -> {
            if (active) {
                ensureStreamingStarted();
            } else {
                scheduleIdleCheck();
            }
        });
    }

    @Override
    public void onHttpAudioDemand(boolean active) {
        camHandler.post(() -> {
            if (active) {
                ensureAudioStartedIfEnabled();
            } else {
                scheduleIdleCheck();
            }
        });
    }

    @Override
    public void touchShotDemand() {
        lastShotDemandMs = System.currentTimeMillis();
        if (!cameraOpen && !openingCamera) {
            camHandler.post(this::ensureStreamingStarted);
        } else {
            scheduleIdleCheck();
        }
    }

    @Override
    public void onRtspClientConnected() {
        camHandler.post(this::ensureStreamingStarted);
    }

    @Override
    public void onRtspClientDisconnected() {
        camHandler.post(this::scheduleIdleCheck);
    }

    @Override
    public boolean isAudioActive() {
        return config.audioEnabled && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public H264Encoder getH264Encoder() {
        return h264Encoder;
    }

    @Override
    public AudioEngine getAudioEngine() {
        return audioEngine;
    }

    private void scheduleIdleCheck() {
        camHandler.removeCallbacks(idleCheckRunnable);
        camHandler.postDelayed(idleCheckRunnable, IDLE_SHUTDOWN_MS);
    }

    private void checkIdleShutdown() {
        if (!hasAnyVideoDemand()) {
            if (cameraOpen || openingCamera) {
                Log.i(TAG, "No active video clients for " + IDLE_SHUTDOWN_MS + "ms — closing camera to save power & return Device 1 to aiservice");
                closeCameraAndVideo();
            }
        }
        if (!hasAnyAudioDemand()) {
            if (audioEngine.isCapturing()) {
                audioEngine.stop();
            }
        }
        if (!cameraOpen && !audioEngine.isCapturing()) {
            releaseWakeLock();
            updateNotification("Standby (On-Demand · 0% CPU)");
        }
    }

    private void ensureStreamingStarted() {
        camHandler.removeCallbacks(idleCheckRunnable);
        acquireWakeLock();
        ensureAudioStartedIfEnabled();
        if (!cameraOpen && !openingCamera) {
            openAttempts = 0;
            openCamera();
        }
    }

    private void ensureAudioStartedIfEnabled() {
        if (!config.audioEnabled) {
            if (audioEngine.isCapturing()) audioEngine.stop();
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lastError = "RECORD_AUDIO permission not granted";
            return;
        }
        if (!audioEngine.isCapturing()) {
            audioEngine.start(config.audioUseVoiceComm);
        }
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {}
    }

    // ---- Camera2 pipeline ----

    private void openCamera() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            lastError = "CAMERA permission not granted";
            Log.e(TAG, lastError);
            return;
        }
        openingCamera = true;
        openAttempts++;
        closeCameraResourcesOnly();
        frameHolder.clear();

        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        try {
            String[] ids = cameraManager.getCameraIdList();
            String chosen = resolveFrontCameraId(ids);
            if (chosen == null) {
                lastError = "No camera found";
                openingCamera = false;
                scheduleRetry();
                return;
            }

            CameraCharacteristics chars = cameraManager.getCameraCharacteristics(chosen);
            sensorActiveArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);

            int w = config.getWidth();
            int h = config.getHeight();

            Log.i(TAG, "Opening camera " + chosen + " at " + w + "x" + h
                    + " (" + config.getProfileLabel() + ", attempt " + openAttempts + ")");

            // 1. Hardware H.264 Surface (fed by GlCompositor)
            try {
                h264Encoder.start(w, h, config.getEffectiveBitrateBps(), 30);
            } catch (Throwable t) {
                Log.w(TAG, "H.264 encoder start failed (MJPEG still available): " + t.getMessage());
                h264Encoder.stop();
            }

            // 2. Always route Camera2 through GlCompositor (zero-copy pass-through when bg=off)
            ensureGlCompositorStarted(w, h);

            cameraManager.openCamera(chosen, stateCallback, camHandler);
        } catch (CameraAccessException | SecurityException e) {
            lastError = "openCamera failed: " + e.getMessage();
            Log.e(TAG, lastError, e);
            openingCamera = false;
            // Android 9 blocks opening Camera 0 from background: bring MainActivity to foreground on demand.
            if (e.getMessage() != null && e.getMessage().contains("from background") && openAttempts <= 2) {
                try {
                    Intent uiIntent = new Intent(this, MainActivity.class);
                    uiIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(uiIntent);
                } catch (Throwable ignored) {}
            }
            scheduleRetry();
        }
    }

    private String resolveFrontCameraId(String[] ids) throws CameraAccessException {
        String chosen = null;
        for (String id : ids) {
            CameraCharacteristics c = cameraManager.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                return id;
            }
            if (chosen == null) chosen = id;
        }
        return chosen;
    }

    private void scheduleRetry() {
        if (!hasAnyVideoDemand()) return;
        if (openAttempts >= MAX_OPEN_ATTEMPTS) {
            Log.e(TAG, "Camera open: giving up after " + openAttempts + " attempts");
            return;
        }
        camHandler.postDelayed(this::openCamera, RETRY_DELAY_MS);
    }

    private void reconfigureSession() {
        if (cameraDevice == null) return;
        try {
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
        } catch (Throwable ignored) {}

        List<Surface> targets = new ArrayList<>();
        ensureGlCompositorStarted(config.getWidth(), config.getHeight());
        Surface glIn = glCompositor != null ? glCompositor.getCameraInputSurface() : null;
        if (glIn != null && glIn.isValid()) {
            targets.add(glIn);
        }

        if (targets.isEmpty()) return;
        try {
            cameraDevice.createCaptureSession(targets, sessionCallback, camHandler);
        } catch (Throwable e) {
            lastError = "createCaptureSession failed: " + e.getMessage();
            Log.e(TAG, lastError, e);
            scheduleRetry();
        }
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice device) {
            cameraDevice = device;
            openingCamera = false;
            cameraOpen = true;
            lastError = "";
            reconfigureSession();
        }

        @Override
        public void onDisconnected(CameraDevice device) {
            Log.w(TAG, "Camera disconnected");
            cameraOpen = false;
            openingCamera = false;
            try { device.close(); } catch (Throwable ignored) {}
            cameraDevice = null;
            scheduleRetry();
        }

        @Override
        public void onError(CameraDevice device, int error) {
            lastError = "Camera error " + error;
            Log.e(TAG, lastError + " (attempt " + openAttempts + ")");
            cameraOpen = false;
            openingCamera = false;
            try { device.close(); } catch (Throwable ignored) {}
            cameraDevice = null;
            scheduleRetry();
        }
    };

    private final CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
        @Override
        public void onConfigured(CameraCaptureSession session) {
            captureSession = session;
            applyRepeatingRequest();
            openAttempts = 0;
            updateNotification("Live: " + config.getProfileLabel()
                    + (config.audioEnabled ? " + Mic" : ""));
        }

        @Override
        public void onConfigureFailed(CameraCaptureSession session) {
            lastError = "Camera session configure failed";
            Log.e(TAG, lastError);
            scheduleRetry();
        }
    };

    private void applyRepeatingRequest() {
        if (cameraDevice == null || captureSession == null) return;
        try {
            CaptureRequest.Builder b = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            Surface glIn = glCompositor != null ? glCompositor.getCameraInputSurface() : null;
            if (glIn != null && glIn.isValid()) b.addTarget(glIn);

            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(30, 30));
            captureSession.setRepeatingRequest(b.build(), null, camHandler);
        } catch (Throwable e) {
            Log.e(TAG, "setRepeatingRequest failed", e);
        }
    }

    private void onImage(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;

            // Update live FPS counter
            fpsCounter++;
            long now = System.currentTimeMillis();
            if (fpsWindowStart == 0L) {
                fpsWindowStart = now;
            } else if (now - fpsWindowStart >= 1000L) {
                measuredFps = fpsCounter;
                fpsCounter = 0;
                fpsWindowStart = now;
            }

            // ZERO CPU JPEG encoding when only RTSP H.264 or local TextureView preview is active!
            if (config.isBgEnabled() || !hasJpegDemand()) {
                return;
            }

            int w = image.getWidth();
            int h = image.getHeight();
            byte[] nv21 = yuv420ToNv21Fast(image, w, h);
            YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, w, h, null);
            reusableJpegOut.reset();
            yuv.compressToJpeg(new Rect(0, 0, w, h), config.getJpegQuality(), reusableJpegOut);
            frameHolder.put(reusableJpegOut.toByteArray());
        } catch (Throwable e) {
            Log.w(TAG, "Frame encode error: " + e.getMessage());
        } finally {
            if (image != null) image.close();
        }
    }

    private void ensureGlCompositorStarted(int w, int h) {
        if (glCompositor == null) {
            glCompositor = new GlCompositor(this, w, h, new GlCompositor.DemandCheck() {
                @Override
                public boolean hasJpegDemand() {
                    return CameraService.this.hasJpegDemand();
                }

                @Override
                public int getJpegQuality() {
                    return config.getJpegQuality();
                }

                @Override
                public void onJpegFrame(byte[] jpeg) {
                    frameHolder.put(jpeg);
                }
            });
        }
        glCompositor.setBgMode(config.bgMode);
        glCompositor.setPreviewSurface(previewSurface, w, h);
        glCompositor.setEncoderSurface(h264Encoder.getInputSurface());
    }

    private void releaseGlCompositor() {
        if (glCompositor != null) {
            glCompositor.release();
            glCompositor = null;
        }
    }

    private byte[] yuv420ToNv21Fast(Image image, int w, int h) {
        int ySize = w * h;
        int total = ySize + ySize / 2;
        if (reusableNv21 == null || reusableNv21.length != total) {
            reusableNv21 = new byte[total];
        }
        byte[] nv21 = reusableNv21;

        Image.Plane[] p = image.getPlanes();
        ByteBuffer yBuf = p[0].getBuffer();
        ByteBuffer uBuf = p[1].getBuffer();
        ByteBuffer vBuf = p[2].getBuffer();

        int yRowStride = p[0].getRowStride();
        if (yRowStride == w) {
            yBuf.get(nv21, 0, ySize);
        } else {
            for (int row = 0; row < h; row++) {
                yBuf.position(row * yRowStride);
                yBuf.get(nv21, row * w, w);
            }
        }

        int uvRowStride = p[2].getRowStride();
        int uvPixStride = p[2].getPixelStride();
        int chromaH = h / 2;
        int chromaW = w / 2;

        // Fast bulk path for Qualcomm semi-planar NV21 (pixelStride == 2, V immediately followed by U).
        if (uvPixStride == 2 && uvRowStride == w && vBuf.remaining() >= (ySize / 2 - 1)) {
            int rem = Math.min(vBuf.remaining(), ySize / 2);
            vBuf.get(nv21, ySize, rem);
            if (rem < ySize / 2) {
                nv21[total - 1] = uBuf.get(uBuf.limit() - 1);
            }
            return nv21;
        }

        int offset = ySize;
        for (int row = 0; row < chromaH; row++) {
            int rowStart = row * uvRowStride;
            for (int col = 0; col < chromaW; col++) {
                int uvPos = rowStart + col * uvPixStride;
                nv21[offset++] = vBuf.get(uvPos);
                nv21[offset++] = uBuf.get(uvPos);
            }
        }
        return nv21;
    }

    private void closeCameraResourcesOnly() {
        try { if (captureSession != null) { captureSession.close(); captureSession = null; } } catch (Throwable ignored) {}
        try { if (cameraDevice != null) { cameraDevice.close(); cameraDevice = null; } } catch (Throwable ignored) {}
        try { if (imageReader != null) { imageReader.close(); imageReader = null; } } catch (Throwable ignored) {}
        releaseGlCompositor();
        h264Encoder.stop();
        cameraOpen = false;
        measuredFps = 0;
    }

    private void closeCameraAndVideo() {
        openingCamera = false;
        closeCameraResourcesOnly();
        frameHolder.clear();
    }

    // ---- Config & Status API ----

    @Override
    public String applyConfigParams(Map<String, String> params) {
        boolean needCameraRestart = false;
        boolean needSessionReconfig = false;
        boolean needAudioRestart = false;

        synchronized (this) {
            if (params.containsKey("profile")) {
                String p = params.get("profile");
                if ((CamConfig.PROFILE_720P_HQ.equals(p)
                        || CamConfig.PROFILE_720P_STD.equals(p)
                        || CamConfig.PROFILE_480P_LOW.equals(p))
                        && !p.equals(config.profile)) {
                    config.profile = p;
                    needCameraRestart = true;
                }
            }
            if (params.containsKey("bg")) {
                String bg = params.get("bg");
                if (CamConfig.isValidBg(bg) && !bg.equals(config.bgMode)) {
                    config.bgMode = bg;
                    if (glCompositor != null) {
                        glCompositor.setBgMode(bg);
                    }
                }
            }
            if (params.containsKey("audio")) {
                boolean a = Boolean.parseBoolean(params.get("audio"));
                if (a != config.audioEnabled) {
                    config.audioEnabled = a;
                    needAudioRestart = true;
                }
            }
            if (params.containsKey("aec")) {
                boolean aec = Boolean.parseBoolean(params.get("aec"));
                if (aec != config.audioUseVoiceComm) {
                    config.audioUseVoiceComm = aec;
                    needAudioRestart = true;
                }
            }
            if (params.containsKey("alwaysOn")) {
                config.alwaysOn = Boolean.parseBoolean(params.get("alwaysOn"));
            }
            config.save(this);
        }

        final boolean fRestart = needCameraRestart;
        final boolean fReconfig = needSessionReconfig;
        final boolean fAudio = needAudioRestart;
        camHandler.post(() -> {
            if (fAudio) {
                audioEngine.stop();
                if (config.audioEnabled && hasAnyAudioDemand()) {
                    ensureAudioStartedIfEnabled();
                }
            }
            if (fRestart && hasAnyVideoDemand()) {
                openAttempts = 0;
                openCamera();
            } else if (fReconfig && cameraOpen) {
                reconfigureSession();
            }
            if (config.alwaysOn) {
                ensureStreamingStarted();
            } else {
                scheduleIdleCheck();
            }
        });

        return getStatusJson();
    }

    @Override
    public String getStatusJson() {
        CamConfig c = getConfigCopy();
        int httpC = (httpServer != null ? httpServer.getMjpegClientCount() + httpServer.getAudioClientCount() : 0);
        int rtspC = (rtspServer != null ? rtspServer.getActiveClients() : 0);
        String err = !lastError.isEmpty() ? lastError : audioEngine.getLastError();
        int liveFps = (glCompositor != null) ? glCompositor.getRenderFps() : 0;
        int segFps = (c.isBgEnabled() && glCompositor != null) ? glCompositor.getSegFps() : 0;
        return String.format(Locale.US,
                "{\"ok\":true,\"version\":\"2.2.1\",\"profile\":\"%s\",\"profileLabel\":\"%s\","
                        + "\"bgMode\":\"%s\",\"bgLabel\":\"%s\","
                        + "\"width\":%d,\"height\":%d,\"fps\":%d,\"segFps\":%d,\"jpegQuality\":%d,\"bitrateKbps\":%d,"
                        + "\"cameraOpen\":%b,\"audioEnabled\":%b,\"audioAec\":%b,\"audioCapturing\":%b,\"micRms\":%d,\"micPeak\":%d,"
                        + "\"alwaysOn\":%b,\"httpClients\":%d,\"rtspClients\":%d,\"error\":\"%s\"}",
                c.profile, esc(c.getProfileLabel()),
                esc(c.bgMode), esc(c.getBgLabel()),
                c.getWidth(), c.getHeight(), liveFps, segFps, c.getJpegQuality(), c.getBitrateKbps(),
                cameraOpen, c.audioEnabled, c.audioUseVoiceComm, audioEngine.isCapturing(),
                audioEngine.getLastRms(), audioEngine.getLastPeak(),
                c.alwaysOn, httpC, rtspC, esc(err));
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private void startForegroundNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Portal Meeting", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        startForeground(NOTIF_ID, buildNotification(text));
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(text));
        }
    }

    private Notification buildNotification(String text) {
        Notification.Builder nb = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return nb.setContentTitle("Portal Meeting")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        if (camHandler != null) camHandler.removeCallbacksAndMessages(null);
        closeCameraAndVideo();
        if (audioEngine != null) audioEngine.stop();
        releaseGlCompositor();
        if (httpServer != null) httpServer.stop();
        if (rtspServer != null) rtspServer.stop();
        if (camThread != null) camThread.quitSafely();
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
