package dev.ramlink.relay;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java in-RAM media fetcher and free-host / Burn Relay uploader (zero disk writes).
 * Does not bypass login walls, CAPTCHAs, or HTTP 429 rate limits.
 */
public final class RelayClient {
    public static final int MAX_BYTES = 64 * 1024 * 1024; // 64 MB safety cap in RAM
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final String USER_AGENT = "RamLinkRelay-Android/1.1";

    private static final Pattern OG_VIDEO_PATTERN = Pattern.compile(
            "<meta[^>]+property=[\"']og:video(?::secure_url)?[\"'][^>]+content=[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern OG_VIDEO_REV_PATTERN = Pattern.compile(
            "<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+property=[\"']og:video(?::secure_url)?[\"']",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TMPFILES_URL_PATTERN = Pattern.compile(
            "\"url\"\\s*:\\s*\"([^\"]+)\""
    );

    public interface ProgressListener {
        void onStatus(String message);
    }

    public static final class RelayResult {
        public final String publicUrl;
        public final String deleteUrl;
        public final String host;
        public final int sizeBytes;
        public final int maxViews;

        public RelayResult(String publicUrl, String host, int sizeBytes) {
            this(publicUrl, "", host, sizeBytes, 0);
        }

        public RelayResult(String publicUrl, String deleteUrl, String host, int sizeBytes, int maxViews) {
            this.publicUrl = publicUrl;
            this.deleteUrl = deleteUrl != null ? deleteUrl : "";
            this.host = host;
            this.sizeBytes = sizeBytes;
            this.maxViews = maxViews;
        }
    }

    private RelayClient() {}

    public static boolean isHttpsOrHttpUrl(String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            return scheme != null
                    && (scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))
                    && uri.getHost() != null
                    && !uri.getHost().isEmpty();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static RelayResult relayUrl(
            Context context,
            String rawUrl,
            String host,
            String expire,
            String burnBaseUrl,
            int maxViews,
            ProgressListener listener
    ) throws IOException {
        if (!isHttpsOrHttpUrl(rawUrl)) {
            throw new IOException("Enter a valid https:// URL.");
        }
        String url = rawUrl.trim();
        if (url.toLowerCase(Locale.US).startsWith("http://")) {
            throw new IOException("Only https:// URLs are allowed in this app.");
        }

        if (EmbeddedExtractor.isAvailable()) {
            listener.onStatus("Resolving video URL with embedded yt-dlp...");
            EmbeddedExtractor.ExtractionResult extracted = EmbeddedExtractor.resolve(context, url);
            if (extracted.url != null) {
                listener.onStatus("Resolved direct stream, downloading into RAM...");
                return relayDirectVideoUrl(extracted.url, extracted.headers, host, expire, burnBaseUrl, maxViews, listener);
            }
            if (extracted.error != null && !extracted.error.trim().isEmpty()) {
                throw new IOException("yt-dlp error: " + extracted.error.trim()
                        + "\n\nTip: Tap 'Update yt-dlp' and retry. If the site requires login or rate-limited you, save the video and tap 'Pick Video File'.");
            }
        }

        listener.onStatus("Fetching URL into RAM...");
        HttpURLConnection conn = openConnection(url, null);
        try {
            int status = conn.getResponseCode();
            if (status == 429) {
                throw new IOException("HTTP 429: The site rate-limited this request. Save the video and share the MP4 file directly into this app instead.");
            }
            if (status == 401 || status == 403) {
                throw new IOException("HTTP " + status + ": The site requires sign-in or declined access.");
            }
            if (status >= 400) {
                throw new IOException("HTTP " + status + " while fetching URL.");
            }

            String contentType = safeLower(conn.getContentType());
            if (contentType.contains("text/html")) {
                byte[] htmlBytes = readBounded(conn.getInputStream(), 2 * 1024 * 1024);
                String html = new String(htmlBytes, StandardCharsets.UTF_8);
                String ogVideo = extractOgVideo(html);
                if (ogVideo == null) {
                    throw new IOException("This link returned a webpage without a direct public video URL (common for Instagram/JS/login-gated pages). Save the video on your phone and tap 'Pick Video File' or install the 'full' APK flavor.");
                }
                listener.onStatus("Found public video URL, streaming into RAM...");
                return relayDirectVideoUrl(ogVideo, null, host, expire, burnBaseUrl, maxViews, listener);
            }

            String mime = contentType.isEmpty() ? "video/mp4" : contentType.split(";")[0].trim();
            byte[] data = readBounded(conn.getInputStream(), MAX_BYTES);
            String filename = guessFilename(url, mime);
            return uploadBytesInternal(data, filename, mime, host, expire, burnBaseUrl, maxViews, listener);
        } finally {
            conn.disconnect();
        }
    }

    private static RelayResult relayDirectVideoUrl(
            String videoUrl,
            Map<String, String> headers,
            String host,
            String expire,
            String burnBaseUrl,
            int maxViews,
            ProgressListener listener
    ) throws IOException {
        if (!videoUrl.toLowerCase(Locale.US).startsWith("https://")) {
            throw new IOException("Embedded video URL is not https://.");
        }
        HttpURLConnection conn = openConnection(videoUrl, headers);
        try {
            int status = conn.getResponseCode();
            if (status >= 400) {
                throw new IOException("HTTP " + status + " while downloading embedded video.");
            }
            String contentType = safeLower(conn.getContentType());
            String mime = contentType.isEmpty() ? "video/mp4" : contentType.split(";")[0].trim();
            byte[] data = readBounded(conn.getInputStream(), MAX_BYTES);
            String filename = guessFilename(videoUrl, mime);
            return uploadBytesInternal(data, filename, mime, host, expire, burnBaseUrl, maxViews, listener);
        } finally {
            conn.disconnect();
        }
    }

    public static RelayResult relayStream(
            InputStream input,
            String filename,
            String mimeType,
            String host,
            String expire,
            String burnBaseUrl,
            int maxViews,
            ProgressListener listener
    ) throws IOException {
        listener.onStatus("Reading file into RAM...");
        byte[] data = readBounded(input, MAX_BYTES);
        String cleanName = (filename == null || filename.trim().isEmpty()) ? "video.mp4" : filename.trim();
        String cleanMime = (mimeType == null || mimeType.trim().isEmpty()) ? "video/mp4" : mimeType.trim();
        return uploadBytesInternal(data, cleanName, cleanMime, host, expire, burnBaseUrl, maxViews, listener);
    }

    public static String checkServers(String burnBaseUrl) {
        StringBuilder sb = new StringBuilder();
        String base = (burnBaseUrl == null ? "" : burnBaseUrl.trim()).replaceAll("/+$", "");
        if (isHttpsOrHttpUrl(base)) {
            boolean ok = isBurnRelayHealthy(base);
            sb.append(ok ? "● " : "○ ").append("burn-relay (").append(base).append(")\n");
        }
        String[][] checks = {
                {"tmpfiles", "https://tmpfiles.org/api/v1/upload"},
                {"litterbox", "https://litterbox.catbox.moe/"},
                {"uguu", "https://uguu.se/"},
                {"catbox", "https://catbox.moe/"},
                {"0x0", "https://0x0.st/"},
                {"bashupload", "https://bashupload.com/"}
        };
        for (String[] pair : checks) {
            boolean ok = isReachable(pair[1]);
            sb.append(ok ? "● " : "○ ").append(pair[0]).append(ok ? " (online)" : " (unreachable)").append("\n");
        }
        return sb.toString().trim();
    }

    private static boolean isBurnRelayHealthy(String baseUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(baseUrl + "/health").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean isReachable(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(3500);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            int code = conn.getResponseCode();
            return code >= 200 && code < 500;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static RelayResult uploadBytesInternal(
            byte[] data,
            String filename,
            String mimeType,
            String host,
            String expire,
            String burnBaseUrl,
            int maxViews,
            ProgressListener listener
    ) throws IOException {
        if (data.length == 0) {
            throw new IOException("No bytes received to upload.");
        }
        if ("auto".equals(host)) {
            return uploadAuto(data, filename, mimeType, expire, burnBaseUrl, maxViews, listener);
        }
        if ("burn-relay".equals(host)) {
            return uploadToBurnRelay(data, filename, mimeType, burnBaseUrl, maxViews, listener);
        }
        if ("bashupload".equals(host)) {
            return uploadToBashupload(data, filename, mimeType, listener);
        }
        double mb = data.length / (1024.0 * 1024.0);
        listener.onStatus(String.format(Locale.US, "Uploading %.2f MB from RAM to %s...", mb, host));

        String endpoint;
        String fileField;
        String[] extraNames;
        String[] extraValues;

        switch (host) {
            case "litterbox":
                endpoint = "https://litterbox.catbox.moe/resources/internals/api.php";
                fileField = "fileToUpload";
                extraNames = new String[]{"reqtype", "time"};
                extraValues = new String[]{"fileupload", expire};
                break;
            case "catbox":
                endpoint = "https://catbox.moe/user/api.php";
                fileField = "fileToUpload";
                extraNames = new String[]{"reqtype"};
                extraValues = new String[]{"fileupload"};
                break;
            case "tmpfiles":
                endpoint = "https://tmpfiles.org/api/v1/upload";
                fileField = "file";
                extraNames = new String[0];
                extraValues = new String[0];
                break;
            case "uguu":
                endpoint = "https://uguu.se/upload";
                fileField = "files[]";
                extraNames = new String[0];
                extraValues = new String[0];
                break;
            case "0x0":
                endpoint = "https://0x0.st";
                fileField = "file";
                extraNames = new String[0];
                extraValues = new String[0];
                break;
            default:
                throw new IOException("Unsupported host: " + host);
        }

        String boundary = "----RamBurnRelay" + UUID.randomUUID().toString().replace("-", "");
        String safeName = filename.replace("\"", "_").replace("\r", "").replace("\n", "");

        byte[] header = buildMultipartHeader(boundary, extraNames, extraValues, fileField, safeName, mimeType);
        byte[] footer = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);

        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        conn.setFixedLengthStreamingMode((long) header.length + data.length + footer.length);

        try {
            try (OutputStream out = conn.getOutputStream()) {
                out.write(header);
                out.write(data);
                out.write(footer);
                out.flush();
            }

            int code = conn.getResponseCode();
            InputStream respStream = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            String respText = respStream != null
                    ? new String(readBounded(respStream, 64 * 1024), StandardCharsets.UTF_8).trim()
                    : "";

            if (code >= 400) {
                throw new IOException("Upload failed (HTTP " + code + "): " + respText);
            }

            String publicUrl;
            if ("tmpfiles".equals(host)) {
                publicUrl = parseTmpfilesUrl(respText);
            } else if ("uguu".equals(host)) {
                publicUrl = parseUguuUrl(respText);
            } else {
                publicUrl = respText;
            }
            if (!isHttpsOrHttpUrl(publicUrl)) {
                throw new IOException("Unexpected response from " + host + ": " + respText);
            }
            return new RelayResult(publicUrl, host, data.length);
        } finally {
            conn.disconnect();
        }
    }

    public static final class PublicFallbackRequiredException extends IOException {
        public final byte[] pendingData;
        public final String filename;
        public final String mimeType;
        public final String reason;

        public PublicFallbackRequiredException(String reason, byte[] pendingData, String filename, String mimeType) {
            super(reason);
            this.reason = reason;
            this.pendingData = pendingData;
            this.filename = filename;
            this.mimeType = mimeType;
        }
    }

    public static RelayResult uploadPublicFallback(
            byte[] data,
            String filename,
            String mimeType,
            String expire,
            ProgressListener listener
    ) throws IOException {
        StringBuilder errors = new StringBuilder();
        String[] candidates = {"tmpfiles", "litterbox", "uguu", "catbox", "0x0", "bashupload"};
        for (String candidate : candidates) {
            try {
                listener.onStatus("Trying public host " + candidate + "...");
                return uploadBytesInternal(data, filename, mimeType, candidate, expire, "", 0, listener);
            } catch (Exception e) {
                errors.append(candidate).append(": ").append(e.getMessage()).append("\n");
            }
        }
        throw new IOException("All public hosts failed:\n" + errors.toString().trim());
    }

    private static RelayResult uploadAuto(
            byte[] data,
            String filename,
            String mimeType,
            String expire,
            String burnBaseUrl,
            int maxViews,
            ProgressListener listener
    ) throws IOException {
        String base = (burnBaseUrl == null ? "" : burnBaseUrl.trim()).replaceAll("/+$", "");
        String reason;
        if (isHttpsOrHttpUrl(base)) {
            listener.onStatus("Auto: checking Burn Relay (" + base + ")...");
            if (isBurnRelayHealthy(base)) {
                try {
                    return uploadToBurnRelay(data, filename, mimeType, base, maxViews, listener);
                } catch (Exception e) {
                    reason = "Burn Relay upload failed: " + e.getMessage();
                }
            } else {
                reason = "Burn Relay (" + base + ") is offline.";
            }
        } else {
            reason = "No Burn Relay server URL is configured.";
        }
        throw new PublicFallbackRequiredException(reason, data, filename, mimeType);
    }

    private static RelayResult uploadToBashupload(
            byte[] data,
            String filename,
            String mimeType,
            ProgressListener listener
    ) throws IOException {
        double mb = data.length / (1024.0 * 1024.0);
        listener.onStatus(String.format(Locale.US, "Uploading %.2f MB from RAM to bashupload...", mb));
        String safeName = filename.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safeName.isEmpty()) safeName = "video.mp4";
        HttpURLConnection conn = (HttpURLConnection) new URL("https://bashupload.com/" + safeName).openConnection();
        conn.setRequestMethod("PUT");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Content-Type", mimeType);
        conn.setFixedLengthStreamingMode(data.length);
        try {
            try (OutputStream out = conn.getOutputStream()) {
                out.write(data);
                out.flush();
            }
            int code = conn.getResponseCode();
            InputStream respStream = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            String respText = respStream != null
                    ? new String(readBounded(respStream, 64 * 1024), StandardCharsets.UTF_8).trim()
                    : "";
            if (code >= 400) {
                throw new IOException("bashupload failed (HTTP " + code + "): " + respText);
            }
            Matcher m = Pattern.compile("(https://bashupload\\.com/\\S+)").matcher(respText);
            if (!m.find()) {
                throw new IOException("bashupload response missing URL: " + respText);
            }
            return new RelayResult(m.group(1), "bashupload", data.length);
        } finally {
            conn.disconnect();
        }
    }

    private static String parseUguuUrl(String rawJson) throws IOException {
        Matcher m = TMPFILES_URL_PATTERN.matcher(rawJson);
        if (!m.find()) {
            throw new IOException("uguu response missing URL: " + rawJson);
        }
        return m.group(1).replace("\\/", "/").trim();
    }

    private static volatile String activeDeviceToken = "";
    private static volatile String activeDeviceTokenUrl = "";

    public static void setActiveDeviceToken(String token, String pairedBaseUrl) {
        activeDeviceToken = token != null ? token.trim() : "";
        activeDeviceTokenUrl = normalizeOrigin(pairedBaseUrl);
    }

    private static String normalizeOrigin(String rawUrl) {
        if (rawUrl == null) return "";
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) return "";
            int port = uri.getPort();
            return scheme.toLowerCase(Locale.US) + "://" + host.toLowerCase(Locale.US) + (port > 0 ? ":" + port : "");
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    public static boolean revokeDeviceOnServer(String rawBaseUrl, String deviceToken, String deviceId) {
        if (deviceId == null || deviceId.trim().isEmpty() || deviceToken == null || deviceToken.trim().isEmpty()) {
            return false;
        }
        String baseUrl = (rawBaseUrl == null ? "" : rawBaseUrl.trim()).replaceAll("/+$", "");
        if (!isHttpsOrHttpUrl(baseUrl)) return false;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(baseUrl + "/devices/" + deviceId.trim()).openConnection();
            conn.setRequestMethod("DELETE");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("X-Device-Token", deviceToken.trim());
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static final class PairResult {
        public final String deviceId;
        public final String deviceToken;
        public final int connectedDevices;
        public final int maxDevices;

        public PairResult(String deviceId, String deviceToken, int connectedDevices, int maxDevices) {
            this.deviceId = deviceId;
            this.deviceToken = deviceToken;
            this.connectedDevices = connectedDevices;
            this.maxDevices = maxDevices;
        }
    }

    public static final class OtpResult {
        public final String otp;
        public final int expiresIn;
        public final int connectedDevices;
        public final int maxDevices;

        public OtpResult(String otp, int expiresIn, int connectedDevices, int maxDevices) {
            this.otp = otp;
            this.expiresIn = expiresIn;
            this.connectedDevices = connectedDevices;
            this.maxDevices = maxDevices;
        }
    }

    public static PairResult bindWithOtp(String rawBaseUrl, String otp, String deviceName) throws IOException {
        String baseUrl = (rawBaseUrl == null ? "" : rawBaseUrl.trim()).replaceAll("/+$", "");
        if (!isHttpsOrHttpUrl(baseUrl)) {
            throw new IOException("Enter a valid Burn Relay Server URL first.");
        }
        try {
            JSONObject body = new JSONObject();
            body.put("otp", otp == null ? "" : otp.trim());
            body.put("device_name", (deviceName == null || deviceName.trim().isEmpty()) ? "Android Phone" : deviceName.trim());
            body.put("role", "app");
            JSONObject resp = jsonPost(baseUrl + "/pair/bind", body, "");
            if (!resp.optBoolean("ok", false)) {
                throw new IOException(resp.optString("error", "Pairing failed."));
            }
            return new PairResult(
                    resp.getString("device_id"),
                    resp.getString("device_token"),
                    resp.optInt("connected_devices", 1),
                    resp.optInt("max_devices", 4)
            );
        } catch (JSONException e) {
            throw new IOException("Invalid pairing response.", e);
        }
    }

    public static OtpResult requestNewOtp(String rawBaseUrl, String deviceToken) throws IOException {
        String baseUrl = (rawBaseUrl == null ? "" : rawBaseUrl.trim()).replaceAll("/+$", "");
        if (!isHttpsOrHttpUrl(baseUrl)) {
            throw new IOException("Enter a valid Burn Relay Server URL first.");
        }
        try {
            JSONObject resp = jsonPost(baseUrl + "/pair/otp", new JSONObject(), deviceToken);
            if (!resp.optBoolean("ok", false)) {
                throw new IOException(resp.optString("error", "Could not generate OTP."));
            }
            return new OtpResult(
                    resp.getString("otp"),
                    resp.optInt("expires_in", 300),
                    resp.optInt("connected_devices", 0),
                    resp.optInt("max_devices", 4)
            );
        } catch (JSONException e) {
            throw new IOException("Invalid OTP response.", e);
        }
    }

    public static String fetchDevicesSummary(String rawBaseUrl, String deviceToken) throws IOException {
        String baseUrl = (rawBaseUrl == null ? "" : rawBaseUrl.trim()).replaceAll("/+$", "");
        if (!isHttpsOrHttpUrl(baseUrl)) {
            throw new IOException("Enter a valid Burn Relay Server URL first.");
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + "/devices").openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        if (deviceToken != null && !deviceToken.trim().isEmpty()) {
            conn.setRequestProperty("X-Device-Token", deviceToken.trim());
        }
        try {
            int code = conn.getResponseCode();
            InputStream s = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            String text = s != null ? new String(readBounded(s, 32 * 1024), StandardCharsets.UTF_8).trim() : "";
            JSONObject resp = new JSONObject(text);
            if (code >= 400 || !resp.optBoolean("ok", false)) {
                throw new IOException(resp.optString("error", "HTTP " + code));
            }
            int count = resp.optInt("connected_devices", 0);
            int max = resp.optInt("max_devices", 4);
            org.json.JSONArray arr = resp.optJSONArray("devices");
            StringBuilder sb = new StringBuilder();
            sb.append("Connected: ").append(count).append(" / ").append(max);
            if (arr != null && arr.length() > 0) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject d = arr.optJSONObject(i);
                    if (d != null) {
                        sb.append("\n• ").append(d.optString("name", "Device"))
                                .append(" [").append(d.optString("role", "app")).append("]");
                    }
                }
            }
            return sb.toString();
        } catch (JSONException e) {
            throw new IOException("Invalid /devices response.", e);
        } finally {
            conn.disconnect();
        }
    }

    public static void pushToInbox(
            String rawBaseUrl,
            String deviceToken,
            String viewUrl,
            String deleteUrl,
            String host,
            String filename,
            int maxViews
    ) throws IOException {
        String baseUrl = (rawBaseUrl == null ? "" : rawBaseUrl.trim()).replaceAll("/+$", "");
        if (!isHttpsOrHttpUrl(baseUrl)) {
            throw new IOException("No paired Burn Relay server URL.");
        }
        try {
            JSONObject body = new JSONObject();
            body.put("view_url", viewUrl);
            body.put("delete_url", deleteUrl != null ? deleteUrl : "");
            body.put("host", host != null ? host : "burn-relay");
            body.put("filename", filename != null ? filename : "video.mp4");
            body.put("max_views", maxViews);
            JSONObject resp = jsonPost(baseUrl + "/inbox/push", body, deviceToken);
            if (!resp.optBoolean("ok", false)) {
                throw new IOException(resp.optString("error", "Direct Share failed."));
            }
        } catch (JSONException e) {
            throw new IOException("Invalid inbox response.", e);
        }
    }

    private static JSONObject jsonPost(String url, JSONObject body, String deviceToken) throws IOException, JSONException {
        byte[] raw = body.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if (deviceToken != null && !deviceToken.trim().isEmpty()) {
            conn.setRequestProperty("X-Device-Token", deviceToken.trim());
        }
        conn.setFixedLengthStreamingMode(raw.length);
        try {
            try (OutputStream out = conn.getOutputStream()) {
                out.write(raw);
                out.flush();
            }
            int code = conn.getResponseCode();
            InputStream s = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            String text = s != null ? new String(readBounded(s, 64 * 1024), StandardCharsets.UTF_8).trim() : "{}";
            JSONObject obj = new JSONObject(text);
            if (code >= 400 && !obj.has("ok")) {
                obj.put("ok", false);
                obj.put("error", "HTTP " + code + ": " + text);
            }
            return obj;
        } finally {
            conn.disconnect();
        }
    }

    private static RelayResult uploadToBurnRelay(
            byte[] data,
            String filename,
            String mimeType,
            String rawBaseUrl,
            int maxViews,
            ProgressListener listener
    ) throws IOException {
        String baseUrl = (rawBaseUrl == null ? "" : rawBaseUrl.trim()).replaceAll("/+$", "");
        if (!isHttpsOrHttpUrl(baseUrl)) {
            throw new IOException("Enter your Burn Relay server URL (https://...) first.");
        }
        int safeViews = Math.max(1, Math.min(10, maxViews));
        double mb = data.length / (1024.0 * 1024.0);
        listener.onStatus(String.format(Locale.US, "Uploading %.2f MB to Burn Relay (%d-view limit)...", mb, safeViews));

        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + "/upload").openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Content-Type", mimeType);
        conn.setRequestProperty("X-Filename", filename.replace("\r", "").replace("\n", ""));
        conn.setRequestProperty("X-Max-Views", String.valueOf(safeViews));
        conn.setRequestProperty("X-TTL-Seconds", "600");
        String tok = activeDeviceToken;
        String targetOrigin = normalizeOrigin(baseUrl);
        if (tok != null && !tok.isEmpty() && !activeDeviceTokenUrl.isEmpty() && activeDeviceTokenUrl.equals(targetOrigin)) {
            conn.setRequestProperty("X-Device-Token", tok);
        }
        conn.setFixedLengthStreamingMode(data.length);

        try {
            try (OutputStream out = conn.getOutputStream()) {
                out.write(data);
                out.flush();
            }
            int code = conn.getResponseCode();
            InputStream respStream = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            String respText = respStream != null
                    ? new String(readBounded(respStream, 64 * 1024), StandardCharsets.UTF_8).trim()
                    : "";
            if (code >= 400) {
                throw new IOException("Burn Relay upload failed (HTTP " + code + "): " + respText);
            }
            JSONObject obj = new JSONObject(respText);
            if (!obj.optBoolean("ok", false)) {
                throw new IOException("Burn Relay error: " + obj.optString("error", respText));
            }
            String viewUrl = baseUrl + obj.getString("view_path");
            String deleteUrl = baseUrl + obj.getString("delete_path");
            int grantedViews = obj.optInt("max_views", safeViews);
            return new RelayResult(viewUrl, deleteUrl, "burn-relay", data.length, grantedViews);
        } catch (JSONException e) {
            throw new IOException("Invalid JSON response from Burn Relay.", e);
        } finally {
            conn.disconnect();
        }
    }

    public static boolean destroyBurnLink(String deleteUrl) throws IOException {
        if (!isHttpsOrHttpUrl(deleteUrl)) {
            throw new IOException("No valid destroy URL.");
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(deleteUrl).openConnection();
        conn.setRequestMethod("DELETE");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        try {
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] buildMultipartHeader(
            String boundary,
            String[] extraNames,
            String[] extraValues,
            String fileField,
            String safeName,
            String mimeType
    ) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < extraNames.length; i++) {
            sb.append("--").append(boundary).append("\r\n");
            sb.append("Content-Disposition: form-data; name=\"").append(extraNames[i]).append("\"\r\n\r\n");
            sb.append(extraValues[i]).append("\r\n");
        }
        sb.append("--").append(boundary).append("\r\n");
        sb.append("Content-Disposition: form-data; name=\"").append(fileField)
                .append("\"; filename=\"").append(safeName).append("\"\r\n");
        sb.append("Content-Type: ").append(mimeType).append("\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static HttpURLConnection openConnection(String url, Map<String, String> headers) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        boolean hasUserAgent = false;
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || v == null || k.trim().isEmpty()) continue;
                if (k.equalsIgnoreCase("user-agent")) hasUserAgent = true;
                conn.setRequestProperty(k, v);
            }
        }
        if (!hasUserAgent) {
            conn.setRequestProperty("User-Agent", USER_AGENT);
        }
        return conn;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("File exceeded the in-RAM limit (" + (maxBytes / (1024 * 1024)) + " MB).");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String extractOgVideo(String html) {
        Matcher m1 = OG_VIDEO_PATTERN.matcher(html);
        if (m1.find()) {
            return unescapeBasicHtml(m1.group(1).trim());
        }
        Matcher m2 = OG_VIDEO_REV_PATTERN.matcher(html);
        if (m2.find()) {
            return unescapeBasicHtml(m2.group(1).trim());
        }
        return null;
    }

    private static String unescapeBasicHtml(String s) {
        return s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'");
    }

    private static String parseTmpfilesUrl(String rawJson) throws IOException {
        if (!rawJson.contains("\"success\"")) {
            throw new IOException("tmpfiles upload failed: " + rawJson);
        }
        Matcher m = TMPFILES_URL_PATTERN.matcher(rawJson);
        if (!m.find()) {
            throw new IOException("tmpfiles response missing URL: " + rawJson);
        }
        String url = m.group(1).replace("\\/", "/").trim();
        if (url.startsWith("https://tmpfiles.org/") && !url.startsWith("https://tmpfiles.org/dl/")) {
            return url.replaceFirst("https://tmpfiles.org/", "https://tmpfiles.org/dl/");
        }
        if (url.startsWith("http://tmpfiles.org/") && !url.startsWith("http://tmpfiles.org/dl/")) {
            return url.replaceFirst("http://tmpfiles.org/", "https://tmpfiles.org/dl/");
        }
        return url;
    }

    private static String guessFilename(String url, String mimeType) {
        try {
            String path = URI.create(url).getPath();
            if (path != null) {
                int slash = path.lastIndexOf('/');
                String last = (slash >= 0) ? path.substring(slash + 1) : path;
                if (!last.isEmpty() && last.contains(".")) {
                    return last;
                }
            }
        } catch (IllegalArgumentException ignored) {
            // fall through to default
        }
        if (mimeType.contains("webm")) return "video.webm";
        if (mimeType.contains("quicktime")) return "video.mov";
        if (mimeType.contains("jpeg")) return "image.jpg";
        if (mimeType.contains("png")) return "image.png";
        return "video.mp4";
    }

    private static String safeLower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.US);
    }
}
