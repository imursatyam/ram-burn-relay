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
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Hardened embedded in-RAM Burn Relay HTTP server (v1.3.0, zero disk writes).
 * Features:
 * - 2-view default self-destruct & TTL expiration
 * - Stored XSS protection (nosniff, CSP sandbox, safe media allowlist)
 * - 2-side 6-digit OTP device pairing (hard max 4 devices)
 * - Direct Share in-RAM inbox for pushing links straight to connected AI
 */
public final class LocalBurnRelayServer {
    public static final int DEFAULT_PORT = 8788;
    public static final int MAX_DEVICES = 4;
    private static final int MAX_ITEM_BYTES = 64 * 1024 * 1024;
    private static final int MAX_TOTAL_BYTES = 128 * 1024 * 1024;
    private static final long OTP_TTL_MS = 300_000L;
    private static final int MAX_OTP_ATTEMPTS = 5;
    private static final int MAX_INBOX_ITEMS = 50;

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

    private static final class Device {
        final String id;
        final String name;
        final String role;
        final String token;
        final long pairedAtSec;

        Device(String id, String name, String role, String token, long pairedAtSec) {
            this.id = id;
            this.name = name;
            this.role = role;
            this.token = token;
            this.pairedAtSec = pairedAtSec;
        }
    }

    private static final class InboxItem {
        final String id;
        final String viewUrl;
        final String deleteUrl;
        final String host;
        final String filename;
        final int maxViews;
        final String from;
        final long createdAtSec;
        final long expiresAtMs;

        InboxItem(String id, String viewUrl, String deleteUrl, String host, String filename, int maxViews, String from, long createdAtSec, long expiresAtMs) {
            this.id = id;
            this.viewUrl = viewUrl;
            this.deleteUrl = deleteUrl;
            this.host = host;
            this.filename = filename;
            this.maxViews = maxViews;
            this.from = from;
            this.createdAtSec = createdAtSec;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final SecureRandom rng = new SecureRandom();
    private final Map<String, Entry> byView = new HashMap<>();
    private final Map<String, String> viewByDelete = new HashMap<>();
    private final Map<String, Device> devicesByToken = new HashMap<>();
    private final Map<String, String> tokenByDeviceId = new HashMap<>();
    private final List<InboxItem> inbox = new ArrayList<>();
    private String currentOtp = null;
    private long otpExpiresAtMs = 0L;
    private int otpAttempts = 0;

    private ServerSocket serverSocket;
    private ExecutorService workers;
    private volatile boolean running = false;
    private volatile boolean openUploads = false;
    private int boundPort = DEFAULT_PORT;

    public void setOpenUploads(boolean value) {
        openUploads = value;
    }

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
        byView.clear();
        viewByDelete.clear();
        devicesByToken.clear();
        tokenByDeviceId.clear();
        inbox.clear();
        currentOtp = null;
        otpAttempts = 0;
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

    public synchronized int getDeviceCount() {
        return devicesByToken.size();
    }

    public synchronized String issueOtpLocal() {
        if (devicesByToken.size() >= MAX_DEVICES) {
            return null;
        }
        int code = rng.nextInt(900000) + 100000;
        currentOtp = String.format(Locale.US, "%06d", code);
        otpExpiresAtMs = System.currentTimeMillis() + OTP_TTL_MS;
        otpAttempts = 0;
        return currentOtp;
    }

    public static String getSetupScript() {
        return "#!/usr/bin/env bash\n"
                + "# Quick-start your own RAM Burn Relay server (Termux / Linux / macOS)\n"
                + "set -euo pipefail\n"
                + "if [ ! -d ram-burn-relay ]; then\n"
                + "  git clone https://github.com/imursatyam/ram-burn-relay.git\n"
                + "fi\n"
                + "cd ram-burn-relay\n"
                + "echo 'Starting RAM Burn Relay (2-view self-destruct, 6-digit OTP pairing, max 4 devices)...'\n"
                + "python3 server/burn_relay.py --host 0.0.0.0 --port 8788 --max-views 2 --ttl-seconds 600 --require-pairing\n"
                + "# Optional public HTTPS link: cloudflared tunnel --url http://127.0.0.1:8788\n"
                + "# Note: Add --public-url https://your-tunnel-url so Direct Share links use https://\n";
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
            boolean isLoopback = s.getInetAddress() != null && s.getInetAddress().isLoopbackAddress();

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US), line.substring(colon + 1).trim());
                }
            }

            if ("GET".equals(method) && "/health".equals(path)) {
                String json = "{\"ok\":true,\"active_items\":" + getActiveCount()
                        + ",\"connected_devices\":" + getDeviceCount()
                        + ",\"max_devices\":" + MAX_DEVICES
                        + ",\"inbox_pending\":" + getInboxCount()
                        + ",\"engine\":\"android-local\"}";
                sendJson(out, 200, "OK", json);
                return;
            }

            if ("GET".equals(method) && "/".equals(path)) {
                String html = "<!doctype html><html><body style='background:#0B1018;color:#EEF2F7;font-family:sans-serif;padding:24px'>"
                        + "<h2>RAM Burn Relay (On-Device)</h2>"
                        + "<p>Active in-RAM items: <b>" + getActiveCount() + "</b></p>"
                        + "<p>Connected devices: <b>" + getDeviceCount() + " / " + MAX_DEVICES + "</b></p>"
                        + "<p>Built by <b>imursatyam</b> · 2-view self-destruct · Zero disk writes.</p>"
                        + "</body></html>";
                sendBytes(out, 200, "OK", "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), null);
                return;
            }

            if ("POST".equals(method) && "/pair/otp".equals(path)) {
                Device dev = verifyDevice(extractToken(headers));
                if (dev == null) {
                    sendJson(out, 401, "Unauthorized", "{\"ok\":false,\"error\":\"Paired X-Device-Token required to issue OTP over HTTP\"}");
                    return;
                }
                String otp = issueOtpLocal();
                if (otp == null) {
                    sendJson(out, 409, "Conflict", "{\"ok\":false,\"error\":\"Device limit reached (4/4)\"}");
                    return;
                }
                sendJson(out, 200, "OK", "{\"ok\":true,\"otp\":\"" + otp + "\",\"expires_in\":300,\"connected_devices\":" + getDeviceCount() + ",\"max_devices\":" + MAX_DEVICES + "}");
                return;
            }

            if ("POST".equals(method) && "/pair/bind".equals(path)) {
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > 16384) {
                    sendJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Invalid JSON body\"}");
                    return;
                }
                String raw = new String(readExact(in, (int) len), StandardCharsets.UTF_8);
                JSONObject body = new JSONObject(raw);
                String otp = body.optString("otp", "").trim();
                String name = body.optString("device_name", "Device").trim();
                String role = body.optString("role", "ai").trim().toLowerCase(Locale.US);
                sendBindResponse(out, otp, name, role);
                return;
            }

            if ("GET".equals(method) && "/devices".equals(path)) {
                Device dev = verifyDevice(extractToken(headers));
                if (dev == null) {
                    sendJson(out, 401, "Unauthorized", "{\"ok\":false,\"error\":\"Paired X-Device-Token required\"}");
                    return;
                }
                sendJson(out, 200, "OK", buildDevicesJson());
                return;
            }

            if ("DELETE".equals(method) && path.startsWith("/devices/")) {
                Device dev = verifyDevice(extractToken(headers));
                if (dev == null) {
                    sendJson(out, 401, "Unauthorized", "{\"ok\":false,\"error\":\"Paired X-Device-Token required\"}");
                    return;
                }
                String id = path.substring(9).trim();
                if (revokeDevice(id)) {
                    sendJson(out, 200, "OK", "{\"ok\":true,\"connected_devices\":" + getDeviceCount() + ",\"max_devices\":" + MAX_DEVICES + "}");
                } else {
                    sendJson(out, 404, "Not Found", "{\"ok\":false,\"error\":\"Device not found\"}");
                }
                return;
            }

            if ("POST".equals(method) && "/inbox/push".equals(path)) {
                Device dev = verifyDevice(extractToken(headers));
                if (dev == null) {
                    sendJson(out, 401, "Unauthorized", "{\"ok\":false,\"error\":\"Paired X-Device-Token required\"}");
                    return;
                }
                long len = parseLong(headers.get("content-length"), -1);
                if (len <= 0 || len > 16384) {
                    sendJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Invalid JSON body\"}");
                    return;
                }
                JSONObject body = new JSONObject(new String(readExact(in, (int) len), StandardCharsets.UTF_8));
                String viewUrl = body.optString("view_url", "").trim();
                if (!viewUrl.startsWith("http://") && !viewUrl.startsWith("https://")) {
                    sendJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Missing valid view_url\"}");
                    return;
                }
                pushInbox(
                        viewUrl,
                        body.optString("delete_url", ""),
                        body.optString("host", "burn-relay"),
                        sanitizeFilename(body.optString("filename", "video.mp4")),
                        body.optInt("max_views", 0),
                        dev.name + " (" + dev.role + ")"
                );
                sendJson(out, 201, "Created", "{\"ok\":true,\"connected_devices\":" + getDeviceCount() + ",\"max_devices\":" + MAX_DEVICES + "}");
                return;
            }

            if ("GET".equals(method) && "/inbox/poll".equals(path)) {
                Device dev = verifyDevice(extractToken(headers));
                if (dev == null) {
                    sendJson(out, 401, "Unauthorized", "{\"ok\":false,\"error\":\"Paired X-Device-Token required\"}");
                    return;
                }
                sendJson(out, 200, "OK", popInboxJson());
                return;
            }

            if ("POST".equals(method) && "/upload".equals(path)) {
                Device dev = verifyDevice(extractToken(headers));
                if (!openUploads && dev == null) {
                    sendJson(out, 401, "Unauthorized", "{\"ok\":false,\"error\":\"Paired X-Device-Token required to upload\"}");
                    return;
                }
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
                String mime = headers.getOrDefault("content-type", "video/mp4").split(";")[0].trim().toLowerCase(Locale.US);
                String filename = sanitizeFilename(headers.getOrDefault("x-filename", "video.mp4"));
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
                        + ",\"size_bytes\":" + body.length
                        + ",\"connected_devices\":" + getDeviceCount()
                        + ",\"max_devices\":" + MAX_DEVICES + "}";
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
                boolean safeInline = isSafeInlineMime(res.mimeType);
                String serveType = safeInline ? res.mimeType : "application/octet-stream";
                String disp = (safeInline ? "inline" : "attachment") + "; filename=\"" + sanitizeFilename(res.filename) + "\"";
                Map<String, String> extra = new HashMap<>();
                extra.put("Content-Disposition", disp);
                extra.put("Content-Security-Policy", "sandbox; default-src 'none'");
                extra.put("X-Views-Remaining", String.valueOf(res.remaining));
                extra.put("Cache-Control", "no-store, no-cache, must-revalidate");
                sendBytes(out, 200, "OK", serveType, res.data, extra);
                return;
            }

            if ("DELETE".equals(method) && path.startsWith("/d/")) {
                String delToken = path.substring(3).trim();
                boolean removed = destroy(delToken);
                if (removed) {
                    sendJson(out, 200, "OK", "{\"ok\":true,\"destroyed\":true}");
                } else {
                    sendJson(out, 410, "Gone", "{\"ok\":false,\"error\":\"Already destroyed or expired.\"}");
                }
                return;
            }

            sendJson(out, 404, "Not Found", "{\"ok\":false,\"error\":\"Not found\"}");
        } catch (Exception ignored) {
        }
    }

    private synchronized void sendBindResponse(OutputStream out, String otp, String name, String role) throws IOException {
        long now = System.currentTimeMillis();
        if (currentOtp != null && now >= otpExpiresAtMs) {
            currentOtp = null;
            otpAttempts = 0;
        }
        if (devicesByToken.size() >= MAX_DEVICES) {
            sendJson(out, 409, "Conflict", "{\"ok\":false,\"error\":\"Device limit reached (4/4)\"}");
            return;
        }
        if (currentOtp == null) {
            sendJson(out, 403, "Forbidden", "{\"ok\":false,\"error\":\"No active OTP. Generate a new 6-digit code.\"}");
            return;
        }
        if (!constantTimeEquals(otp, currentOtp)) {
            otpAttempts++;
            int left = MAX_OTP_ATTEMPTS - otpAttempts;
            if (left <= 0) {
                currentOtp = null;
                otpAttempts = 0;
                sendJson(out, 403, "Forbidden", "{\"ok\":false,\"error\":\"Too many wrong OTP attempts. Code invalidated.\"}");
            } else {
                sendJson(out, 403, "Forbidden", "{\"ok\":false,\"error\":\"Invalid OTP (" + left + " left).\"}");
            }
            return;
        }
        currentOtp = null;
        otpAttempts = 0;
        String id = randomHex4();
        String token = randomToken(24);
        String safeName = name.isEmpty() ? "Device" : name.substring(0, Math.min(48, name.length()));
        Device dev = new Device(id, safeName, role.isEmpty() ? "ai" : role, token, now / 1000L);
        devicesByToken.put(token, dev);
        tokenByDeviceId.put(id, token);
        String json = "{\"ok\":true,\"device_id\":\"" + id
                + "\",\"device_token\":\"" + token
                + "\",\"connected_devices\":" + devicesByToken.size()
                + ",\"max_devices\":" + MAX_DEVICES + "}";
        sendJson(out, 200, "OK", json);
    }

    private synchronized Device verifyDevice(String token) {
        if (token == null || token.isEmpty()) return null;
        for (Map.Entry<String, Device> e : devicesByToken.entrySet()) {
            if (constantTimeEquals(token, e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    private synchronized boolean revokeDevice(String id) {
        String tok = tokenByDeviceId.remove(id);
        if (tok == null) return false;
        return devicesByToken.remove(tok) != null;
    }

    private synchronized String buildDevicesJson() {
        try {
            JSONArray arr = new JSONArray();
            for (Device d : devicesByToken.values()) {
                JSONObject o = new JSONObject();
                o.put("id", d.id);
                o.put("name", d.name);
                o.put("role", d.role);
                o.put("paired_at", d.pairedAtSec);
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("ok", true);
            root.put("connected_devices", devicesByToken.size());
            root.put("max_devices", MAX_DEVICES);
            root.put("devices", arr);
            return root.toString();
        } catch (Exception e) {
            return "{\"ok\":true,\"connected_devices\":" + devicesByToken.size() + ",\"max_devices\":" + MAX_DEVICES + ",\"devices\":[]}";
        }
    }

    private synchronized void pushInbox(String viewUrl, String deleteUrl, String host, String filename, int maxViews, String from) {
        purgeExpiredLocked();
        if (inbox.size() >= MAX_INBOX_ITEMS) {
            inbox.remove(0);
        }
        long now = System.currentTimeMillis();
        inbox.add(new InboxItem(randomHex4(), viewUrl, deleteUrl, host, filename, maxViews, from, now / 1000L, now + 600_000L));
    }

    private synchronized int getInboxCount() {
        purgeExpiredLocked();
        return inbox.size();
    }

    private synchronized String popInboxJson() {
        purgeExpiredLocked();
        try {
            JSONArray arr = new JSONArray();
            for (InboxItem it : inbox) {
                JSONObject o = new JSONObject();
                o.put("id", it.id);
                o.put("view_url", it.viewUrl);
                o.put("delete_url", it.deleteUrl);
                o.put("host", it.host);
                o.put("filename", it.filename);
                o.put("max_views", it.maxViews);
                o.put("from", it.from);
                o.put("created_at", it.createdAtSec);
                arr.put(o);
            }
            inbox.clear();
            JSONObject root = new JSONObject();
            root.put("ok", true);
            root.put("items", arr);
            root.put("connected_devices", devicesByToken.size());
            root.put("max_devices", MAX_DEVICES);
            return root.toString();
        } catch (Exception e) {
            return "{\"ok\":true,\"items\":[]}";
        }
    }

    private static final class TakeResult {
        final byte[] data;
        final String mimeType;
        final String filename;
        final int remaining;

        TakeResult(byte[] data, String mimeType, String filename, int remaining) {
            this.data = data;
            this.mimeType = mimeType;
            this.filename = filename;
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
        String viewToken = randomToken(18);
        String deleteToken = randomToken(18);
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
        return new TakeResult(e.data, e.mimeType, e.filename, Math.max(0, rem));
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
        Iterator<InboxItem> iit = inbox.iterator();
        while (iit.hasNext()) {
            if (now >= iit.next().expiresAtMs) {
                iit.remove();
            }
        }
    }

    private static boolean isSafeInlineMime(String mime) {
        if (mime == null) return false;
        String m = mime.toLowerCase(Locale.US);
        return m.startsWith("video/")
                || m.startsWith("audio/")
                || m.equals("image/png")
                || m.equals("image/jpeg")
                || m.equals("image/webp")
                || m.equals("image/gif");
    }

    private static String sanitizeFilename(String name) {
        if (name == null) return "video.mp4";
        String cleaned = name.replaceAll("[^A-Za-z0-9._ -]+", "_").trim();
        return cleaned.isEmpty() ? "video.mp4" : cleaned.substring(0, Math.min(120, cleaned.length()));
    }

    private static String extractToken(Map<String, String> headers) {
        String dev = headers.get("x-device-token");
        if (dev != null && !dev.trim().isEmpty()) return dev.trim();
        String auth = headers.get("authorization");
        if (auth != null && auth.toLowerCase(Locale.US).startsWith("bearer ")) {
            return auth.substring(7).trim();
        }
        return "";
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    private String randomToken(int bytes) {
        byte[] b = new byte[bytes];
        rng.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private String randomHex4() {
        byte[] b = new byte[4];
        rng.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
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
        sb.append("X-Content-Type-Options: nosniff\r\n");
        sb.append("Referrer-Policy: no-referrer\r\n");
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
