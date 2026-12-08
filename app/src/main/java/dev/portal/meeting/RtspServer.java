package dev.portal.meeting;

import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight zero-dependency RTSP server (RFC 2326 + RFC 6184 H.264 + RFC 3640 AAC-hbr).
 * Supports both RTP-over-TCP interleaved (required for USB adb forward tunnels) and UDP unicast.
 * Works directly with OBS Studio (Media Source / VLC Source), VLC, ffmpeg, and Home Assistant.
 */
public final class RtspServer {
    private static final String TAG = "PortalMeeting_RTSP";
    private static final int MAX_RTP_PAYLOAD = 1350;
    private static final int MAX_RTSP_CLIENTS = 8;
    private static final int MAX_HEADER_LINE = 2048;
    private static final int MAX_HEADERS = 32;
    private static final int SEND_QUEUE_CAP = 96;
    private static final long STALLED_WRITE_TIMEOUT_MS = 30_000L;
    private static final long KEYFRAME_DEBOUNCE_MS = 500L;

    public interface StreamDemandCallback {
        void onRtspClientConnected();
        void onRtspClientDisconnected();
        boolean isAudioActive();
        H264Encoder getH264Encoder();
        AudioEngine getAudioEngine();
    }

    private final int port;
    private final StreamDemandCallback callback;
    private final AtomicInteger activeClients = new AtomicInteger(0);
    private final Semaphore clientSlots = new Semaphore(MAX_RTSP_CLIENTS);
    private final Set<ClientSession> sessions = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private ScheduledExecutorService reaper;

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public RtspServer(int port, StreamDemandCallback callback) {
        this.port = port;
        this.callback = callback;
    }

    public int getActiveClients() {
        return activeClients.get();
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(port));
        running = true;
        reaper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rtsp-reaper");
            t.setDaemon(true);
            return t;
        });
        reaper.scheduleWithFixedDelay(this::reapStalledSessions, 5, 5, TimeUnit.SECONDS);
        acceptThread = new Thread(this::acceptLoop, "rtsp-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "RTSP server listening on :" + port + " (rtsp://<ip>:" + port + "/stream)");
    }

    public void stop() {
        running = false;
        if (reaper != null) {
            reaper.shutdownNow();
            reaper = null;
        }
        for (ClientSession cs : sessions) {
            cs.forceClose();
        }
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
    }

    private void reapStalledSessions() {
        try {
            long now = SystemClock.elapsedRealtime();
            for (ClientSession cs : sessions) {
                if (cs.playing && !cs.closed && (now - cs.lastWriteMs) > STALLED_WRITE_TIMEOUT_MS) {
                    Log.w(TAG, "Reaping stalled RTSP session " + cs.sessionId);
                    cs.forceClose();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "reaper error", t);
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                if (!clientSlots.tryAcquire()) {
                    try { s.close(); } catch (IOException ignored) {}
                    continue;
                }
                Thread t = new Thread(() -> {
                    try {
                        new ClientSession(s).run();
                    } finally {
                        clientSlots.release();
                    }
                }, "rtsp-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept error", e);
            }
        }
    }

    private static String readLineBounded(InputStream in, int maxLen) throws IOException {
        StringBuilder sb = new StringBuilder(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b == '\r') continue;
            if (sb.length() >= maxLen) {
                throw new IOException("RTSP header line too long");
            }
            sb.append((char) b);
        }
        if (b == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static final class RtpOutbound {
        final byte[] pkt;
        final int udpPort;
        RtpOutbound(byte[] pkt, int udpPort) {
            this.pkt = pkt;
            this.udpPort = udpPort;
        }
    }

    private final class ClientSession {
        private final Socket socket;
        private final String sessionId = String.format("%08X", new Random().nextInt());
        private final int videoSsrc = new Random().nextInt();
        private final int audioSsrc = new Random().nextInt();
        private final Object writeLock = new Object();

        private OutputStream out;
        private boolean tcpMode = true;
        private int videoCh = 0;
        private int audioCh = 2;
        private int clientVideoUdpPort = -1;
        private int clientAudioUdpPort = -1;
        private DatagramSocket udpSocket;

        private boolean videoSetup = false;
        private boolean audioSetup = false;
        private volatile boolean playing = false;
        private volatile boolean closed = false;
        private boolean countedClient = false;

        private int videoSeq = 0;
        private int audioSeq = 0;
        private boolean waitingForKeyFrame = true;

        private H264Encoder.NaluListener videoListener;
        private AudioEngine.AacListener audioListener;
        private final ArrayBlockingQueue<RtpOutbound> sendQueue = new ArrayBlockingQueue<>(SEND_QUEUE_CAP);
        private Thread senderThread;
        private volatile long lastWriteMs = SystemClock.elapsedRealtime();
        private long lastKfRequestMs = 0L;

        ClientSession(Socket s) {
            this.socket = s;
        }

        void run() {
            sessions.add(this);
            try {
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(10_000);
                out = socket.getOutputStream();
                InputStream in = new BufferedInputStream(socket.getInputStream(), 4096);

                while (running && !closed) {
                    String reqLine;
                    try {
                        reqLine = readLineBounded(in, MAX_HEADER_LINE);
                    } catch (SocketTimeoutException te) {
                        if (playing) {
                            // R3: Reap stalled client if sender thread hasn't completed a write in >30s
                            if (SystemClock.elapsedRealtime() - lastWriteMs > STALLED_WRITE_TIMEOUT_MS) {
                                closed = true;
                                break;
                            }
                            continue; // R2/N2: keep active healthy streaming session alive
                        }
                        break; // abandoned handshake: release slot
                    }
                    if (reqLine == null) break;
                    if (reqLine.isEmpty()) continue;

                    String[] parts = reqLine.split(" ");
                    if (parts.length < 2) continue;
                    String method = parts[0].trim();
                    String uri = parts[1].trim();

                    Map<String, String> headers = new HashMap<>();
                    String line;
                    int hdrCount = 0;
                    while (hdrCount < MAX_HEADERS && (line = readLineBounded(in, MAX_HEADER_LINE)) != null && !line.isEmpty()) {
                        int colon = line.indexOf(':');
                        if (colon > 0) {
                            headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                                    line.substring(colon + 1).trim());
                        }
                        hdrCount++;
                    }
                    String cseq = headers.getOrDefault("cseq", "1");

                    if ("OPTIONS".equalsIgnoreCase(method)) {
                        sendResp(cseq, "200 OK", "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN\r\n", null);
                    } else if ("DESCRIBE".equalsIgnoreCase(method)) {
                        ensureDemandCounted();
                        // Wait briefly for camera + H.264 encoder to produce SPS/PPS on cold start.
                        H264Encoder enc = callback.getH264Encoder();
                        if (enc != null) {
                            long deadline = System.currentTimeMillis() + 3000;
                            while (enc.getSpropParameterSets() == null && System.currentTimeMillis() < deadline) {
                                try { Thread.sleep(50); } catch (InterruptedException ignored) { break; }
                            }
                        }
                        String sdp = buildSdp(uri);
                        sendResp(cseq, "200 OK",
                                "Content-Base: " + uri + "/\r\nContent-Type: application/sdp\r\n", sdp);
                    } else if ("SETUP".equalsIgnoreCase(method)) {
                        ensureDemandCounted();
                        String transport = headers.getOrDefault("transport", "");
                        boolean isAudio = uri.contains("trackID=1");
                        String respTransport = parseTransport(transport, isAudio);
                        if (isAudio) audioSetup = true;
                        else videoSetup = true;
                        sendResp(cseq, "200 OK",
                                "Transport: " + respTransport + "\r\nSession: " + sessionId + "\r\n", null);
                    } else if ("PLAY".equalsIgnoreCase(method)) {
                        sendResp(cseq, "200 OK",
                                "Range: npt=0.000-\r\nSession: " + sessionId + "\r\n", null);
                        startStreaming();
                    } else if ("TEARDOWN".equalsIgnoreCase(method)) {
                        sendResp(cseq, "200 OK", "Session: " + sessionId + "\r\n", null);
                        break;
                    } else if ("GET_PARAMETER".equalsIgnoreCase(method)) {
                        sendResp(cseq, "200 OK", "Session: " + sessionId + "\r\n", null);
                    } else {
                        sendResp(cseq, "501 Not Implemented", "", null);
                    }
                }
            } catch (IOException ignored) {
            } finally {
                cleanup();
            }
        }

        private void ensureDemandCounted() {
            if (!countedClient) {
                countedClient = true;
                activeClients.incrementAndGet();
                callback.onRtspClientConnected();
            }
        }

        private String buildSdp(String uri) {
            StringBuilder sdp = new StringBuilder();
            sdp.append("v=0\r\n");
            sdp.append("o=- 0 0 IN IP4 0.0.0.0\r\n");
            sdp.append("s=Portal Meeting\r\n");
            sdp.append("c=IN IP4 0.0.0.0\r\n");
            sdp.append("t=0 0\r\n");
            sdp.append("a=control:*\r\n");

            H264Encoder enc = callback.getH264Encoder();
            String sprop = (enc != null) ? enc.getSpropParameterSets() : null;
            sdp.append("m=video 0 RTP/AVP 96\r\n");
            sdp.append("a=rtpmap:96 H264/90000\r\n");
            if (sprop != null) {
                sdp.append("a=fmtp:96 packetization-mode=1;sprop-parameter-sets=").append(sprop).append("\r\n");
            } else {
                sdp.append("a=fmtp:96 packetization-mode=1\r\n");
            }
            sdp.append("a=control:trackID=0\r\n");

            AudioEngine ae = callback.getAudioEngine();
            if (callback.isAudioActive() && ae != null) {
                sdp.append("m=audio 0 RTP/AVP 97\r\n");
                sdp.append("a=rtpmap:97 mpeg4-generic/").append(AudioEngine.SAMPLE_RATE).append("/1\r\n");
                sdp.append("a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=")
                        .append(ae.getAacConfigHex()).append("\r\n");
                sdp.append("a=control:trackID=1\r\n");
            }
            return sdp.toString();
        }

        private String parseTransport(String transport, boolean isAudio) throws IOException {
            if (transport.contains("TCP") || transport.contains("interleaved")) {
                tcpMode = true;
                int ch = isAudio ? 2 : 0;
                int idx = transport.indexOf("interleaved=");
                if (idx >= 0) {
                    String rest = transport.substring(idx + 12);
                    int dash = rest.indexOf('-');
                    if (dash > 0) {
                        try { ch = Integer.parseInt(rest.substring(0, dash).trim()); } catch (Exception ignored) {}
                    }
                }
                if (isAudio) audioCh = ch;
                else videoCh = ch;
                return "RTP/AVP/TCP;unicast;interleaved=" + ch + "-" + (ch + 1);
            } else {
                tcpMode = false;
                if (udpSocket == null) {
                    udpSocket = new DatagramSocket();
                }
                int cPort = isAudio ? 5002 : 5000;
                int idx = transport.indexOf("client_port=");
                if (idx >= 0) {
                    String rest = transport.substring(idx + 12);
                    int dash = rest.indexOf('-');
                    if (dash > 0) {
                        try { cPort = Integer.parseInt(rest.substring(0, dash).trim()); } catch (Exception ignored) {}
                    }
                }
                if (isAudio) clientAudioUdpPort = cPort;
                else clientVideoUdpPort = cPort;
                int localPort = udpSocket.getLocalPort();
                return "RTP/AVP;unicast;client_port=" + cPort + "-" + (cPort + 1)
                        + ";server_port=" + localPort + "-" + (localPort + 1);
            }
        }

        private void sendResp(String cseq, String status, String extraHeaders, String body) throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append("RTSP/1.0 ").append(status).append("\r\n");
            sb.append("CSeq: ").append(cseq).append("\r\n");
            if (extraHeaders != null && !extraHeaders.isEmpty()) {
                sb.append(extraHeaders);
            }
            byte[] bodyBytes = body != null ? body.getBytes(StandardCharsets.US_ASCII) : null;
            if (bodyBytes != null) {
                sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            }
            sb.append("\r\n");
            synchronized (writeLock) {
                out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
                if (bodyBytes != null) out.write(bodyBytes);
                out.flush();
            }
        }

        private void startStreaming() {
            playing = true;
            waitingForKeyFrame = true;
            lastWriteMs = SystemClock.elapsedRealtime();
            if (senderThread == null) {
                senderThread = new Thread(this::senderLoop, "rtsp-tx-" + sessionId);
                senderThread.setDaemon(true);
                senderThread.start();
            }
            if (videoSetup && videoListener == null) {
                H264Encoder enc = callback.getH264Encoder();
                if (enc != null) {
                    videoListener = (nalu, ptsUs, isKey) -> {
                        if (!playing || closed) return;
                        int type = nalu[0] & 0x1F;
                        if (waitingForKeyFrame) {
                            if (type == 7 || type == 8 || type == 5 || isKey) {
                                if (type == 5 || isKey) waitingForKeyFrame = false;
                            } else {
                                return;
                            }
                        }
                        sendH264Nalu(nalu, ptsUs);
                    };
                    enc.addListener(videoListener);
                }
            }
            if (videoSetup) {
                requestKeyFrameDebounced();
            }
            if (audioSetup && audioListener == null) {
                AudioEngine ae = callback.getAudioEngine();
                if (ae != null) {
                    audioListener = (aac, ptsUs) -> {
                        if (!playing || closed) return;
                        sendAacFrame(aac, ptsUs);
                    };
                    ae.addAacListener(audioListener);
                }
            }
        }

        private void senderLoop() {
            try {
                while (running && !closed) {
                    RtpOutbound item = sendQueue.poll(500, TimeUnit.MILLISECONDS);
                    if (item == null) continue;
                    if (tcpMode) {
                        synchronized (writeLock) {
                            out.write(item.pkt);
                        }
                        lastWriteMs = SystemClock.elapsedRealtime();
                    } else if (udpSocket != null && item.udpPort > 0) {
                        InetAddress addr = socket.getInetAddress();
                        udpSocket.send(new DatagramPacket(item.pkt, item.pkt.length, addr, item.udpPort));
                        lastWriteMs = SystemClock.elapsedRealtime();
                    }
                }
            } catch (InterruptedException ignored) {
            } catch (IOException e) {
                closed = true;
            }
        }

        private void sendH264Nalu(byte[] nalu, long ptsUs) {
            long rtpTs = (ptsUs * 90L) / 1000L; // 90 kHz clock
            int naluType = nalu[0] & 0x1F;
            // RFC 6184: SPS (7) and PPS (8) are parameter sets, not the end of an access unit (M=0).
            boolean singleMarker = (naluType != 7 && naluType != 8);
            if (nalu.length <= MAX_RTP_PAYLOAD) {
                enqueueRtpPacket(videoCh, clientVideoUdpPort, 96, singleMarker, ++videoSeq, rtpTs, videoSsrc,
                        nalu, 0, nalu.length, null);
            } else {
                // RFC 6184 FU-A fragmentation
                byte naluHeader = nalu[0];
                byte fuIndicator = (byte) ((naluHeader & 0xE0) | 28);
                int offset = 1;
                int remaining = nalu.length - 1;
                boolean first = true;
                while (remaining > 0) {
                    int chunk = Math.min(remaining, MAX_RTP_PAYLOAD - 2);
                    boolean last = (remaining - chunk) == 0;
                    byte fuHeader = (byte) (naluType | (first ? 0x80 : 0) | (last ? 0x40 : 0));
                    byte[] prefix = new byte[]{fuIndicator, fuHeader};
                    enqueueRtpPacket(videoCh, clientVideoUdpPort, 96, last, ++videoSeq, rtpTs, videoSsrc,
                            nalu, offset, chunk, prefix);
                    offset += chunk;
                    remaining -= chunk;
                    first = false;
                }
            }
        }

        private void sendAacFrame(byte[] aac, long ptsUs) {
            long rtpTs = (ptsUs * AudioEngine.SAMPLE_RATE) / 1_000_000L;
            // RFC 3640 AU-header section: 2 bytes bit-length (16 = 0x0010) + 2 bytes AU-header (size << 3)
            int size = aac.length;
            byte[] auPrefix = new byte[]{
                    0x00, 0x10,
                    (byte) ((size >> 5) & 0xFF),
                    (byte) ((size & 0x1F) << 3)
            };
            enqueueRtpPacket(audioCh, clientAudioUdpPort, 97, true, ++audioSeq, rtpTs, audioSsrc,
                    aac, 0, size, auPrefix);
        }

        private void enqueueRtpPacket(int tcpChannel, int udpPort, int pt, boolean marker,
                                      int seq, long ts, int ssrc,
                                      byte[] payload, int off, int len, byte[] prefix) {
            int prefixLen = (prefix != null) ? prefix.length : 0;
            int rtpLen = 12 + prefixLen + len;
            byte[] pkt = new byte[tcpMode ? (4 + rtpLen) : rtpLen];
            int p = 0;

            if (tcpMode) {
                pkt[p++] = '$';
                pkt[p++] = (byte) tcpChannel;
                pkt[p++] = (byte) ((rtpLen >> 8) & 0xFF);
                pkt[p++] = (byte) (rtpLen & 0xFF);
            }

            pkt[p++] = (byte) 0x80; // V=2
            pkt[p++] = (byte) ((marker ? 0x80 : 0) | (pt & 0x7F));
            pkt[p++] = (byte) ((seq >> 8) & 0xFF);
            pkt[p++] = (byte) (seq & 0xFF);
            pkt[p++] = (byte) ((ts >> 24) & 0xFF);
            pkt[p++] = (byte) ((ts >> 16) & 0xFF);
            pkt[p++] = (byte) ((ts >> 8) & 0xFF);
            pkt[p++] = (byte) (ts & 0xFF);
            pkt[p++] = (byte) ((ssrc >> 24) & 0xFF);
            pkt[p++] = (byte) ((ssrc >> 16) & 0xFF);
            pkt[p++] = (byte) ((ssrc >> 8) & 0xFF);
            pkt[p++] = (byte) (ssrc & 0xFF);

            if (prefix != null) {
                System.arraycopy(prefix, 0, pkt, p, prefixLen);
                p += prefixLen;
            }
            System.arraycopy(payload, off, pkt, p, len);

            // Non-blocking enqueue: drop + debounced keyframe resync for slow client instead of stalling MediaCodec.
            if (!sendQueue.offer(new RtpOutbound(pkt, udpPort))) {
                sendQueue.clear();
                waitingForKeyFrame = true;
                requestKeyFrameDebounced();
            }
        }

        private void requestKeyFrameDebounced() {
            long now = SystemClock.elapsedRealtime();
            if (now - lastKfRequestMs < KEYFRAME_DEBOUNCE_MS) return;
            lastKfRequestMs = now;
            H264Encoder enc = callback.getH264Encoder();
            if (enc != null) enc.requestKeyFrame();
        }

        private void forceClose() {
            closed = true;
            playing = false;
            try { socket.close(); } catch (IOException ignored) {}
        }

        private void cleanup() {
            sessions.remove(this);
            closed = true;
            playing = false;
            H264Encoder enc = callback.getH264Encoder();
            if (enc != null && videoListener != null) enc.removeListener(videoListener);
            AudioEngine ae = callback.getAudioEngine();
            if (ae != null && audioListener != null) ae.removeAacListener(audioListener);
            if (senderThread != null) {
                senderThread.interrupt();
                senderThread = null;
            }
            sendQueue.clear();
            if (udpSocket != null) {
                try { udpSocket.close(); } catch (Throwable ignored) {}
            }
            try { socket.close(); } catch (IOException ignored) {}
            if (countedClient) {
                activeClients.decrementAndGet();
                callback.onRtspClientDisconnected();
            }
        }
    }
}
