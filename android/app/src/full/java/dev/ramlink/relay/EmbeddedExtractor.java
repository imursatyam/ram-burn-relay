package dev.ramlink.relay;

import android.content.Context;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLException;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.mapper.VideoFormat;
import com.yausername.youtubedl_android.mapper.VideoInfo;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Full flavor: embeds yt-dlp directly on-device via youtubedl-android (same engine as Seal).
 * No redirect to external apps. Note: does not bypass login walls, CAPTCHAs, or rate limits.
 */
public final class EmbeddedExtractor {
    private static volatile boolean initialized = false;

    public static final class ExtractionResult {
        public final String url;
        public final Map<String, String> headers;
        public final String error;

        public ExtractionResult(String url, Map<String, String> headers, String error) {
            this.url = url;
            this.headers = headers != null ? headers : Collections.emptyMap();
            this.error = error;
        }
    }

    private EmbeddedExtractor() {}

    public static boolean isAvailable() {
        return true;
    }

    private static synchronized void ensureInit(Context context) throws YoutubeDLException {
        if (!initialized) {
            YoutubeDL.getInstance().init(context.getApplicationContext());
            initialized = true;
        }
    }

    public static ExtractionResult resolve(Context context, String pageUrl) {
        if (context == null || pageUrl == null || pageUrl.trim().isEmpty()) {
            return new ExtractionResult(null, null, "Empty URL.");
        }
        try {
            ensureInit(context);
            YoutubeDLRequest request = new YoutubeDLRequest(pageUrl.trim());
            request.addOption("-f", "b[ext=mp4]/b/best");
            request.addOption("--no-playlist");
            VideoInfo info = YoutubeDL.getInstance().getInfo(request);
            if (info == null) {
                return new ExtractionResult(null, null, "yt-dlp returned no media info.");
            }
            Map<String, String> headers = info.getHttpHeaders() != null
                    ? new HashMap<>(info.getHttpHeaders())
                    : Collections.emptyMap();

            String direct = info.getUrl();
            if (direct != null && direct.startsWith("https://")) {
                return new ExtractionResult(direct, headers, null);
            }
            String fallback = firstHttpsFormatUrl(info.getRequestedFormats());
            if (fallback == null) {
                fallback = firstHttpsFormatUrl(info.getFormats());
            }
            if (fallback != null) {
                return new ExtractionResult(fallback, headers, null);
            }
            return new ExtractionResult(null, null, "yt-dlp found media info but no direct https:// stream URL.");
        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg == null || msg.trim().isEmpty()) {
                msg = e.getClass().getSimpleName();
            }
            return new ExtractionResult(null, null, msg.trim());
        }
    }

    public static String updateEngine(Context context) throws Exception {
        ensureInit(context);
        YoutubeDL.UpdateStatus status = YoutubeDL.getInstance().updateYoutubeDL(
                context.getApplicationContext(),
                YoutubeDL.UpdateChannel._STABLE
        );
        String ver = YoutubeDL.getInstance().version(context.getApplicationContext());
        if (status == YoutubeDL.UpdateStatus.DONE) {
            return "Updated yt-dlp" + (ver != null ? " to " + ver : "") + ".";
        }
        if (status == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) {
            return "yt-dlp is already up to date" + (ver != null ? " (" + ver + ")" : "") + ".";
        }
        return "yt-dlp update check finished" + (ver != null ? " (" + ver + ")" : "") + ".";
    }

    private static String firstHttpsFormatUrl(List<VideoFormat> formats) {
        if (formats == null) return null;
        for (int i = formats.size() - 1; i >= 0; i--) {
            VideoFormat f = formats.get(i);
            if (f != null && f.getUrl() != null && f.getUrl().startsWith("https://")) {
                return f.getUrl();
            }
        }
        return null;
    }
}
