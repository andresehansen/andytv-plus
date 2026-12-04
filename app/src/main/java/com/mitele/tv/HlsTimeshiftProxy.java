package com.mitele.tv;

import android.content.Context;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Proxy HTTP local (127.0.0.1) que extiende la ventana DVR de cualquier stream HLS en vivo.
 *
 * Los servidores abiertos argentinos (TN, El Trece, Canal 26, etc.) suelen mantener solo 20-30s
 * en su playlist .m3u8. Este proxy descarga y guarda los segmentos en un buffer circular en caché
 * (hasta 15 minutos / 180 MB) y sirve a ExoPlayer una playlist .m3u8 local creciente, permitiendo
 * pausar, retroceder varios minutos y volver al vivo sin ERROR_CODE_BEHIND_LIVE_WINDOW.
 */
public class HlsTimeshiftProxy {

    private static final String TAG = "AndyTV-DVR";
    private static final long MAX_CACHE_BYTES = 180L * 1024L * 1024L; // 180 MB (~10-15 min HD)
    private static final int MAX_WINDOW_SECONDS = 900; // 15 minutos
    private static final Pattern BANDWIDTH_PATTERN = Pattern.compile("BANDWIDTH=(\\d+)");
    private static final Pattern URI_ATTR_PATTERN = Pattern.compile("URI=\"([^\"]+)\"");

    private static final class CachedSegment {
        final int seq;
        final String remoteUrl;
        final String extinfLine;
        final double durationSec;
        final boolean discontinuityBefore;
        final String keyLine;
        final String mapLine;
        final File file;
        long sizeBytes;
        volatile boolean ready;

        CachedSegment(int seq, String remoteUrl, String extinfLine, double durationSec,
                      boolean discontinuityBefore, String keyLine, String mapLine, File file) {
            this.seq = seq;
            this.remoteUrl = remoteUrl;
            this.extinfLine = extinfLine;
            this.durationSec = durationSec;
            this.discontinuityBefore = discontinuityBefore;
            this.keyLine = keyLine;
            this.mapLine = mapLine;
            this.file = file;
        }
    }

    private final File cacheRoot;
    private final ExecutorService httpPool = Executors.newCachedThreadPool();
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean serverRunning = false;
    private int port = 0;

    private final Object sessionLock = new Object();
    private final AtomicInteger sessionCounter = new AtomicInteger(0);
    private volatile int activeSessionId = 0;
    private Thread pollerThread;

    private volatile String mediaPlaylistUrl = null;
    private volatile Map<String, String> upstreamHeaders = Collections.emptyMap();
    private volatile String userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private volatile int targetDuration = 6;
    private volatile int baseMediaSequence = 0;
    private volatile int nextLocalSeq = 0;
    private volatile long totalCachedBytes = 0L;

    // remoteUrl -> CachedSegment (en orden de llegada)
    private final LinkedHashMap<String, CachedSegment> segmentsByUrl = new LinkedHashMap<>();
    // localSeq -> CachedSegment (para servir /seg/{session}/{seq})
    private final Map<Integer, CachedSegment> segmentsBySeq = new HashMap<>();

    public HlsTimeshiftProxy(Context context) {
        this.cacheRoot = new File(context.getCacheDir(), "andytv_timeshift");
    }

    public synchronized void ensureStarted() throws IOException {
        if (serverRunning && serverSocket != null && !serverSocket.isClosed()) {
            return;
        }
        serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        port = serverSocket.getLocalPort();
        serverRunning = true;
        acceptThread = new Thread(this::acceptLoop, "HlsTimeshift-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.d(TAG, "HlsTimeshiftProxy iniciado en 127.0.0.1:" + port);
    }

    /**
     * Inicia una nueva sesión de Timeshift para un stream HLS.
     * Devuelve la URL local http://127.0.0.1:<port>/live/<session>.m3u8 si el stream es compatible,
     * o null si conviene reproducirlo directo sin proxy.
     */
    public String startSession(String masterOrMediaUrl, Map<String, String> headers, String ua) {
        if (masterOrMediaUrl == null || masterOrMediaUrl.trim().isEmpty()) return null;
        try {
            ensureStarted();
        } catch (IOException e) {
            Log.w(TAG, "No se pudo iniciar servidor local DVR", e);
            return null;
        }

        final int sid = sessionCounter.incrementAndGet();
        stopCurrentSessionInternal(sid);

        final Map<String, String> reqHeaders = headers != null ? new HashMap<>(headers) : new HashMap<>();
        final String effectiveUa = (ua != null && !ua.trim().isEmpty()) ? ua.trim() : this.userAgent;

        try {
            // Resolver master playlist -> mejor variante media playlist (hasta 1800kbps..max)
            String resolvedMediaUrl = resolveToMediaPlaylist(masterOrMediaUrl.trim(), reqHeaders, effectiveUa);
            if (resolvedMediaUrl == null) {
                return null;
            }
            if (sid != activeSessionId) return null;

            synchronized (sessionLock) {
                this.mediaPlaylistUrl = resolvedMediaUrl;
                this.upstreamHeaders = reqHeaders;
                this.userAgent = effectiveUa;
            }

            // Descargar primera tanda de segmentos antes de entregar la playlist a ExoPlayer
            boolean seeded = pollOnce(sid, true);
            if (!seeded || sid != activeSessionId) {
                return null;
            }

            // Iniciar hilo de sondeo continuo en segundo plano
            pollerThread = new Thread(() -> pollLoop(sid), "HlsTimeshift-Poll-" + sid);
            pollerThread.setDaemon(true);
            pollerThread.start();

            String localUrl = "http://127.0.0.1:" + port + "/live/" + sid + ".m3u8";
            Log.d(TAG, "Sesión DVR #" + sid + " lista: " + localUrl + " -> " + resolvedMediaUrl);
            return localUrl;
        } catch (Throwable t) {
            Log.w(TAG, "Fallback a HLS directo (error iniciando DVR): " + t.getMessage());
            return null;
        }
    }

    public void stopSession() {
        int nextId = sessionCounter.incrementAndGet();
        stopCurrentSessionInternal(nextId);
    }

    private void stopCurrentSessionInternal(int newActiveSessionId) {
        activeSessionId = newActiveSessionId;
        if (pollerThread != null) {
            pollerThread.interrupt();
            pollerThread = null;
        }
        synchronized (sessionLock) {
            segmentsByUrl.clear();
            segmentsBySeq.clear();
            totalCachedBytes = 0L;
            baseMediaSequence = 0;
            nextLocalSeq = 0;
            mediaPlaylistUrl = null;
        }
        clearCacheDir();
    }

    public void shutdown() {
        stopSession();
        serverRunning = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Throwable ignored) {}
            serverSocket = null;
        }
        httpPool.shutdownNow();
    }

    private void clearCacheDir() {
        try {
            if (cacheRoot.exists()) {
                File[] files = cacheRoot.listFiles();
                if (files != null) {
                    for (File f : files) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            } else {
                //noinspection ResultOfMethodCallIgnored
                cacheRoot.mkdirs();
            }
        } catch (Throwable ignored) {}
    }

    private String resolveToMediaPlaylist(String rawUrl, Map<String, String> headers, String ua) throws IOException {
        FetchResult res = fetchText(rawUrl, headers, ua);
        if (res == null || res.body == null || !res.body.contains("#EXTM3U")) {
            return null;
        }
        // Si ya es una media playlist (tiene #EXTINF), usarla directamente
        if (res.body.contains("#EXTINF:")) {
            return res.finalUrl;
        }
        // Si tiene audio separado (#EXT-X-MEDIA:TYPE=AUDIO), preferir reproducción directa en ExoPlayer
        // para no perder pista de audio independiente
        if (res.body.contains("#EXT-X-MEDIA:") && res.body.contains("TYPE=AUDIO") && res.body.contains("URI=")) {
            Log.d(TAG, "Master HLS con pista de audio separada; usando ExoPlayer directo");
            return null;
        }
        // Master playlist con audio muxed: elegir la mejor variante disponible
        String[] lines = res.body.split("\\r?\\n");
        String bestUrl = null;
        long bestBw = -1;
        long pendingBw = -1;
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingBw = 0;
                Matcher m = BANDWIDTH_PATTERN.matcher(line);
                if (m.find()) {
                    try { pendingBw = Long.parseLong(m.group(1)); } catch (Throwable ignored) {}
                }
            } else if (!line.isEmpty() && !line.startsWith("#") && pendingBw >= 0) {
                String candidate = resolveRelativeUrl(res.finalUrl, line);
                if (candidate != null && pendingBw >= bestBw) {
                    bestBw = pendingBw;
                    bestUrl = candidate;
                }
                pendingBw = -1;
            }
        }
        return bestUrl;
    }

    private void pollLoop(int sid) {
        while (serverRunning && sid == activeSessionId) {
            try {
                long sleepMs = Math.max(1500L, Math.min(3500L, (targetDuration * 1000L) / 2L));
                Thread.sleep(sleepMs);
                if (sid != activeSessionId) break;
                pollOnce(sid, false);
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                Log.w(TAG, "Error en pollLoop DVR: " + t.getMessage());
                try { Thread.sleep(2000L); } catch (InterruptedException ignored) { break; }
            }
        }
    }

    private boolean pollOnce(int sid, boolean isInitial) {
        String url = this.mediaPlaylistUrl;
        if (url == null || sid != activeSessionId) return false;
        try {
            FetchResult res = fetchText(url, upstreamHeaders, userAgent);
            if (res == null || res.body == null || !res.body.contains("#EXTINF:")) {
                return false;
            }
            String[] lines = res.body.split("\\r?\\n");
            int parsedTargetDur = targetDuration;
            String currentKeyLine = null;
            String currentMapLine = null;
            boolean pendingDiscontinuity = false;
            String pendingExtinf = null;
            double pendingDuration = 4.0;

            List<CachedSegment> newlyDiscovered = new ArrayList<>();

            for (String rawLine : lines) {
                String line = rawLine.trim();
                if (line.isEmpty()) continue;

                if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                    try {
                        parsedTargetDur = Math.max(2, (int) Math.ceil(Double.parseDouble(line.substring(22).trim())));
                    } catch (Throwable ignored) {}
                } else if (line.startsWith("#EXT-X-KEY:")) {
                    currentKeyLine = rewriteUriAttribute(line, res.finalUrl);
                } else if (line.startsWith("#EXT-X-MAP:")) {
                    currentMapLine = rewriteUriAttribute(line, res.finalUrl);
                } else if (line.equals("#EXT-X-DISCONTINUITY")) {
                    pendingDiscontinuity = true;
                } else if (line.startsWith("#EXTINF:")) {
                    pendingExtinf = line;
                    try {
                        int comma = line.indexOf(',');
                        String num = comma > 8 ? line.substring(8, comma).trim() : line.substring(8).trim();
                        pendingDuration = Math.max(0.5, Double.parseDouble(num));
                    } catch (Throwable ignored) {
                        pendingDuration = 4.0;
                    }
                } else if (!line.startsWith("#") && pendingExtinf != null) {
                    String segUrl = resolveRelativeUrl(res.finalUrl, line);
                    if (segUrl != null) {
                        synchronized (sessionLock) {
                            if (sid != activeSessionId) return false;
                            if (!segmentsByUrl.containsKey(segUrl)) {
                                int seq = nextLocalSeq++;
                                if (!cacheRoot.exists()) {
                                    //noinspection ResultOfMethodCallIgnored
                                    cacheRoot.mkdirs();
                                }
                                File segFile = new File(cacheRoot, "s" + sid + "_" + seq + ".ts");
                                CachedSegment seg = new CachedSegment(
                                    seq, segUrl, pendingExtinf, pendingDuration,
                                    pendingDiscontinuity, currentKeyLine, currentMapLine, segFile
                                );
                                segmentsByUrl.put(segUrl, seg);
                                segmentsBySeq.put(seq, seg);
                                newlyDiscovered.add(seg);
                            }
                        }
                    }
                    pendingExtinf = null;
                    pendingDiscontinuity = false;
                }
            }

            targetDuration = parsedTargetDur;

            // En el arranque inicial, descargar los últimos 3 segmentos primero para arranque ultrarrápido
            if (isInitial && newlyDiscovered.size() > 3) {
                int startIdx = newlyDiscovered.size() - 3;
                for (int i = startIdx; i < newlyDiscovered.size(); i++) {
                    if (sid != activeSessionId) return false;
                    downloadSegment(sid, newlyDiscovered.get(i));
                }
                // Descargar el resto en segundo plano
                for (int i = startIdx - 1; i >= 0; i--) {
                    final CachedSegment older = newlyDiscovered.get(i);
                    httpPool.execute(() -> downloadSegment(sid, older));
                }
            } else {
                for (CachedSegment seg : newlyDiscovered) {
                    if (sid != activeSessionId) return false;
                    downloadSegment(sid, seg);
                }
            }

            pruneOldSegmentsIfNeeded();

            synchronized (sessionLock) {
                for (CachedSegment s : segmentsByUrl.values()) {
                    if (s.ready) return true;
                }
            }
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "pollOnce fallo: " + t.getMessage());
            return false;
        }
    }

    private void downloadSegment(int sid, CachedSegment seg) {
        if (sid != activeSessionId || seg.ready) return;
        HttpURLConnection conn = null;
        try {
            conn = openConnection(seg.remoteUrl, upstreamHeaders, userAgent, 6000, 8000);
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                File tmp = new File(seg.file.getAbsolutePath() + ".tmp");
                long written = 0L;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384);
                     OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (sid != activeSessionId) {
                            //noinspection ResultOfMethodCallIgnored
                            tmp.delete();
                            return;
                        }
                        out.write(buf, 0, n);
                        written += n;
                    }
                }
                if (written > 0 && sid == activeSessionId) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.renameTo(seg.file);
                    synchronized (sessionLock) {
                        seg.sizeBytes = written;
                        seg.ready = true;
                        totalCachedBytes += written;
                    }
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error descargando segmento #" + seg.seq + ": " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void pruneOldSegmentsIfNeeded() {
        synchronized (sessionLock) {
            double totalDur = 0.0;
            for (CachedSegment s : segmentsByUrl.values()) {
                totalDur += s.durationSec;
            }
            Iterator<Map.Entry<String, CachedSegment>> it = segmentsByUrl.entrySet().iterator();
            while (it.hasNext() && (totalCachedBytes > MAX_CACHE_BYTES || totalDur > MAX_WINDOW_SECONDS) && segmentsByUrl.size() > 6) {
                CachedSegment oldest = it.next().getValue();
                it.remove();
                segmentsBySeq.remove(oldest.seq);
                totalCachedBytes = Math.max(0L, totalCachedBytes - oldest.sizeBytes);
                totalDur -= oldest.durationSec;
                baseMediaSequence = oldest.seq + 1;
                try {
                    //noinspection ResultOfMethodCallIgnored
                    oldest.file.delete();
                } catch (Throwable ignored) {}
            }
        }
    }

    private String buildLocalPlaylist(int sid) {
        StringBuilder sb = new StringBuilder();
        synchronized (sessionLock) {
            if (sid != activeSessionId) return null;
            List<CachedSegment> readyList = new ArrayList<>();
            for (CachedSegment s : segmentsByUrl.values()) {
                if (s.ready && s.file.exists()) {
                    readyList.add(s);
                }
            }
            if (readyList.isEmpty()) return null;

            int firstSeq = readyList.get(0).seq;
            sb.append("#EXTM3U\n");
            sb.append("#EXT-X-VERSION:3\n");
            sb.append("#EXT-X-TARGETDURATION:").append(Math.max(2, targetDuration)).append("\n");
            sb.append("#EXT-X-MEDIA-SEQUENCE:").append(firstSeq).append("\n");

            String lastKey = null;
            String lastMap = null;
            for (CachedSegment s : readyList) {
                if (s.discontinuityBefore) {
                    sb.append("#EXT-X-DISCONTINUITY\n");
                }
                if (s.keyLine != null && !s.keyLine.equals(lastKey)) {
                    sb.append(s.keyLine).append("\n");
                    lastKey = s.keyLine;
                }
                if (s.mapLine != null && !s.mapLine.equals(lastMap)) {
                    sb.append(s.mapLine).append("\n");
                    lastMap = s.mapLine;
                }
                sb.append(s.extinfLine).append("\n");
                sb.append("/seg/").append(sid).append("/").append(s.seq).append(".ts\n");
            }
        }
        return sb.toString();
    }

    private void acceptLoop() {
        while (serverRunning && serverSocket != null && !serverSocket.isClosed()) {
            try {
                Socket client = serverSocket.accept();
                httpPool.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (serverRunning) {
                    Log.w(TAG, "acceptLoop error: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(8000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            String requestLine = reader.readLine();
            if (requestLine == null) return;
            // Consumir resto de headers HTTP
            String hdr;
            while ((hdr = reader.readLine()) != null && !hdr.isEmpty()) {
                // noop
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            OutputStream out = s.getOutputStream();

            if (path.startsWith("/live/") && path.endsWith(".m3u8")) {
                String idStr = path.substring(6, path.length() - 5);
                int sid = Integer.parseInt(idStr);
                String playlist = buildLocalPlaylist(sid);
                if (playlist == null) {
                    writeStatus(out, 404, "Not Found");
                    return;
                }
                byte[] bytes = playlist.getBytes(StandardCharsets.UTF_8);
                writeResponseHeaders(out, 200, "application/vnd.apple.mpegurl", bytes.length);
                out.write(bytes);
                out.flush();
            } else if (path.startsWith("/seg/") && path.endsWith(".ts")) {
                String rest = path.substring(5, path.length() - 3);
                int slash = rest.indexOf('/');
                if (slash <= 0) {
                    writeStatus(out, 400, "Bad Request");
                    return;
                }
                int sid = Integer.parseInt(rest.substring(0, slash));
                int seq = Integer.parseInt(rest.substring(slash + 1));
                CachedSegment seg;
                synchronized (sessionLock) {
                    seg = (sid == activeSessionId) ? segmentsBySeq.get(seq) : null;
                }
                if (seg == null || !seg.ready || !seg.file.exists()) {
                    writeStatus(out, 404, "Not Found");
                    return;
                }
                long len = seg.file.length();
                writeResponseHeaders(out, 200, "video/MP2T", len);
                try (InputStream fis = new BufferedInputStream(new FileInputStream(seg.file), 16384)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = fis.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                }
                out.flush();
            } else {
                writeStatus(out, 404, "Not Found");
            }
        } catch (Throwable ignored) {}
    }

    private void writeResponseHeaders(OutputStream out, int code, String contentType, long contentLength) throws IOException {
        String headers = "HTTP/1.1 " + code + " OK\r\n"
            + "Content-Type: " + contentType + "\r\n"
            + "Content-Length: " + contentLength + "\r\n"
            + "Cache-Control: no-store\r\n"
            + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
    }

    private void writeStatus(OutputStream out, int code, String msg) throws IOException {
        String resp = "HTTP/1.1 " + code + " " + msg + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static final class FetchResult {
        final String finalUrl;
        final String body;
        FetchResult(String finalUrl, String body) {
            this.finalUrl = finalUrl;
            this.body = body;
        }
    }

    private FetchResult fetchText(String rawUrl, Map<String, String> headers, String ua) throws IOException {
        HttpURLConnection conn = openConnection(rawUrl, headers, ua, 6000, 8000);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            String finalUrl = conn.getURL().toString();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (InputStream in = new BufferedInputStream(conn.getInputStream())) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    baos.write(buf, 0, n);
                }
            }
            return new FetchResult(finalUrl, new String(baos.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            conn.disconnect();
        }
    }

    private HttpURLConnection openConnection(String rawUrl, Map<String, String> headers, String ua,
                                             int connectMs, int readMs) throws IOException {
        String current = rawUrl;
        for (int redirects = 0; redirects < 5; redirects++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestProperty("User-Agent", ua);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null && !"user-agent".equalsIgnoreCase(e.getKey())) {
                        conn.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new IOException("Redirect sin Location");
                current = resolveRelativeUrl(current, loc);
                if (current == null) throw new IOException("Redirect URL inválida");
                continue;
            }
            return conn;
        }
        throw new IOException("Demasiadas redirecciones");
    }

    private String resolveRelativeUrl(String baseUrl, String target) {
        try {
            return new URL(new URL(baseUrl), target).toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private String rewriteUriAttribute(String line, String baseUrl) {
        Matcher m = URI_ATTR_PATTERN.matcher(line);
        if (!m.find()) return line;
        String orig = m.group(1);
        String abs = resolveRelativeUrl(baseUrl, orig);
        if (abs == null) return line;
        return line.substring(0, m.start(1)) + abs + line.substring(m.end(1));
    }
}
