package dev.portal.meeting;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Captures real microphone audio from Meta Portal without root/uid 0 using standard AudioRecord,
 * computes live RMS meter, fans out raw 48kHz PCM to HTTP /audio.wav clients, and hardware-encodes
 * AAC-LC frames via MediaCodec for RTSP clients.
 */
public final class AudioEngine {
    private static final String TAG = "PortalMeeting_Audio";

    public static final int SAMPLE_RATE = 48000;
    public static final int CHANNELS = 1;
    public static final int BITRATE = 96000;
    private static final int PCM_FRAME_SAMPLES = 1024; // AAC frame size
    private static final int PCM_FRAME_BYTES = PCM_FRAME_SAMPLES * 2; // 16-bit mono = 2048 bytes

    public interface PcmListener {
        void onPcm(byte[] data, int len);
    }

    public interface AacListener {
        void onAacFrame(byte[] aacRaw, long ptsUs);
    }

    private final CopyOnWriteArrayList<PcmListener> pcmListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<AacListener> aacListeners = new CopyOnWriteArrayList<>();

    private volatile boolean running = false;
    private volatile boolean capturing = false;
    private volatile int lastRms = 0;
    private volatile int lastPeak = 0;
    private volatile String lastError = "";
    private volatile byte[] aacConfigBytes = new byte[]{0x11, (byte) 0x88}; // AAC-LC 48kHz mono default ASC

    private Thread captureThread;
    private Thread aacDrainThread;
    private AudioRecord audioRecord;
    private MediaCodec aacCodec;

    public void addPcmListener(PcmListener l) {
        pcmListeners.addIfAbsent(l);
    }

    public void removePcmListener(PcmListener l) {
        pcmListeners.remove(l);
    }

    public void addAacListener(AacListener l) {
        aacListeners.addIfAbsent(l);
    }

    public void removeAacListener(AacListener l) {
        aacListeners.remove(l);
    }

    public boolean isCapturing() {
        return capturing;
    }

    public int getLastRms() {
        return lastRms;
    }

    public int getLastPeak() {
        return lastPeak;
    }

    public String getLastError() {
        return lastError;
    }

    public byte[] getAacConfig() {
        return aacConfigBytes;
    }

    public String getAacConfigHex() {
        byte[] c = aacConfigBytes;
        StringBuilder sb = new StringBuilder(c.length * 2);
        for (byte b : c) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }

    public synchronized void start(boolean useVoiceComm) {
        if (running) return;
        running = true;
        lastError = "";

        int source = useVoiceComm
                ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                : MediaRecorder.AudioSource.MIC;

        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 2, PCM_FRAME_BYTES * 8);

        AudioRecord rec = tryOpenAudioRecord(source, bufSize);
        if (rec == null && useVoiceComm) {
            Log.w(TAG, "VOICE_COMMUNICATION init failed, falling back to MIC");
            rec = tryOpenAudioRecord(MediaRecorder.AudioSource.MIC, bufSize);
        }
        if (rec == null) {
            running = false;
            lastError = "AudioRecord init failed (grant RECORD_AUDIO + appops allow)";
            Log.e(TAG, lastError);
            return;
        }
        audioRecord = rec;

        try {
            MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_FRAME_BYTES * 2);
            aacCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            aacCodec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            aacCodec.start();
        } catch (Throwable t) {
            Log.w(TAG, "AAC encoder init failed (HTTP WAV audio still works)", t);
            releaseCodec();
        }

        try {
            audioRecord.startRecording();
            capturing = true;
        } catch (Throwable t) {
            lastError = "startRecording failed: " + t.getMessage();
            Log.e(TAG, lastError, t);
            stop();
            return;
        }

        if (aacCodec != null) {
            aacDrainThread = new Thread(this::drainAacLoop, "portalcam-aac-out");
            aacDrainThread.setDaemon(true);
            aacDrainThread.start();
        }

        captureThread = new Thread(this::captureLoop, "portalcam-audio-in");
        captureThread.setDaemon(true);
        captureThread.start();
        Log.i(TAG, "AudioEngine started (" + SAMPLE_RATE + "Hz mono, source="
                + (useVoiceComm ? "VOICE_COMMUNICATION" : "MIC") + ", aac=" + (aacCodec != null) + ")");
    }

    private AudioRecord tryOpenAudioRecord(int source, int bufSize) {
        try {
            AudioRecord r = new AudioRecord(
                    source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufSize);
            if (r.getState() == AudioRecord.STATE_INITIALIZED) {
                return r;
            }
            r.release();
        } catch (Throwable t) {
            Log.w(TAG, "AudioRecord open failed for source=" + source + ": " + t.getMessage());
        }
        return null;
    }

    private void captureLoop() {
        byte[] buf = new byte[PCM_FRAME_BYTES];
        long startNs = System.nanoTime();
        long totalSamples = 0;

        while (running) {
            AudioRecord rec = audioRecord;
            if (rec == null) break;
            int n = rec.read(buf, 0, buf.length);
            if (n <= 0) {
                if (n < 0) {
                    lastError = "AudioRecord read error=" + n;
                    try { Thread.sleep(50); } catch (InterruptedException ignored) { break; }
                }
                continue;
            }

            // Compute RMS and peak for live meter / silence diagnostics.
            long sumSq = 0;
            int peak = 0;
            int samples = n / 2;
            for (int i = 0; i + 1 < n; i += 2) {
                int s = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                int abs = s < 0 ? -s : s;
                if (abs > peak) peak = abs;
                sumSq += (long) s * s;
            }
            lastPeak = peak;
            lastRms = samples > 0 ? (int) Math.sqrt((double) sumSq / samples) : 0;

            // Fan out PCM to /audio.wav listeners.
            if (!pcmListeners.isEmpty()) {
                byte[] copy = new byte[n];
                System.arraycopy(buf, 0, copy, 0, n);
                for (PcmListener l : pcmListeners) {
                    try { l.onPcm(copy, n); } catch (Throwable ignored) {}
                }
            }

            // Feed AAC encoder only when RTSP clients need audio (saves CPU when idle).
            MediaCodec codec = aacCodec;
            if (codec != null && !aacListeners.isEmpty()) {
                try {
                    int inIdx = codec.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int toPut = Math.min(n, inBuf.remaining());
                            inBuf.put(buf, 0, toPut);
                            long ptsUs = (totalSamples * 1_000_000L) / SAMPLE_RATE;
                            codec.queueInputBuffer(inIdx, 0, toPut, ptsUs, 0);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            totalSamples += samples;
        }
        capturing = false;
    }

    private void drainAacLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            MediaCodec codec = aacCodec;
            if (codec == null) break;
            try {
                int outIdx = codec.dequeueOutputBuffer(info, 20_000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat fmt = codec.getOutputFormat();
                    ByteBuffer csd = fmt.getByteBuffer("csd-0");
                    if (csd != null && csd.remaining() >= 2) {
                        byte[] cfg = new byte[csd.remaining()];
                        csd.get(cfg);
                        aacConfigBytes = cfg;
                        Log.i(TAG, "AAC ASC config=" + getAacConfigHex());
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        byte[] aac = new byte[info.size];
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        outBuf.get(aac);
                        for (AacListener l : aacListeners) {
                            try { l.onAacFrame(aac, info.presentationTimeUs); } catch (Throwable ignored) {}
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                }
            } catch (Throwable t) {
                if (running) {
                    try { Thread.sleep(20); } catch (InterruptedException ignored) { break; }
                }
            }
        }
    }

    private void releaseCodec() {
        MediaCodec c = aacCodec;
        aacCodec = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignored) {}
            try { c.release(); } catch (Throwable ignored) {}
        }
    }

    public synchronized void stop() {
        running = false;
        capturing = false;
        lastRms = 0;
        lastPeak = 0;
        AudioRecord rec = audioRecord;
        audioRecord = null;
        if (rec != null) {
            try { rec.stop(); } catch (Throwable ignored) {}
            try { rec.release(); } catch (Throwable ignored) {}
        }
        Thread ct = captureThread;
        captureThread = null;
        if (ct != null) {
            ct.interrupt();
            try { ct.join(1500); } catch (InterruptedException ignored) {}
        }
        Thread at = aacDrainThread;
        aacDrainThread = null;
        if (at != null) {
            at.interrupt();
            try { at.join(1500); } catch (InterruptedException ignored) {}
        }
        releaseCodec();
        Log.i(TAG, "AudioEngine stopped");
    }
}
