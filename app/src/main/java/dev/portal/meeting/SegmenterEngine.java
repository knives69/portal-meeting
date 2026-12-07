package dev.portal.meeting;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.ByteBufferExtractor;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter;
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenterResult;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Asynchronous MediaPipe selfie segmentation engine running on a dedicated thread.
 * Uses selfie_segmenter_landscape.tflite (~250 KB) on CPU (~20 ms/frame on SD835)
 * so the Adreno 540 GPU remains 100% free for OpenGL ES compositing.
 */
public class SegmenterEngine {
    private static final String TAG = "SegmenterEngine";
    private static final String MODEL_ASSET = "selfie_segmenter_landscape.tflite";
    private static final float EMA_ALPHA = 0.75f;
    private static final float HYSTERESIS = 0.08f;

    public interface MaskCallback {
        void onMaskReady(byte[] alphaBytes, int width, int height);
    }

    private final Context appContext;
    private final HandlerThread thread;
    private final Handler handler;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile boolean closed = false;

    private ImageSegmenter segmenter;
    private long lastTsMs = -1L;

    // Temporal smoothing state (accessed only on segmenter thread)
    private float[] emaMask;
    private boolean[] personState;
    private byte[] alphaOut;

    // Live segmentation FPS telemetry
    private int fpsCounter = 0;
    private long fpsWindowStart = 0L;
    private volatile int segFps = 0;

    public SegmenterEngine(Context context) {
        this.appContext = context.getApplicationContext();
        this.thread = new HandlerThread("segmenter");
        this.thread.start();
        this.handler = new Handler(this.thread.getLooper());
    }

    public boolean isIdle() {
        return !closed && !busy.get();
    }

    public int getSegFps() {
        return segFps;
    }

    /**
     * Submits an upright RGBA_8888 bitmap for segmentation.
     * Drops immediately if a previous frame is still running.
     */
    public boolean submitFrame(final Bitmap smallRgba, final long timestampMs, final MaskCallback cb) {
        if (closed || smallRgba == null || cb == null) return false;
        if (!busy.compareAndSet(false, true)) {
            return false;
        }
        handler.post(() -> {
            MPImage mpImage = null;
            ImageSegmenterResult result = null;
            try {
                if (closed) return;
                ensureInitialized();
                if (segmenter == null) return;

                long ts = Math.max(timestampMs, lastTsMs + 1L);
                lastTsMs = ts;

                mpImage = new BitmapImageBuilder(smallRgba).build();
                result = segmenter.segmentForVideo(mpImage, ts);
                if (result == null) return;

                Optional<List<MPImage>> optMasks = result.confidenceMasks();
                if (!optMasks.isPresent()) return;
                List<MPImage> masks = optMasks.get();
                if (masks.isEmpty()) return;

                // selfie_segmenter_landscape outputs 1 confidence mask (person);
                // multiclass models output 2+ masks where index 1 is person.
                MPImage maskImg = masks.size() >= 2 ? masks.get(1) : masks.get(0);
                int w = maskImg.getWidth();
                int h = maskImg.getHeight();
                int count = w * h;

                ByteBuffer raw = ByteBufferExtractor.extract(maskImg);
                raw.order(ByteOrder.nativeOrder());
                raw.rewind();
                FloatBuffer fb = raw.asFloatBuffer();

                if (emaMask == null || emaMask.length != count) {
                    emaMask = new float[count];
                    personState = new boolean[count];
                    alphaOut = new byte[count];
                    for (int i = 0; i < count; i++) {
                        float v = clamp01(fb.get(i));
                        emaMask[i] = v;
                        personState[i] = v >= 0.5f;
                        alphaOut[i] = (byte) Math.round(v * 255.0f);
                    }
                } else {
                    for (int i = 0; i < count; i++) {
                        float rawV = clamp01(fb.get(i));
                        float s = emaMask[i] + EMA_ALPHA * (rawV - emaMask[i]);
                        emaMask[i] = s;
                        boolean wasPerson = personState[i];
                        float thresh = wasPerson ? (0.5f - HYSTERESIS) : (0.5f + HYSTERESIS);
                        boolean isPerson = s >= thresh;
                        personState[i] = isPerson;
                        // Subtle push on hysteresis band to stabilize edges without hard clipping
                        float out = s;
                        if (wasPerson && !isPerson) out = Math.min(s, 0.45f);
                        alphaOut[i] = (byte) Math.round(clamp01(out) * 255.0f);
                    }
                }

                updateFps();
                cb.onMaskReady(alphaOut, w, h);
            } catch (Throwable t) {
                Log.w(TAG, "Segmentation step failed: " + t.getMessage());
            } finally {
                if (result != null && result.confidenceMasks().isPresent()) {
                    for (MPImage m : result.confidenceMasks().get()) {
                        try { m.close(); } catch (Throwable ignored) {}
                    }
                }
                if (mpImage != null) {
                    try { mpImage.close(); } catch (Throwable ignored) {}
                }
                busy.set(false);
            }
        });
        return true;
    }

    private void ensureInitialized() {
        if (segmenter != null) return;
        long t0 = SystemClock.elapsedRealtime();
        BaseOptions base = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                .setDelegate(Delegate.CPU)
                .build();
        ImageSegmenter.ImageSegmenterOptions opts = ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.VIDEO)
                .setOutputCategoryMask(false)
                .setOutputConfidenceMasks(true)
                .build();
        segmenter = ImageSegmenter.createFromOptions(appContext, opts);
        Log.i(TAG, "MediaPipe ImageSegmenter initialized in " + (SystemClock.elapsedRealtime() - t0) + " ms");
    }

    private void updateFps() {
        fpsCounter++;
        long now = SystemClock.elapsedRealtime();
        if (fpsWindowStart == 0L) {
            fpsWindowStart = now;
        } else if (now - fpsWindowStart >= 1000L) {
            segFps = fpsCounter;
            fpsCounter = 0;
            fpsWindowStart = now;
        }
    }

    private static float clamp01(float v) {
        if (v < 0.0f) return 0.0f;
        if (v > 1.0f) return 1.0f;
        return v;
    }

    public void close() {
        closed = true;
        segFps = 0;
        handler.post(() -> {
            if (segmenter != null) {
                try { segmenter.close(); } catch (Throwable ignored) {}
                segmenter = null;
            }
            thread.quitSafely();
        });
    }
}
