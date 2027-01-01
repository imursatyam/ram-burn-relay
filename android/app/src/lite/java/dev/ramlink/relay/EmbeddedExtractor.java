package dev.ramlink.relay;

import android.content.Context;

import java.util.Collections;
import java.util.Map;

/**
 * Lite flavor: zero external dependencies.
 * Relies on direct HTTPS video URLs, public og:video tags, or picked/shared video files.
 */
public final class EmbeddedExtractor {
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
        return false;
    }

    public static ExtractionResult resolve(Context context, String pageUrl) {
        return new ExtractionResult(null, null, null);
    }

    public static String updateEngine(Context context) throws Exception {
        return "Lite flavor does not include yt-dlp.";
    }
}
