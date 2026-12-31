package dev.ramlink.relay;

import android.content.Context;

/**
 * Lite flavor: zero external dependencies.
 * Relies on direct HTTPS video URLs, public og:video tags, or picked/shared video files.
 */
public final class EmbeddedExtractor {
    private EmbeddedExtractor() {}

    public static boolean isAvailable() {
        return false;
    }

    public static String resolveDirectVideoUrl(Context context, String pageUrl) {
        return null;
    }
}
