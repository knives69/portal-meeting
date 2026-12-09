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
    private static final float EMA_STILL = 0.55f;
    private static final float EMA_MOVE = 0.88f;
    private static final float MOVE_LO = 0.20f;
    private static final float MOVE_HI = 0.55f;
    private static final float HYSTERESIS = 0.08f;

    private static final float ROI_MIN = 0.42f;
    private static final float ROI_MARGIN_X = 1.35f;
    private static final float ROI_MARGIN_Y = 1.15f;
    private static final float ROI_MAX_STRETCH = 1.6f;
    private static final int ROI_MIN_PIXELS = 60;
    private static final int ROI_FULL_INTERVAL = 45;

    public interface MaskCallback {
        void onMaskReady(byte[] alphaBytes, int width, int height,
                         float rx, float ry, float rw, float rh,
                         float nextRx, float nextRy, float nextRw, float nextRh);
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
    private float[] prevEma;
    private boolean[] personState;
    private boolean[] prevPersonState;
    private byte[] alphaOut;
    private final float[] prevRoi = new float[]{0f, 0f, 1f, 1f};
    private int prevW = 0;
    private int prevH = 0;
    private int roiFrameCount = 0;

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
    public boolean submitFrame(final Bitmap smallRgba, final long timestampMs,
                               final float rx, final float ry, final float rw, final float rh,
                               final MaskCallback cb) {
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
                    prevEma = new float[count];
                    personState = new boolean[count];
                    prevPersonState = new boolean[count];
                    alphaOut = new byte[count];
                    for (int i = 0; i < count; i++) {
                        float v = clamp01(fb.get(i));
                        emaMask[i] = v;
                        personState[i] = v >= 0.5f;
                        alphaOut[i] = (byte) Math.round(v * 255.0f);
                    }
                } else {
                    boolean sameRoi = (w == prevW && h == prevH
                            && Math.abs(rx - prevRoi[0]) < 1e-4f
                            && Math.abs(ry - prevRoi[1]) < 1e-4f
                            && Math.abs(rw - prevRoi[2]) < 1e-4f
                            && Math.abs(rh - prevRoi[3]) < 1e-4f);

                    for (int y = 0; y < h; y++) {
                        float fy = ry + ((y + 0.5f) / h) * rh;
                        int py = sameRoi ? y : Math.round(((fy - prevRoi[1]) / prevRoi[3]) * prevH - 0.5f);
                        boolean pyValid = py >= 0 && py < prevH;
                        int rowOff = y * w;
                        int prevRowOff = pyValid ? py * prevW : 0;

                        for (int x = 0; x < w; x++) {
                            int i = rowOff + x;
                            float rawV = clamp01(fb.get(i));
                            float prevS = 0f;
                            boolean wasPerson = false;

                            if (sameRoi) {
                                prevS = prevEma[i];
                                wasPerson = prevPersonState[i];
                            } else if (pyValid) {
                                float fx = rx + ((x + 0.5f) / w) * rw;
                                int px = Math.round(((fx - prevRoi[0]) / prevRoi[2]) * prevW - 0.5f);
                                if (px >= 0 && px < prevW) {
                                    int pi = prevRowOff + px;
                                    prevS = prevEma[pi];
                                    wasPerson = prevPersonState[pi];
                                }
                            }

                            float diff = Math.abs(rawV - prevS);
                            float t = smoothstep(MOVE_LO, MOVE_HI, diff);
                            float alpha = EMA_STILL + (EMA_MOVE - EMA_STILL) * t;
                            float s = prevS + alpha * (rawV - prevS);
                            emaMask[i] = s;

                            float thresh = wasPerson ? (0.5f - HYSTERESIS) : (0.5f + HYSTERESIS);
                            boolean isPerson = s >= thresh;
                            personState[i] = isPerson;

                            float out = s;
                            if (wasPerson && !isPerson) out = Math.min(s, 0.45f);
                            alphaOut[i] = (byte) Math.round(clamp01(out) * 255.0f);
                        }
                    }
                }

                // Snapshot current EMA/state as prev for next frame
                System.arraycopy(emaMask, 0, prevEma, 0, count);
                System.arraycopy(personState, 0, prevPersonState, 0, count);
                prevRoi[0] = rx; prevRoi[1] = ry; prevRoi[2] = rw; prevRoi[3] = rh;
                prevW = w; prevH = h;

                // Compute next ROI from person bounding box (every 2nd pixel)
                float nextRx = 0f, nextRy = 0f, nextRw = 1f, nextRh = 1f;
                roiFrameCount++;
                if ((roiFrameCount % ROI_FULL_INTERVAL) != 0) {
                    int hits = 0;
                    float minX = 1f, maxX = 0f, minY = 1f, maxY = 0f;
                    for (int y = 0; y < h; y += 2) {
                        float fy = ry + ((y + 0.5f) / h) * rh;
                        int rowOff = y * w;
                        for (int x = 0; x < w; x += 2) {
                            if (emaMask[rowOff + x] >= 0.5f) {
                                float fx = rx + ((x + 0.5f) / w) * rw;
                                if (fx < minX) minX = fx;
                                if (fx > maxX) maxX = fx;
                                if (fy < minY) minY = fy;
                                if (fy > maxY) maxY = fy;
                                hits++;
                            }
                        }
                    }
                    if (hits >= ROI_MIN_PIXELS && maxX > minX && maxY > minY) {
                        float cx = (minX + maxX) * 0.5f;
                        float cy = (minY + maxY) * 0.5f;
                        float tw = Math.max(ROI_MIN, (maxX - minX) * ROI_MARGIN_X);
                        float th = Math.max(ROI_MIN, (maxY - minY) * ROI_MARGIN_Y);
                        if (tw / th > ROI_MAX_STRETCH) th = tw / ROI_MAX_STRETCH;
                        if (th / tw > ROI_MAX_STRETCH) tw = th / ROI_MAX_STRETCH;
                        tw = Math.min(1f, tw);
                        th = Math.min(1f, th);
                        float tx = Math.max(0f, Math.min(1f - tw, cx - tw * 0.5f));
                        float ty = Math.max(0f, Math.min(1f - th, cy - th * 0.5f));

                        // Smooth faster when expanding so fast movement is never clipped
                        float kx = tw > rw ? 0.45f : 0.25f;
                        float ky = th > rh ? 0.45f : 0.25f;
                        nextRx = rx + kx * (tx - rx);
                        nextRy = ry + ky * (ty - ry);
                        nextRw = rw + kx * (tw - rw);
                        nextRh = rh + ky * (th - rh);
                    }
                }

                updateFps();
                cb.onMaskReady(alphaOut, w, h, rx, ry, rw, rh, nextRx, nextRy, nextRw, nextRh);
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

    private static float smoothstep(float a, float b, float x) {
        float t = clamp01((x - a) / (b - a));
        return t * t * (3.0f - 2.0f * t);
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
