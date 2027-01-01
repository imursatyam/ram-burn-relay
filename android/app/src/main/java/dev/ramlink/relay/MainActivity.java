package dev.ramlink.relay;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Single-screen dark-mode UI for RAM Link Relay.
 * Supports pasting/sharing URLs and picking/sharing video files directly into RAM.
 */
public class MainActivity extends Activity {
    private static final int REQ_PICK_MEDIA = 1001;
    private static final String[] HOSTS = {"burn-relay", "litterbox", "tmpfiles", "catbox", "0x0"};
    private static final String[] EXPIRIES = {"1h", "12h", "24h", "72h"};
    private static final int DEFAULT_MAX_VIEWS = 2;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private EditText urlInput;
    private EditText burnUrlInput;
    private Spinner hostSpinner;
    private Spinner expireSpinner;
    private Button relayUrlBtn;
    private Button pickFileBtn;
    private Button updateBtn;
    private TextView statusView;
    private TextView resultUrlView;
    private LinearLayout resultCard;
    private Button copyBtn;
    private Button shareBtn;
    private Button destroyBtn;
    private String lastPublicUrl = "";
    private String lastDeleteUrl = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0D1016"));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(28), pad, pad);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(22), dp(20), dp(22));
        card.setBackground(roundRect("#151A24", "#252D3D", dp(16)));

        TextView title = new TextView(this);
        title.setText("RAM Link Relay");
        title.setTextColor(Color.parseColor("#EEF2F7"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Streams a direct video URL or shared/picked video into RAM (max 64 MB, no disk copy) and returns a public link.");
        sub.setTextColor(Color.parseColor("#9AA5B8"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        sub.setPadding(0, dp(6), 0, dp(16));
        card.addView(sub);

        TextView urlLabel = label("Video or Direct Media URL");
        card.addView(urlLabel);

        urlInput = new EditText(this);
        urlInput.setHint("https://...");
        urlInput.setHintTextColor(Color.parseColor("#64748B"));
        urlInput.setTextColor(Color.parseColor("#EEF2F7"));
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setSingleLine(true);
        urlInput.setPadding(dp(12), dp(12), dp(12), dp(12));
        urlInput.setBackground(roundRect("#0D1016", "#2E374B", dp(10)));
        card.addView(urlInput, matchWrap(0, dp(6), 0, dp(12)));

        card.addView(label("Burn Relay Server URL (for 2-view self-destruct)"));
        burnUrlInput = new EditText(this);
        burnUrlInput.setHint("https://your-burn-relay.example.com");
        burnUrlInput.setHintTextColor(Color.parseColor("#64748B"));
        burnUrlInput.setTextColor(Color.parseColor("#EEF2F7"));
        burnUrlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        burnUrlInput.setSingleLine(true);
        burnUrlInput.setPadding(dp(12), dp(12), dp(12), dp(12));
        burnUrlInput.setBackground(roundRect("#0D1016", "#2E374B", dp(10)));
        card.addView(burnUrlInput, matchWrap(0, dp(6), 0, dp(12)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout hostCol = new LinearLayout(this);
        hostCol.setOrientation(LinearLayout.VERTICAL);
        hostCol.addView(label("Host"));
        hostSpinner = makeSpinner(HOSTS);
        hostSpinner.setSelection(1); // default to litterbox (works out of the box); switch to burn-relay when server URL is set
        hostCol.addView(hostSpinner, matchWrap(0, dp(6), 0, 0));

        LinearLayout expCol = new LinearLayout(this);
        expCol.setOrientation(LinearLayout.VERTICAL);
        expCol.addView(label("Expiry (Litterbox)"));
        expireSpinner = makeSpinner(EXPIRIES);
        expireSpinner.setSelection(0); // 1h default
        expCol.addView(expireSpinner, matchWrap(0, dp(6), 0, 0));

        LinearLayout.LayoutParams leftP = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        leftP.rightMargin = dp(8);
        LinearLayout.LayoutParams rightP = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        rightP.leftMargin = dp(8);
        row.addView(hostCol, leftP);
        row.addView(expCol, rightP);
        card.addView(row, matchWrap(0, 0, 0, dp(16)));

        relayUrlBtn = primaryButton("Fetch URL in RAM & Create Link");
        relayUrlBtn.setOnClickListener(v -> startUrlRelay(urlInput.getText().toString()));
        card.addView(relayUrlBtn, matchWrap(0, 0, 0, dp(10)));

        pickFileBtn = secondaryButton("Pick Video File (Upload from RAM)");
        pickFileBtn.setOnClickListener(v -> openFilePicker());
        card.addView(pickFileBtn, matchWrap(0, 0, 0, dp(10)));

        updateBtn = secondaryButton("Update yt-dlp");
        updateBtn.setOnClickListener(v -> startEngineUpdate());
        updateBtn.setVisibility(EmbeddedExtractor.isAvailable() ? View.VISIBLE : View.GONE);
        card.addView(updateBtn, matchWrap(0, 0, 0, dp(14)));

        statusView = new TextView(this);
        statusView.setTextColor(Color.parseColor("#CBD5E1"));
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setVisibility(View.GONE);
        statusView.setPadding(dp(12), dp(10), dp(12), dp(10));
        statusView.setBackground(roundRect("#0D1016", "#252D3D", dp(10)));
        card.addView(statusView, matchWrap(0, 0, 0, dp(12)));

        resultCard = new LinearLayout(this);
        resultCard.setOrientation(LinearLayout.VERTICAL);
        resultCard.setPadding(dp(14), dp(14), dp(14), dp(14));
        resultCard.setBackground(roundRect("#0D1016", "#2563EB", dp(12)));
        resultCard.setVisibility(View.GONE);

        TextView rLabel = new TextView(this);
        rLabel.setText("Public Link Ready");
        rLabel.setTextColor(Color.parseColor("#93C5FD"));
        rLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        rLabel.setTypeface(Typeface.DEFAULT_BOLD);
        resultCard.addView(rLabel);

        resultUrlView = new TextView(this);
        resultUrlView.setTextColor(Color.parseColor("#EEF2F7"));
        resultUrlView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        resultUrlView.setTextIsSelectable(true);
        resultUrlView.setPadding(0, dp(6), 0, dp(12));
        resultCard.addView(resultUrlView);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        copyBtn = primaryButton("Copy Link");
        copyBtn.setOnClickListener(v -> copyLastLink());
        shareBtn = secondaryButton("Share Link");
        shareBtn.setOnClickListener(v -> shareLastLink());
        actionRow.addView(copyBtn, leftP);
        actionRow.addView(shareBtn, rightP);
        resultCard.addView(actionRow);

        destroyBtn = dangerButton("Destroy Link Now (Wipe from RAM)");
        destroyBtn.setVisibility(View.GONE);
        destroyBtn.setOnClickListener(v -> destroyLastLink());
        resultCard.addView(destroyBtn, matchWrap(0, dp(10), 0, 0));

        card.addView(resultCard);

        TextView tip = new TextView(this);
        tip.setText("Tip: You can share a video directly from Gallery or a URL from any app to RAM Link Relay. Free public hosts make links accessible to anyone with the URL.");
        tip.setTextColor(Color.parseColor("#64748B"));
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tip.setPadding(0, dp(16), 0, 0);
        tip.setGravity(Gravity.START);
        card.addView(tip);

        root.addView(card, matchWrap(0, 0, 0, 0));
        scroll.addView(root);
        return scroll;
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) {
            return;
        }
        String type = intent.getType();
        if (type != null && type.startsWith("text/")) {
            String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (shared != null && !shared.trim().isEmpty()) {
                String extracted = extractFirstUrl(shared);
                urlInput.setText(extracted != null ? extracted : shared.trim());
                if (extracted != null) {
                    startUrlRelay(extracted);
                }
            }
        } else if (type != null && type.startsWith("video/")) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) {
                startUriRelay(uri);
            }
        }
    }

    private void openFilePicker() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType("video/*");
        startActivityForResult(pick, REQ_PICK_MEDIA);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_MEDIA && resultCode == RESULT_OK && data != null && data.getData() != null) {
            startUriRelay(data.getData());
        }
    }

    private void startUrlRelay(String url) {
        final String host = HOSTS[hostSpinner.getSelectedItemPosition()];
        final String expire = EXPIRIES[expireSpinner.getSelectedItemPosition()];
        final String burnBase = burnUrlInput.getText().toString().trim();
        setBusy(true);
        showStatus("Starting...", false);
        resultCard.setVisibility(View.GONE);
        destroyBtn.setVisibility(View.GONE);

        executor.execute(() -> {
            try {
                RelayClient.RelayResult res = RelayClient.relayUrl(
                        getApplicationContext(),
                        url,
                        host,
                        expire,
                        burnBase,
                        DEFAULT_MAX_VIEWS,
                        msg -> mainHandler.post(() -> showStatus(msg, false))
                );
                mainHandler.post(() -> showSuccess(res));
            } catch (Exception e) {
                mainHandler.post(() -> showStatus(e.getMessage() != null ? e.getMessage() : "Relay failed.", true));
            } finally {
                mainHandler.post(() -> setBusy(false));
            }
        });
    }

    private void startUriRelay(Uri uri) {
        final String host = HOSTS[hostSpinner.getSelectedItemPosition()];
        final String expire = EXPIRIES[expireSpinner.getSelectedItemPosition()];
        final String burnBase = burnUrlInput.getText().toString().trim();
        final String name = queryDisplayName(uri);
        final String mime = getContentResolver().getType(uri);
        setBusy(true);
        showStatus("Reading " + name + " into RAM...", false);
        resultCard.setVisibility(View.GONE);
        destroyBtn.setVisibility(View.GONE);

        executor.execute(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    throw new IllegalStateException("Could not open selected file.");
                }
                RelayClient.RelayResult res = RelayClient.relayStream(
                        in,
                        name,
                        mime,
                        host,
                        expire,
                        burnBase,
                        DEFAULT_MAX_VIEWS,
                        msg -> mainHandler.post(() -> showStatus(msg, false))
                );
                mainHandler.post(() -> showSuccess(res));
            } catch (Exception e) {
                mainHandler.post(() -> showStatus(e.getMessage() != null ? e.getMessage() : "Upload failed.", true));
            } finally {
                mainHandler.post(() -> setBusy(false));
            }
        });
    }

    private void showSuccess(RelayClient.RelayResult res) {
        lastPublicUrl = res.publicUrl;
        lastDeleteUrl = res.deleteUrl;
        double mb = res.sizeBytes / (1024.0 * 1024.0);
        if (res.maxViews > 0) {
            showStatus(String.format(Locale.US, "Done — %.2f MB in RAM (%d-view limit, self-destructs).", mb, res.maxViews), false);
        } else {
            showStatus(String.format(Locale.US, "Done — %.2f MB uploaded via RAM to %s.", mb, res.host), false);
        }
        resultUrlView.setText(res.publicUrl);
        destroyBtn.setVisibility(res.deleteUrl.isEmpty() ? View.GONE : View.VISIBLE);
        resultCard.setVisibility(View.VISIBLE);
    }

    private void destroyLastLink() {
        if (lastDeleteUrl.isEmpty()) return;
        final String del = lastDeleteUrl;
        setBusy(true);
        showStatus("Destroying link from RAM...", false);
        executor.execute(() -> {
            try {
                boolean removed = RelayClient.destroyBurnLink(del);
                mainHandler.post(() -> {
                    showStatus(removed ? "Link destroyed from RAM." : "Link was already expired or destroyed.", false);
                    resultCard.setVisibility(View.GONE);
                    destroyBtn.setVisibility(View.GONE);
                    lastPublicUrl = "";
                    lastDeleteUrl = "";
                });
            } catch (Exception e) {
                mainHandler.post(() -> showStatus("Destroy failed: " + e.getMessage(), true));
            } finally {
                mainHandler.post(() -> setBusy(false));
            }
        });
    }

    private void startEngineUpdate() {
        setBusy(true);
        showStatus("Checking for yt-dlp update...", false);
        executor.execute(() -> {
            try {
                String msg = EmbeddedExtractor.updateEngine(getApplicationContext());
                mainHandler.post(() -> showStatus(msg, false));
            } catch (Exception e) {
                String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                mainHandler.post(() -> showStatus("yt-dlp update failed: " + err, true));
            } finally {
                mainHandler.post(() -> setBusy(false));
            }
        });
    }

    private void showStatus(String message, boolean isError) {
        statusView.setVisibility(View.VISIBLE);
        statusView.setText(message);
        if (isError) {
            statusView.setTextColor(Color.parseColor("#FECACA"));
            statusView.setBackground(roundRect("#241316", "#7F1D1D", dp(10)));
        } else {
            statusView.setTextColor(Color.parseColor("#CBD5E1"));
            statusView.setBackground(roundRect("#0D1016", "#252D3D", dp(10)));
        }
    }

    private void setBusy(boolean busy) {
        relayUrlBtn.setEnabled(!busy);
        pickFileBtn.setEnabled(!busy);
        updateBtn.setEnabled(!busy);
        destroyBtn.setEnabled(!busy);
        hostSpinner.setEnabled(!busy);
        expireSpinner.setEnabled(!busy);
    }

    private void copyLastLink() {
        if (lastPublicUrl.isEmpty()) return;
        ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cb != null) {
            cb.setPrimaryClip(ClipData.newPlainText("Public video link", lastPublicUrl));
            Toast.makeText(this, "Copied public link", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareLastLink() {
        if (lastPublicUrl.isEmpty()) return;
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_TEXT, lastPublicUrl);
        startActivity(Intent.createChooser(share, "Share public link"));
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.isEmpty()) return n;
                }
            }
        } catch (Exception ignored) {
            // fall through
        }
        return "video.mp4";
    }

    private static String extractFirstUrl(String text) {
        for (String token : text.split("\\s+")) {
            if (token.startsWith("https://") || token.startsWith("http://")) {
                return token;
            }
        }
        return null;
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#C7D0DF"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        return tv;
    }

    private Spinner makeSpinner(String[] items) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(adapter);
        sp.setBackground(roundRect("#0D1016", "#2E374B", dp(10)));
        sp.setPadding(dp(8), dp(8), dp(8), dp(8));
        return sp;
    }

    private Button primaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundRect("#3B82F6", "#3B82F6", dp(10)));
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        return b;
    }

    private Button secondaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor("#E2E8F0"));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setBackground(roundRect("#212938", "#33405A", dp(10)));
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        return b;
    }

    private Button dangerButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor("#FECACA"));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundRect("#7F1D1D", "#991B1B", dp(10)));
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        return b;
    }

    private GradientDrawable roundRect(String fillHex, String strokeHex, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(fillHex));
        d.setStroke(dp(1), Color.parseColor(strokeHex));
        d.setCornerRadius(radiusPx);
        return d;
    }

    private LinearLayout.LayoutParams matchWrap(int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        p.setMargins(l, t, r, b);
        return p;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()
        ));
    }
}
