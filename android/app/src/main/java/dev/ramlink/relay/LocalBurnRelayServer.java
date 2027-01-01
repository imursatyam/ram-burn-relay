package dev.ramlink.relay;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight embedded in-RAM Burn Relay HTTP server (zero disk writes).
 * Supports GET /health, POST /upload, GET /v/<token>, DELETE /d/<delete_token>.
 */
public final class LocalBurnRelayServer {
    public static final int DEFAULT_PORT = 8788;
    private static final int MAX_ITEM_BYTES = 64 * 1024 * 1024;
    private static final int MAX_TOTAL_BYTES = 128 * 1024 * 1024;

    private static final class Entry {
        final String viewToken;
        final String deleteToken;
        final byte[] data;
        final String mimeType;
        final String filename;
        final long expiresAtMs;
        int remainingViews;

        Entry(String viewToken, String deleteToken, byte[] data, String mimeType, String filename, int maxViews, long expiresAtMs) {
            this.viewToken = viewToken;
            this.deleteToken = deleteToken;
            this.data = data;
            this.mimeType = mimeType;
            this.filename = filename;
            this.remainingViews = maxViews;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final SecureRandom rng = new SecureRandom();
    private final Map<String, Entry> byView = new HashMap<>();
    private final Map<String, String> viewByDelete = new HashMap<>();
    private ServerSocket serverSocket;
    private ExecutorService workers;
    private volatile boolean running = false;
    private int boundPort = DEFAULT_PORT;

    public synchronized String start(int port) throws IOException {
        if (running) {
            return getLanUrl();
        }
        try {
            serverSocket = new ServerSocket(port);
        } catch (IOException e) {
            serverSocket = new ServerSocket(0);
        }
        boundPort = serverSocket.getLocalPort();
        running = true;
        workers = Executors.newCachedThreadPool();

        Thread acceptThread = new Thread(this::acceptLoop, "BurnRelay-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return getLanUrl();
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        synchronized (this) {
            byView.clear();
            viewByDelete.clear();
        }
    }

    public boolean isRunning() {
        return running;
    }

    public String getLocalUrl() {
        return "http://127.0.0.1:" + boundPort;
    }

    public String getLanUrl() {
        String ip = detectLanIp();
        if (ip != null && !ip.isEmpty()) {
            return "http://" + ip + ":" + boundPort;
        }
        return getLocalUrl();
    }

    public synchronized int getActiveCount() {
        purgeExpiredLocked();
        return byView.size();
    }

    public static String getSetupScript() {
        return "#!/usr/bin/env bash\n"
                + "# Quick-start your own RAM Burn Relay server (Termux / Linux / macOS)\n"
                + "set -euo pipefail\n"
                + "if [ ! -d ram-burn-relay ]; then\n"
                + "  git clone https://github.com/imursatyam/ram-burn-relay.git\n"
                + "fi\n"
                + "cd ram-burn-relay\n"
                + "echo 'Starting RAM Burn Relay on http://0.0.0.0:8788 (2-view self-destruct)...'\n"
                + "python3 server/burn_relay.py --host 0.0.0.0 --port 8788 --max-views 2 --ttl-seconds 600\n"
                + "# Optional public HTTPS link: cloudflared tunnel --url http://127.0.0.1:8788\n";
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket sock = serverSocket.accept();
                ExecutorService pool = workers;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleClient(sock));
                } else {
                    sock.close();
                }
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(30_000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.trim().isEmpty()) {
                return;
            }
            String[] parts = requestLine.trim().split(" ");
            if (parts.length < 2) {
                sendJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Bad request line\"}");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String rawPath = parts[1];
            int qIdx = rawPath.indexOf('?');
            String path = qIdx >= 0 ? rawPath.substring(0, qIdx) : rawPath;

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US), line.substring(colon + 1).trim());
                }
            }

            if ("GET".equals(method) && "/health".equals(path)) {
                sendJson(out, 200, "OK", "{\"ok\":true,\"active_items\":" + getActiveCount() + ",\"engine\":\"android-local\"}");
                return;
            }

            if ("GET".equals(method) && "/".equals(path)) {
                String html = "<!doctype html><html><body style='background:#0B1018;color:#EEF2F7;font-family:sans-serif;padding:24px'>"
                        + "<h2>RAM Burn Relay (On-Device)</h2>"
                        + "<p>Active in-RAM items: <b>" + getActiveCount() + "</b></p>"
                        + "<p>Built by <b>imursatyam</b> · 2-view self-destruct · Zero disk writes.</p>"
                        + "</body></html>";
                sendBytes(out, 200, "OK", "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), null);
                return;
            }

            if ("POST".equals(method) && "/upload".equals(path)) {
                long contentLen = parseLong(headers.get("content-length"), -1);
                if (contentLen <= 0) {
                    sendJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Missing or empty Content-Length\"}");
                    return;
                }
                if (contentLen > MAX_ITEM_BYTES) {
                    sendJson(out, 413, "Payload Too Large", "{\"ok\":false,\"error\":\"Max item size is 64 MB\"}");
                    return;
                }
                byte[] body = readExact(in, (int) contentLen);
                String mime = headers.getOrDefault("content-type", "video/mp4");
                String filename = headers.getOrDefault("x-filename", "video.mp4");
                int maxViews = (int) Math.max(1, Math.min(10, parseLong(headers.get("x-max-views"), 2)));
                int ttlSec = (int) Math.max(30, Math.min(3600, parseLong(headers.get("x-ttl-seconds"), 600)));

                Entry entry = put(body, mime, filename, maxViews, ttlSec);
                if (entry == null) {
                    sendJson(out, 507, "Insufficient Storage", "{\"ok\":false,\"error\":\"In-RAM relay capacity reached\"}");
                    return;
                }
                String json = "{\"ok\":true,\"view_path\":\"/v/" + entry.viewToken
                        + "\",\"delete_path\":\"/d/" + entry.deleteToken
                        + "\",\"max_views\":" + maxViews
                        + ",\"ttl_seconds\":" + ttlSec
                        + ",\"size_bytes\":" + body.length + "}";
                sendJson(out, 201, "Created", json);
                return;
            }

            if ("GET".equals(method) && path.startsWith("/v/")) {
                String token = path.substring(3).trim();
                TakeResult res = takeView(token);
                if (res == null) {
                    sendJson(out, 410, "Gone", "{\"ok\":false,\"error\":\"Link expired, destroyed, or view limit reached\"}");
                    return;
                }
                Map<String, String> extra = new HashMap<>();
                extra.put("X-Views-Remaining", String.valueOf(res.remaining));
                extra.put("Cache-Control", "no-store");
                sendBytes(out, 200, "OK", res.mimeType, res.data, extra);
                return;
            }

            if ("DELETE".equals(method) && path.startsWith("/d/")) {
                String delToken = path.substring(3).trim();
                boolean removed = destroy(delToken);
                if (removed) {
                    sendJson(out, 200, "OK", "{\"ok\":true,\"destroyed\":true}");
                } else {
                    sendJson(out, 404, "Not Found", "{\"ok\":false,\"error\":\"Token not found or already destroyed\"}");
                }
                return;
            }

            sendJson(out, 404, "Not Found", "{\"ok\":false,\"error\":\"Not found\"}");
        } catch (Exception ignored) {
        }
    }

    private static final class TakeResult {
        final byte[] data;
        final String mimeType;
        final int remaining;

        TakeResult(byte[] data, String mimeType, int remaining) {
            this.data = data;
            this.mimeType = mimeType;
            this.remaining = remaining;
        }
    }

    private synchronized Entry put(byte[] data, String mime, String filename, int maxViews, int ttlSec) {
        purgeExpiredLocked();
        long used = 0;
        for (Entry e : byView.values()) used += e.data.length;
        if (used + data.length > MAX_TOTAL_BYTES) {
            return null;
        }
        String viewToken = randomToken();
        String deleteToken = randomToken();
        Entry entry = new Entry(viewToken, deleteToken, data, mime, filename, maxViews, System.currentTimeMillis() + ttlSec * 1000L);
        byView.put(viewToken, entry);
        viewByDelete.put(deleteToken, viewToken);
        return entry;
    }

    private synchronized TakeResult takeView(String viewToken) {
        purgeExpiredLocked();
        Entry e = byView.get(viewToken);
        if (e == null) return null;
        e.remainingViews -= 1;
        int rem = e.remainingViews;
        if (rem <= 0) {
            byView.remove(viewToken);
            viewByDelete.remove(e.deleteToken);
        }
        return new TakeResult(e.data, e.mimeType, Math.max(0, rem));
    }

    private synchronized boolean destroy(String deleteToken) {
        purgeExpiredLocked();
        String viewToken = viewByDelete.remove(deleteToken);
        if (viewToken == null) return false;
        return byView.remove(viewToken) != null;
    }

    private void purgeExpiredLocked() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Entry>> it = byView.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            if (now >= e.expiresAtMs) {
                viewByDelete.remove(e.deleteToken);
                it.remove();
            }
        }
    }

    private String randomToken() {
        byte[] b = new byte[18];
        rng.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String detectLanIp() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
            if (buf.size() > 8192) break;
        }
        if (c == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(data, offset, length - offset);
            if (n < 0) throw new IOException("Unexpected EOF");
            offset += n;
        }
        return data;
    }

    private static long parseLong(String s, long def) {
        if (s == null) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static void sendJson(OutputStream out, int code, String reason, String json) throws IOException {
        sendBytes(out, code, reason, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8), null);
    }

    private static void sendBytes(
            OutputStream out,
            int code,
            String reason,
            String contentType,
            byte[] body,
            Map<String, String> extraHeaders
    ) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(" ").append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Connection: close\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
