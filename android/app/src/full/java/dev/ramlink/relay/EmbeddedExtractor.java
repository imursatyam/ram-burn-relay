package dev.ramlink.relay;

import android.content.Context;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLException;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.mapper.VideoInfo;

/**
 * Full flavor: embeds yt-dlp directly on-device via youtubedl-android (same engine as Seal).
 * No redirect to external apps. Note: does not bypass login walls, CAPTCHAs, or rate limits.
 */
public final class EmbeddedExtractor {
    private static volatile boolean initialized = false;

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

    public static String resolveDirectVideoUrl(Context context, String pageUrl) {
        if (context == null || pageUrl == null || pageUrl.trim().isEmpty()) {
            return null;
        }
        try {
            ensureInit(context);
            YoutubeDLRequest request = new YoutubeDLRequest(pageUrl.trim());
            request.addOption("-f", "b[ext=mp4]/b");
            request.addOption("--no-playlist");
            VideoInfo info = YoutubeDL.getInstance().getInfo(request);
            if (info != null && info.getUrl() != null && info.getUrl().startsWith("https://")) {
                return info.getUrl();
            }
        } catch (Exception ignored) {
            // Fall through to clear error message in RelayClient.
        }
        return null;
    }
}
