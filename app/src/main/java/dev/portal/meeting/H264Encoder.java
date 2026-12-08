package dev.portal.meeting;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Base64;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Hardware H.264 (AVC) encoder using Qualcomm Venus via MediaCodec input Surface (zero-copy from Camera2).
 * Extracts SPS/PPS for RTSP SDP and delivers individual NAL units to RTSP clients.
 */
public final class H264Encoder {
    private static final String TAG = "PortalMeeting_H264";

    public interface NaluListener {
        void onNalu(byte[] nalu, long ptsUs, boolean isKeyFrame);
    }

    private final CopyOnWriteArrayList<NaluListener> listeners = new CopyOnWriteArrayList<>();

    private MediaCodec codec;
    private Surface inputSurface;
    private Thread drainThread;
    private volatile boolean running = false;
    private volatile byte[] sps;
    private volatile byte[] pps;
    private volatile int width;
    private volatile int height;

    public void addListener(NaluListener l) {
        listeners.addIfAbsent(l);
    }

    public void removeListener(NaluListener l) {
        listeners.remove(l);
    }

    public boolean hasListeners() {
        return !listeners.isEmpty();
    }

    public Surface getInputSurface() {
        return inputSurface;
    }

    public byte[] getSps() {
        return sps;
    }

    public byte[] getPps() {
        return pps;
    }

    public String getSpropParameterSets() {
        byte[] s = sps;
        byte[] p = pps;
        if (s == null || p == null) return null;
        return Base64.encodeToString(s, Base64.NO_WRAP) + "," + Base64.encodeToString(p, Base64.NO_WRAP);
    }

    public synchronized Surface start(int w, int h, int bitrateBps, int fps) throws Exception {
        stop();
        this.width = w;
        this.height = h;
        this.sps = null;
        this.pps = null;

        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1); // 1s keyframe interval for fast OBS/VLC lock-on
        fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);

        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inputSurface = codec.createInputSurface();
        codec.start();

        running = true;
        drainThread = new Thread(this::drainLoop, "portalcam-h264-out");
        drainThread.setDaemon(true);
        drainThread.start();

        Log.i(TAG, "Hardware H.264 encoder started: " + w + "x" + h + " @ " + (bitrateBps / 1000) + "kbps");
        return inputSurface;
    }

    public void requestKeyFrame() {
        MediaCodec c = codec;
        if (c == null || !running) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
        } catch (Throwable ignored) {}
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            MediaCodec c = codec;
            if (c == null) break;
            try {
                int outIdx = c.dequeueOutputBuffer(info, 25_000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    extractCsdFromFormat(c.getOutputFormat());
                } else if (outIdx >= 0) {
                    ByteBuffer buf = c.getOutputBuffer(outIdx);
                    if (buf != null && info.size > 0) {
                        byte[] data = new byte[info.size];
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        buf.get(data);
                        boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        processAnnexB(data, info.presentationTimeUs, isKey);
                    }
                    c.releaseOutputBuffer(outIdx, false);
                }
            } catch (Throwable t) {
                if (running) {
                    try { Thread.sleep(15); } catch (InterruptedException ignored) { break; }
                }
            }
        }
    }

    private void extractCsdFromFormat(MediaFormat fmt) {
        if (fmt == null) return;
        ByteBuffer csd0 = fmt.getByteBuffer("csd-0");
        ByteBuffer csd1 = fmt.getByteBuffer("csd-1");
        if (csd0 != null && csd0.remaining() > 0) {
            byte[] b = new byte[csd0.remaining()];
            csd0.get(b);
            sps = stripStartCode(b);
        }
        if (csd1 != null && csd1.remaining() > 0) {
            byte[] b = new byte[csd1.remaining()];
            csd1.get(b);
            pps = stripStartCode(b);
        }
    }

    private void processAnnexB(byte[] data, long ptsUs, boolean isKeyFrame) {
        int len = data.length;
        int i = 0;
        while (i < len) {
            int scLen = startCodeLen(data, i);
            if (scLen == 0) {
                i++;
                continue;
            }
            int naluStart = i + scLen;
            int naluEnd = naluStart;
            while (naluEnd < len && startCodeLen(data, naluEnd) == 0) {
                naluEnd++;
            }
            int naluLen = naluEnd - naluStart;
            if (naluLen > 0) {
                byte[] nalu = new byte[naluLen];
                System.arraycopy(data, naluStart, nalu, 0, naluLen);
                int naluType = nalu[0] & 0x1F;
                if (naluType == 7) {
                    sps = nalu;
                } else if (naluType == 8) {
                    pps = nalu;
                }
                if (!listeners.isEmpty()) {
                    // Before an IDR frame, emit SPS & PPS so late-joining decoders lock immediately.
                    if (naluType == 5) {
                        byte[] curSps = sps;
                        byte[] curPps = pps;
                        if (curSps != null) dispatchNalu(curSps, ptsUs, true);
                        if (curPps != null) dispatchNalu(curPps, ptsUs, true);
                    }
                    dispatchNalu(nalu, ptsUs, isKeyFrame || naluType == 5);
                }
            }
            i = naluEnd;
        }
    }

    private void dispatchNalu(byte[] nalu, long ptsUs, boolean isKey) {
        for (NaluListener l : listeners) {
            try { l.onNalu(nalu, ptsUs, isKey); } catch (Throwable ignored) {}
        }
    }

    private static int startCodeLen(byte[] d, int idx) {
        if (idx + 3 < d.length && d[idx] == 0 && d[idx + 1] == 0 && d[idx + 2] == 0 && d[idx + 3] == 1) {
            return 4;
        }
        if (idx + 2 < d.length && d[idx] == 0 && d[idx + 1] == 0 && d[idx + 2] == 1) {
            return 3;
        }
        return 0;
    }

    private static byte[] stripStartCode(byte[] d) {
        int sc = startCodeLen(d, 0);
        if (sc == 0) return d;
        byte[] out = new byte[d.length - sc];
        System.arraycopy(d, sc, out, 0, out.length);
        return out;
    }

    public synchronized void stop() {
        running = false;
        Thread dt = drainThread;
        drainThread = null;
        if (dt != null) {
            dt.interrupt();
            try { dt.join(1500); } catch (InterruptedException ignored) {}
        }
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignored) {}
            try { c.release(); } catch (Throwable ignored) {}
        }
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Throwable ignored) {}
            inputSurface = null;
        }
    }
}
