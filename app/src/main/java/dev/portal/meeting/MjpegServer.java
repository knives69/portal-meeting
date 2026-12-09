package dev.portal.meeting;

import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * HTTP Server on :8080 — 100% drop-in compatible with PortalCam v1 / IP Webcam (/video, /shot.jpg),
 * plus live /audio.wav PCM stream, /status JSON telemetry, /api/config control API, and
 * a full browser control panel at / (ideal for Portal TV without touchscreen).
 */
public class MjpegServer {
    private static final String TAG = "PortalMeeting_HTTP";
    private static final String BOUNDARY = "portalframe";
    private static final int MAX_SHORT_CLIENTS = 12;
    private static final int MAX_VIDEO_CLIENTS = 4;
    private static final int MAX_AUDIO_CLIENTS = 4;
    private static final long STREAM_IDLE_TIMEOUT_MS = 30_000L;
    private static final int MAX_HEADER_LINE = 2048;
    private static final int MAX_HEADERS = 32;

    public interface Controller {
        void onHttpVideoDemand(boolean active);
        void onHttpAudioDemand(boolean active);
        void touchShotDemand();
        String getStatusJson();
        String applyConfigParams(Map<String, String> params);
        AudioEngine getAudioEngine();
        String getApiToken();
    }

    private final int port;
    private final FrameHolder frames;
    private final Controller controller;
    private final AtomicInteger mjpegClients = new AtomicInteger(0);
    private final AtomicInteger audioClients = new AtomicInteger(0);
    private final Semaphore shortSlots = new Semaphore(MAX_SHORT_CLIENTS);
    private final Semaphore videoSlots = new Semaphore(MAX_VIDEO_CLIENTS);
    private final Semaphore audioSlots = new Semaphore(MAX_AUDIO_CLIENTS);

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public MjpegServer(int port, FrameHolder frames, Controller controller) {
        this.port = port;
        this.frames = frames;
        this.controller = controller;
    }

    public int getMjpegClientCount() {
        return mjpegClients.get();
    }

    public int getAudioClientCount() {
        return audioClients.get();
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(port));
        running = true;
        acceptThread = new Thread(this::acceptLoop, "http-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "HTTP server listening on :" + port);
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                if (!shortSlots.tryAcquire()) {
                    try {
                        s.getOutputStream().write("HTTP/1.0 503 Service Unavailable\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    } catch (IOException ignored) {}
                    try { s.close(); } catch (IOException ignored) {}
                    continue;
                }
                Thread t = new Thread(() -> handle(s), "http-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept error: " + e);
            }
        }
    }

    private void handle(Socket socket) {
        boolean holdingShort = true;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(10_000);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 4096);
            String requestLine = readLineBounded(in, MAX_HEADER_LINE);
            if (requestLine == null) return;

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

            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);
            if (!isValidHost(headers.get("host"))) {
                serveError(out, "403 Forbidden", "{\"ok\":false,\"error\":\"Invalid Host\"}");
                return;
            }

            String method = "GET";
            String rawPath = "/";
            String[] parts = requestLine.split(" ");
            if (parts.length >= 1 && !parts[0].isEmpty()) method = parts[0].trim().toUpperCase(Locale.US);
            if (parts.length >= 2) rawPath = parts[1];

            String path = rawPath;
            String query = "";
            int qIdx = rawPath.indexOf('?');
            if (qIdx >= 0) {
                path = rawPath.substring(0, qIdx);
                query = rawPath.substring(qIdx + 1);
            }

            if ("/video".equals(path) || "/videofeed".equals(path)) {
                shortSlots.release();
                holdingShort = false;
                if (!videoSlots.tryAcquire()) {
                    serveError(out, "503 Service Unavailable", "{\"ok\":false,\"error\":\"Too many video clients\"}");
                    return;
                }
                try {
                    serveMjpeg(out);
                } finally {
                    videoSlots.release();
                }
            } else if (path.startsWith("/shot") || path.startsWith("/photo")) {
                shortSlots.release();
                holdingShort = false;
                if (!videoSlots.tryAcquire()) {
                    serveError(out, "503 Service Unavailable", "{\"ok\":false,\"error\":\"Too many video clients\"}");
                    return;
                }
                try {
                    serveShot(out);
                } finally {
                    videoSlots.release();
                }
            } else if ("/audio.wav".equals(path) || "/audio".equals(path)) {
                shortSlots.release();
                holdingShort = false;
                if (!audioSlots.tryAcquire()) {
                    serveError(out, "503 Service Unavailable", "{\"ok\":false,\"error\":\"Too many audio clients\"}");
                    return;
                }
                try {
                    serveAudioWav(out);
                } finally {
                    audioSlots.release();
                }
            } else if ("/status".equals(path) || "/api/status".equals(path)) {
                serveJson(out, controller.getStatusJson());
            } else if ("/api/config".equals(path)) {
                String expectedToken = controller.getApiToken();
                if (!"POST".equals(method)) {
                    serveError(out, "405 Method Not Allowed", "{\"ok\":false,\"error\":\"POST required\"}");
                } else if (!"1".equals(headers.get("x-portal-request"))
                        || expectedToken == null || !expectedToken.equals(headers.get("x-portal-token"))) {
                    serveError(out, "403 Forbidden", "{\"ok\":false,\"error\":\"Invalid or missing token\"}");
                } else {
                    serveJson(out, controller.applyConfigParams(parseQuery(query)));
                }
            } else {
                serveIndex(out);
            }
        } catch (IOException ignored) {
        } finally {
            if (holdingShort) shortSlots.release();
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private static boolean isValidHost(String host) {
        if (host == null || host.isEmpty()) return true;
        String h = host.trim().toLowerCase(Locale.US);
        if (h.startsWith("[")) {
            int close = h.indexOf(']');
            if (close < 0) return false;
            String inside = h.substring(1, close);
            return inside.matches("[0-9a-f:]+");
        }
        int colon = h.lastIndexOf(':');
        if (colon > 0) h = h.substring(0, colon);
        if ("localhost".equals(h)) return true;
        if (h.endsWith(".local") && h.matches("[a-z0-9.-]+")) return true;
        return h.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }

    private static String readLineBounded(InputStream in, int maxLen) throws IOException {
        StringBuilder sb = new StringBuilder(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b == '\r') continue;
            if (sb.length() >= maxLen) {
                throw new IOException("Header line too long");
            }
            sb.append((char) b);
        }
        if (b == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static void serveError(OutputStream out, String status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String header =
                "HTTP/1.0 " + status + "\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private void serveMjpeg(OutputStream out) throws IOException {
        mjpegClients.incrementAndGet();
        controller.onHttpVideoDemand(true);
        try {
            String header =
                    "HTTP/1.0 200 OK\r\n" +
                    "Connection: close\r\n" +
                    "Cache-Control: no-cache, private\r\n" +
                    "Pragma: no-cache\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=" + BOUNDARY + "\r\n\r\n";
            out.write(header.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            long lastSeq = -1;
            long lastFrameMs = SystemClock.elapsedRealtime();
            while (running) {
                FrameHolder.Frame f = frames.awaitNewer(lastSeq, 4000);
                if (f == null) {
                    if (SystemClock.elapsedRealtime() - lastFrameMs > STREAM_IDLE_TIMEOUT_MS) break;
                    continue;
                }
                lastFrameMs = SystemClock.elapsedRealtime();
                lastSeq = f.seq;
                String part =
                        "--" + BOUNDARY + "\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: " + f.data.length + "\r\n\r\n";
                out.write(part.getBytes(StandardCharsets.US_ASCII));
                out.write(f.data);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        } finally {
            if (mjpegClients.decrementAndGet() <= 0) {
                controller.onHttpVideoDemand(false);
            }
        }
    }

    private void serveShot(OutputStream out) throws IOException {
        controller.touchShotDemand();
        FrameHolder.Frame f = frames.latest();
        if (f == null) {
            // Wait up to 2.5s on cold start so OBS/portalcam.html gets first frame smoothly.
            f = frames.awaitNewer(-1, 2500);
        }
        if (f == null) {
            out.write("HTTP/1.0 503 Service Unavailable\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return;
        }
        String header =
                "HTTP/1.0 200 OK\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-cache, private\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: " + f.data.length + "\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(f.data);
        out.flush();
    }

    private void serveAudioWav(OutputStream out) throws IOException {
        AudioEngine ae = controller.getAudioEngine();
        if (ae == null) {
            out.write("HTTP/1.0 503 Service Unavailable\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return;
        }
        audioClients.incrementAndGet();
        controller.onHttpAudioDemand(true);

        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(32);
        final AudioEngine.PcmListener listener = (data, len) -> {
            if (!queue.offer(data)) {
                queue.poll();
                queue.offer(data);
            }
        };

        try {
            ae.addPcmListener(listener);
            String header =
                    "HTTP/1.0 200 OK\r\n" +
                    "Connection: close\r\n" +
                    "Cache-Control: no-cache, private\r\n" +
                    "Content-Type: audio/wav\r\n\r\n";
            out.write(header.getBytes(StandardCharsets.US_ASCII));
            out.write(buildStreamingWavHeader(AudioEngine.SAMPLE_RATE, AudioEngine.CHANNELS, 16));
            out.flush();

            long lastChunkMs = SystemClock.elapsedRealtime();
            while (running) {
                byte[] chunk;
                try {
                    chunk = queue.poll(3000, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    break;
                }
                if (chunk == null) {
                    if (!ae.isCapturing() || (SystemClock.elapsedRealtime() - lastChunkMs > STREAM_IDLE_TIMEOUT_MS)) {
                        break;
                    }
                    continue;
                }
                lastChunkMs = SystemClock.elapsedRealtime();
                out.write(chunk);
                out.flush();
            }
        } finally {
            ae.removePcmListener(listener);
            if (audioClients.decrementAndGet() <= 0) {
                controller.onHttpAudioDemand(false);
            }
        }
    }

    private static byte[] buildStreamingWavHeader(int sampleRate, int channels, int bitsPerSample) {
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);
        byte[] h = new byte[44];
        // RIFF chunk with unknown/streaming size (0x7FFFFFFF)
        h[0] = 'R'; h[1] = 'I'; h[2] = 'F'; h[3] = 'F';
        writeLe32(h, 4, 0x7FFFFFFF);
        h[8] = 'W'; h[9] = 'A'; h[10] = 'V'; h[11] = 'E';
        h[12] = 'f'; h[13] = 'm'; h[14] = 't'; h[15] = ' ';
        writeLe32(h, 16, 16); // PCM fmt chunk size
        writeLe16(h, 20, 1);  // PCM format
        writeLe16(h, 22, channels);
        writeLe32(h, 24, sampleRate);
        writeLe32(h, 28, byteRate);
        writeLe16(h, 32, blockAlign);
        writeLe16(h, 34, bitsPerSample);
        h[36] = 'd'; h[37] = 'a'; h[38] = 't'; h[39] = 'a';
        writeLe32(h, 40, 0x7FFFFFFF);
        return h;
    }

    private static void writeLe16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static void writeLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private void serveJson(OutputStream out, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String header =
                "HTTP/1.0 200 OK\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private void serveIndex(OutputStream out) throws IOException {
        String html = "<!doctype html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>Portal Meeting</title>"
                + "<style>"
                + "body{margin:0;padding:20px;background:#0f1117;color:#e8eaed;font-family:system-ui,sans-serif;max-width:960px;margin:auto}"
                + "h1{margin:0 0 4px;font-size:22px}.sub{color:#9aa0a6;font-size:13px;margin-bottom:16px}"
                + ".card{background:#171b24;border:1px solid #262c3a;border-radius:12px;padding:16px;margin-bottom:14px}"
                + ".row{display:flex;flex-wrap:wrap;gap:8px;align-items:center;margin-top:8px}"
                + "button{background:#2a3142;color:#fff;border:1px solid #3c465c;border-radius:8px;padding:8px 14px;cursor:pointer;font-weight:600}"
                + "button.on{background:#1a73e8;border-color:#4285f4}"
                + "code{background:#0b0e14;padding:3px 7px;border-radius:5px;color:#8ab4f8}"
                + "img{width:100%;border-radius:8px;background:#000;display:block}"
                + "#bar{height:8px;background:#262c3a;border-radius:4px;overflow:hidden;width:160px;display:inline-block;vertical-align:middle}"
                + "#fill{height:100%;background:#34a853;width:0%}"
                + "</style></head><body>"
                + "<h1>Portal Meeting</h1>"
                + "<div class='sub'>Zero-root AI Webcam · H.264 Hardware RTSP + MJPEG + Portal Microphone</div>"
                + "<div class='card'><img id='vid' src='/video' alt='Live Stream'></div>"
                + "<div class='card'>"
                + "<div><b>Stream Profile (Smart Camera AI Tracking):</b> <span id='st'>loading...</span></div>"
                + "<div class='row'>"
                + "<button id='p_hq' onclick=\"cfg('profile=720p_hq')\">720p HQ (6 Mbps)</button>"
                + "<button id='p_std' onclick=\"cfg('profile=720p_std')\">720p Balanced (3.5 Mbps)</button>"
                + "<button id='p_low' onclick=\"cfg('profile=480p_low')\">480p Low-BW (1.5 Mbps)</button>"
                + "</div>"
                + "<div class='row'>"
                + "<button id='b_aud' onclick='toggleAudio()'>Mic: ON</button>"
                + "<button id='b_aec' onclick='toggleAec()'>Mic Mode: AEC</button>"
                + "<button id='b_alw' onclick='toggleAlways()'>Mode: On-Demand</button>"
                + "<span>Mic RMS:</span><div id='bar'><div id='fill'></div></div> <span id='rms'>0</span>"
                + "</div>"
                + "<div class='row' style='margin-top:10px'><b>Virtual Background:</b></div>"
                + "<div class='row' id='bgrow'></div>"
                + "<div class='row' style='margin-top:12px'><audio controls src='/audio.wav' preload='none'></audio></div>"
                + "</div>"
                + "<div class='card'>"
                + "<div><b>OBS / VLC / TeamViewer / Zoom Endpoints:</b></div>"
                + "<div class='row'>RTSP (H.264 + AAC): <code id='rtsp'></code></div>"
                + "<div class='row'>MJPEG: <code>/video</code> · Snapshot: <code>/shot.jpg</code> · Audio WAV: <code>/audio.wav</code> · JSON: <code>/status</code></div>"
                + "</div>"
                + "<script>"
                + "var cur={};"
                + "var TOKEN='" + (controller.getApiToken() != null ? controller.getApiToken() : "") + "';"
                + "var bgs=[['off','Off'],['blur','Blur'],['bg_01','Modern Office'],['bg_02','TV Studio'],['bg_03','Toy Story'],['bg_04','Incredibles'],['bg_05','Simpsons'],['bg_06','Office'],['bg_07','War Room'],['bg_08','Home Studio'],['bg_09','Up House'],['bg_10','TARDIS'],['dyn_01','Neon Grid'],['dyn_02','Aurora'],['dyn_03','Bokeh Studio'],['dyn_04','Studio Wave']];"
                + "document.getElementById('bgrow').innerHTML=bgs.map(b=>\"<button id='bg_\"+b[0]+\"' onclick=\\\"cfg('bg=\"+b[0]+\"')\\\">\"+b[1]+\"</button>\").join('');"
                + "document.getElementById('rtsp').textContent='rtsp://'+location.hostname+':8554/stream';"
                + "function cfg(q){fetch('/api/config?'+q,{method:'POST',headers:{'X-Portal-Request':'1','X-Portal-Token':TOKEN}}).then(r=>r.json()).then(render);}"
                + "function toggleAudio(){cfg('audio='+(!cur.audioEnabled));}"
                + "function toggleAec(){cfg('aec='+(!cur.audioAec));}"
                + "function toggleAlways(){cfg('alwaysOn='+(!cur.alwaysOn));}"
                + "function render(s){cur=s;"
                + "document.getElementById('st').textContent=s.profileLabel+' · '+s.width+'x'+s.height+' · '+s.fps+' fps · BG:'+(s.bgLabel||'Off')+' · clients(rtsp='+s.rtspClients+',http='+s.httpClients+')'+(s.cameraOpen?' · LIVE':' · STANDBY');"
                + "document.getElementById('p_hq').className=s.profile==='720p_hq'?'on':'';"
                + "document.getElementById('p_std').className=s.profile==='720p_std'?'on':'';"
                + "document.getElementById('p_low').className=s.profile==='480p_low'?'on':'';"
                + "bgs.forEach(b=>{var el=document.getElementById('bg_'+b[0]);if(el)el.className=(s.bgMode===b[0])?'on':'';});"
                + "document.getElementById('b_aud').className=s.audioEnabled?'on':'';"
                + "document.getElementById('b_aud').textContent='Mic: '+(s.audioEnabled?'ON':'OFF');"
                + "document.getElementById('b_aec').className=s.audioAec?'on':'';"
                + "document.getElementById('b_aec').textContent='Mic Mode: '+(s.audioAec?'AEC Call':'Raw MIC');"
                + "document.getElementById('b_alw').className=s.alwaysOn?'on':'';"
                + "document.getElementById('b_alw').textContent='Mode: '+(s.alwaysOn?'Always-On':'On-Demand');"
                + "var pct=Math.min(100,Math.round((s.micRms||0)/40));"
                + "document.getElementById('fill').style.width=pct+'%';"
                + "document.getElementById('rms').textContent=s.micRms||0;}"
                + "function poll(){fetch('/status').then(r=>r.json()).then(render).catch(()=>{});}"
                + "poll();setInterval(poll,1500);"
                + "</script></body></html>";
        byte[] b = html.getBytes(StandardCharsets.UTF_8);
        String header =
                "HTTP/1.0 200 OK\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-store\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> map = new HashMap<>();
        if (q == null || q.isEmpty()) return map;
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    map.put(k, v);
                } catch (Exception ignored) {}
            }
        }
        return map;
    }

    /** Thread-safe holder for the latest encoded JPEG frame. */
    public static class FrameHolder {
        public static class Frame {
            public final byte[] data;
            public final long seq;
            Frame(byte[] data, long seq) { this.data = data; this.seq = seq; }
        }

        private byte[] latest;
        private long seq = 0;

        public synchronized void put(byte[] jpeg) {
            latest = jpeg;
            seq++;
            notifyAll();
        }

        public synchronized void clear() {
            latest = null;
        }

        public synchronized Frame latest() {
            return latest == null ? null : new Frame(latest, seq);
        }

        public synchronized Frame awaitNewer(long afterSeq, long timeoutMs) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (seq <= afterSeq || latest == null) {
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0) return null;
                try { wait(wait); } catch (InterruptedException e) { return null; }
            }
            return new Frame(latest, seq);
        }
    }
}
