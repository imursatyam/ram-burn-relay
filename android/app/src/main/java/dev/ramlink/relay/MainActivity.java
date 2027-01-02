package dev.ramlink.relay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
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
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RAM Burn Relay v1.3.0 — modern dark-mode UI with:
 * - Proper logo & branding (by Satyam / imursatyam)
 * - Multi-host upload + automatic active server selection
 * - Built-in on-device Burn Relay server ("Your Own Server")
 * - 2-side 6-digit OTP pairing (max 4 devices) + Direct Share to connected AI
 * - Copyable setup script + step-by-step guide
 * - Credits & optional support / good-health footer
 */
public class MainActivity extends Activity {
    private static final int REQ_PICK_MEDIA = 1001;
    private static final String PREFS_NAME = "ram_burn_relay_prefs";
    private static final String KEY_DEVICE_TOKEN = "device_token";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_PAIRED_URL = "paired_url";
    private static final String KEY_DIRECT_SHARE = "direct_share_auto";
    private static final String[] HOSTS = {
            "auto", "burn-relay", "tmpfiles", "litterbox", "uguu", "catbox", "0x0", "bashupload"
    };
    private static final String[] EXPIRIES = {"1h", "12h", "24h", "72h"};
    private static final int DEFAULT_MAX_VIEWS = 2;
    private static final String SUPPORT_URI = "upi://pay?pa=sboy60127-1@okicici&pn=imursatyam&cu=INR";
    private static final String REPO_URL = "https://github.com/imursatyam/ram-burn-relay";
    private static final Pattern FIRST_URL = Pattern.compile("(https?://\\S+)", Pattern.CASE_INSENSITIVE);

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final LocalBurnRelayServer localServer = new LocalBurnRelayServer();

    private SharedPreferences prefs;
    private EditText urlInput;
    private EditText burnUrlInput;
    private EditText otpInput;
    private EditText deviceNameInput;
    private CheckBox directShareCheck;
    private CheckBox openUploadsCheck;
    private Spinner hostSpinner;
    private Spinner expireSpinner;
    private Button relayUrlBtn;
    private Button pickFileBtn;
    private Button checkServersBtn;
    private Button updateBtn;
    private Button toggleServerBtn;
    private Button copyScriptBtn;
    private Button guideToggleBtn;
    private Button bindBtn;
    private Button addAiOtpBtn;
    private Button devicesBtn;
    private Button unpairBtn;
    private Button directSendBtn;
    private TextView pairStatusView;
    private TextView serverStatusView;
    private TextView guideContentView;
    private TextView statusView;
    private TextView resultUrlView;
    private TextView resultMetaView;
    private LinearLayout resultCard;
    private Button copyBtn;
    private Button shareBtn;
    private Button destroyBtn;
    private String lastPublicUrl = "";
    private String lastDeleteUrl = "";
    private String lastHost = "";
    private int lastMaxViews = 0;
    private String deviceToken = "";
    private String deviceId = "";
    private String pairedServerUrl = "";
    private boolean guideOpen = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        deviceToken = prefs.getString(KEY_DEVICE_TOKEN, "");
        deviceId = prefs.getString(KEY_DEVICE_ID, "");
        pairedServerUrl = prefs.getString(KEY_PAIRED_URL, "");
        RelayClient.setActiveDeviceToken(deviceToken, pairedServerUrl);
        setContentView(buildUi());
        if (!pairedServerUrl.isEmpty() && burnUrlInput.getText().toString().trim().isEmpty()) {
            burnUrlInput.setText(pairedServerUrl);
        }
        updatePairStatusUi(null);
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
        localServer.stop();
        executor.shutdownNow();
        super.onDestroy();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B1018"));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, dp(22), pad, dp(28));

        // 1. Header Card with Logo + Name + Creator Badge
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(16), dp(14));
        header.setBackground(roundRect("#121926", "#1F2A3E", dp(16)));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.app_logo);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(50), dp(50));
        logoLp.rightMargin = dp(14);
        header.addView(logo, logoLp);

        LinearLayout headerText = new LinearLayout(this);
        headerText.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("RAM Burn Relay");
        title.setTextColor(Color.parseColor("#F1F5F9"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        headerText.addView(title);

        TextView subtitle = new TextView(this);
        String flavorTag = EmbeddedExtractor.isAvailable() ? "Full (yt-dlp)" : "Lite";
        subtitle.setText("v1.4.1 · " + flavorTag + " · Built by imursatyam");
        subtitle.setTextColor(Color.parseColor("#38BDF8"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subtitle.setPadding(0, dp(2), 0, 0);
        headerText.addView(subtitle);

        header.addView(headerText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header, matchWrap(0, 0, 0, dp(12)));

        // 2. Main Relay Card
        LinearLayout card = cardContainer();
        card.addView(sectionTitle("SEND VIDEO TO AI (IN-RAM, ZERO DISK)"));

        card.addView(label("Video or Direct Media URL"));
        urlInput = styledInput("https://... (or share directly from any app)");
        card.addView(urlInput, matchWrap(0, dp(6), 0, dp(12)));

        card.addView(label("Burn Relay Server URL (optional — auto-filled if started below)"));
        burnUrlInput = styledInput("http://192.168.x.x:8788 or https://your-relay.com");
        card.addView(burnUrlInput, matchWrap(0, dp(6), 0, dp(12)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams leftP = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        leftP.rightMargin = dp(6);
        LinearLayout.LayoutParams rightP = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        rightP.leftMargin = dp(6);

        LinearLayout hostCol = new LinearLayout(this);
        hostCol.setOrientation(LinearLayout.VERTICAL);
        hostCol.addView(label("Host (auto = active server)"));
        hostSpinner = makeSpinner(HOSTS);
        hostSpinner.setSelection(0); // default to auto
        hostCol.addView(hostSpinner, matchWrap(0, dp(6), 0, 0));

        LinearLayout expCol = new LinearLayout(this);
        expCol.setOrientation(LinearLayout.VERTICAL);
        expCol.addView(label("Expiry (Litterbox)"));
        expireSpinner = makeSpinner(EXPIRIES);
        expireSpinner.setSelection(0);
        expCol.addView(expireSpinner, matchWrap(0, dp(6), 0, 0));

        row.addView(hostCol, leftP);
        row.addView(expCol, rightP);
        card.addView(row, matchWrap(0, 0, 0, dp(14)));

        relayUrlBtn = accentButton("Fetch URL in RAM & Create Link", "#0EA5E9", "#082F49");
        relayUrlBtn.setOnClickListener(v -> startUrlRelay(urlInput.getText().toString()));
        card.addView(relayUrlBtn, matchWrap(0, 0, 0, dp(10)));

        LinearLayout secRow = new LinearLayout(this);
        secRow.setOrientation(LinearLayout.HORIZONTAL);
        pickFileBtn = secondaryButton("Pick Video");
        pickFileBtn.setOnClickListener(v -> openFilePicker());
        checkServersBtn = secondaryButton("Check Servers");
        checkServersBtn.setOnClickListener(v -> startServerCheck());
        secRow.addView(pickFileBtn, leftP);
        secRow.addView(checkServersBtn, rightP);
        card.addView(secRow, matchWrap(0, 0, 0, dp(10)));

        updateBtn = secondaryButton("Update yt-dlp Engine (Latest)");
        updateBtn.setOnClickListener(v -> startEngineUpdate());
        updateBtn.setVisibility(EmbeddedExtractor.isAvailable() ? View.VISIBLE : View.GONE);
        card.addView(updateBtn, matchWrap(0, 0, 0, dp(10)));

        statusView = new TextView(this);
        statusView.setTextColor(Color.parseColor("#CBD5E1"));
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        statusView.setVisibility(View.GONE);
        statusView.setPadding(dp(12), dp(10), dp(12), dp(10));
        statusView.setBackground(roundRect("#0B1018", "#253147", dp(10)));
        card.addView(statusView, matchWrap(0, dp(4), 0, 0));

        root.addView(card, matchWrap(0, 0, 0, dp(12)));

        // 3. Result Card
        resultCard = new LinearLayout(this);
        resultCard.setOrientation(LinearLayout.VERTICAL);
        resultCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        resultCard.setBackground(roundRect("#0D1B2A", "#38BDF8", dp(14)));
        resultCard.setVisibility(View.GONE);

        TextView rLabel = new TextView(this);
        rLabel.setText("LINK READY");
        rLabel.setTextColor(Color.parseColor("#7DD3FC"));
        rLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        rLabel.setTypeface(Typeface.DEFAULT_BOLD);
        resultCard.addView(rLabel);

        resultMetaView = new TextView(this);
        resultMetaView.setTextColor(Color.parseColor("#94A3B8"));
        resultMetaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        resultMetaView.setPadding(0, dp(2), 0, dp(4));
        resultCard.addView(resultMetaView);

        resultUrlView = new TextView(this);
        resultUrlView.setTextColor(Color.parseColor("#F8FAFC"));
        resultUrlView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        resultUrlView.setTextIsSelectable(true);
        resultUrlView.setPadding(0, dp(4), 0, dp(12));
        resultCard.addView(resultUrlView);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        copyBtn = accentButton("Copy Link", "#2563EB", "#FFFFFF");
        copyBtn.setOnClickListener(v -> copyText("RAM Burn Relay Link", lastPublicUrl, "Link copied!"));
        shareBtn = secondaryButton("Share Link");
        shareBtn.setOnClickListener(v -> shareLastLink());
        actionRow.addView(copyBtn, leftP);
        actionRow.addView(shareBtn, rightP);
        resultCard.addView(actionRow);

        destroyBtn = dangerButton("Destroy Link Now (Wipe from RAM)");
        destroyBtn.setVisibility(View.GONE);
        destroyBtn.setOnClickListener(v -> destroyLastLink());
        resultCard.addView(destroyBtn, matchWrap(0, dp(10), 0, 0));

        directSendBtn = accentButton("Send Directly to Connected AI", "#10B981", "#052E16");
        directSendBtn.setVisibility(View.GONE);
        directSendBtn.setOnClickListener(v -> sendLastLinkDirectToAi());
        resultCard.addView(directSendBtn, matchWrap(0, dp(10), 0, 0));

        root.addView(resultCard, matchWrap(0, 0, 0, dp(12)));

        // 4. Your Own Server Card (Built-in + Script + Steps)
        LinearLayout serverCard = cardContainer();
        serverCard.addView(sectionTitle("YOUR OWN BURN RELAY SERVER"));

        serverStatusView = new TextView(this);
        serverStatusView.setText("○ Local server stopped (home / trusted Wi-Fi only)");
        serverStatusView.setTextColor(Color.parseColor("#94A3B8"));
        serverStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        serverStatusView.setPadding(dp(12), dp(9), dp(12), dp(9));
        serverStatusView.setBackground(roundRect("#0B1018", "#253147", dp(10)));
        serverCard.addView(serverStatusView, matchWrap(0, dp(6), 0, dp(10)));

        LinearLayout srvBtnRow = new LinearLayout(this);
        srvBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleServerBtn = accentButton("Start Your Own Server", "#F97316", "#1C0A00");
        toggleServerBtn.setOnClickListener(v -> toggleLocalServer());
        copyScriptBtn = secondaryButton("Copy Server Script");
        copyScriptBtn.setOnClickListener(v -> copyText("Burn Relay Script", LocalBurnRelayServer.getSetupScript(), "Server script copied!"));
        srvBtnRow.addView(toggleServerBtn, leftP);
        srvBtnRow.addView(copyScriptBtn, rightP);
        serverCard.addView(srvBtnRow, matchWrap(0, 0, 0, dp(10)));

        openUploadsCheck = new CheckBox(this);
        openUploadsCheck.setText("Allow uploads without pairing (trusted Wi-Fi only)");
        openUploadsCheck.setTextColor(Color.parseColor("#CBD5E1"));
        openUploadsCheck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        openUploadsCheck.setChecked(false);
        openUploadsCheck.setOnCheckedChangeListener((btn, checked) -> localServer.setOpenUploads(checked));
        serverCard.addView(openUploadsCheck, matchWrap(0, 0, 0, dp(8)));

        guideToggleBtn = secondaryButton("How to Get Your Own Server (Steps) ▾");
        guideToggleBtn.setOnClickListener(v -> toggleGuide());
        serverCard.addView(guideToggleBtn, matchWrap(0, 0, 0, 0));

        guideContentView = new TextView(this);
        guideContentView.setVisibility(View.GONE);
        guideContentView.setTextColor(Color.parseColor("#CBD5E1"));
        guideContentView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        guideContentView.setLineSpacing(dp(2), 1.0f);
        guideContentView.setPadding(dp(12), dp(12), dp(12), dp(12));
        guideContentView.setBackground(roundRect("#0B1018", "#253147", dp(10)));
        guideContentView.setText(
                "Option 1 — Right Inside This App (LAN / Wi-Fi)\n"
                + "• Tap 'Start Your Own Server' above (use on trusted Wi-Fi only).\n"
                + "• It starts a 2-view self-destruct server in RAM on port 8788 and fills the URL field automatically.\n"
                + "• Keep the app open while your AI/PC on the same Wi-Fi fetches the link.\n\n"
                + "Option 2 — Free on Termux / Laptop (1 Command)\n"
                + "• Tap 'Copy Server Script' above and run it in Termux or terminal.\n"
                + "• Or run: python3 server/burn_relay.py --host 0.0.0.0 --port 8788\n"
                + "• Add --require-pairing so ONLY your OTP-bound devices can upload or receive Direct Shares.\n\n"
                + "Option 3 — Public HTTPS Link (Works Anywhere)\n"
                + "• Pair with Cloudflare Tunnel:\n"
                + "  cloudflared tunnel --url http://127.0.0.1:8788\n"
                + "• Or deploy the repo's server/ folder to Render, Railway, or Google Cloud Run (free tier).\n"
                + "• Paste the https:// URL into 'Burn Relay Server URL' and select 'auto' or 'burn-relay'."
        );
        serverCard.addView(guideContentView, matchWrap(0, dp(10), 0, 0));

        root.addView(serverCard, matchWrap(0, 0, 0, dp(12)));

        // 4b. 2-Side OTP Pairing & Direct Share Card (Max 4 Devices)
        LinearLayout pairCard = cardContainer();
        pairCard.addView(sectionTitle("2-SIDE OTP PAIRING & DIRECT SHARE (MAX 4 DEVICES)"));

        pairStatusView = new TextView(this);
        pairStatusView.setText("○ Not bound to an AI server yet (0 / 4 devices)");
        pairStatusView.setTextColor(Color.parseColor("#94A3B8"));
        pairStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        pairStatusView.setPadding(dp(12), dp(9), dp(12), dp(9));
        pairStatusView.setBackground(roundRect("#0B1018", "#253147", dp(10)));
        pairCard.addView(pairStatusView, matchWrap(0, dp(4), 0, dp(10)));

        LinearLayout pairInputs = new LinearLayout(this);
        pairInputs.setOrientation(LinearLayout.HORIZONTAL);
        otpInput = styledInput("6-digit OTP");
        otpInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        deviceNameInput = styledInput("Device name");
        deviceNameInput.setText("My Phone");
        pairInputs.addView(otpInput, leftP);
        pairInputs.addView(deviceNameInput, rightP);
        pairCard.addView(pairInputs, matchWrap(0, 0, 0, dp(10)));

        LinearLayout pairBtnRow1 = new LinearLayout(this);
        pairBtnRow1.setOrientation(LinearLayout.HORIZONTAL);
        bindBtn = accentButton("Bind with OTP", "#10B981", "#052E16");
        bindBtn.setOnClickListener(v -> startBindWithOtp());
        addAiOtpBtn = secondaryButton("Add AI (Get OTP)");
        addAiOtpBtn.setOnClickListener(v -> startRequestNewOtp());
        pairBtnRow1.addView(bindBtn, leftP);
        pairBtnRow1.addView(addAiOtpBtn, rightP);
        pairCard.addView(pairBtnRow1, matchWrap(0, 0, 0, dp(8)));

        LinearLayout pairBtnRow2 = new LinearLayout(this);
        pairBtnRow2.setOrientation(LinearLayout.HORIZONTAL);
        devicesBtn = secondaryButton("Check Devices");
        devicesBtn.setOnClickListener(v -> startCheckDevices());
        unpairBtn = dangerButton("Unpair");
        unpairBtn.setOnClickListener(v -> unpairDevice());
        pairBtnRow2.addView(devicesBtn, leftP);
        pairBtnRow2.addView(unpairBtn, rightP);
        pairCard.addView(pairBtnRow2, matchWrap(0, 0, 0, dp(8)));

        directShareCheck = new CheckBox(this);
        directShareCheck.setText("Auto-send new links directly to connected AI");
        directShareCheck.setTextColor(Color.parseColor("#CBD5E1"));
        directShareCheck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        directShareCheck.setChecked(prefs.getBoolean(KEY_DIRECT_SHARE, true));
        directShareCheck.setOnCheckedChangeListener((btn, checked) ->
                prefs.edit().putBoolean(KEY_DIRECT_SHARE, checked).apply());
        pairCard.addView(directShareCheck, matchWrap(0, dp(2), 0, 0));

        root.addView(pairCard, matchWrap(0, 0, 0, dp(12)));

        // 5. Credits & Support Card
        LinearLayout creditsCard = cardContainer();
        creditsCard.addView(sectionTitle("CREDITS & SUPPORT"));

        TextView creditsText = new TextView(this);
        creditsText.setText(
                "Built with care by Satyam (imursatyam) — open-source for everyone and every AI agent (GNU AGPL-3.0).\n\n"
                + "If this app helps you, consider supporting via Chai below. "
                + "I'm currently not feeling well medically, so any support helps a lot — and if you can't sponsor, simply wishing good health and recovery means the world. ❤️"
        );
        creditsText.setTextColor(Color.parseColor("#CBD5E1"));
        creditsText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        creditsText.setLineSpacing(dp(2), 1.0f);
        creditsCard.addView(creditsText, matchWrap(0, dp(6), 0, dp(12)));

        LinearLayout creditBtnRow = new LinearLayout(this);
        creditBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button chaiBtn = accentButton("☕ Buy me a Chai", "#F59E0B", "#1C1000");
        chaiBtn.setOnClickListener(v -> openExternalUri(SUPPORT_URI, "No UPI app found to open support link."));
        Button ghBtn = secondaryButton("GitHub Repo");
        ghBtn.setOnClickListener(v -> openExternalUri(REPO_URL, "Could not open browser."));
        creditBtnRow.addView(chaiBtn, leftP);
        creditBtnRow.addView(ghBtn, rightP);
        creditsCard.addView(creditBtnRow);

        root.addView(creditsCard);

        scroll.addView(root);
        return scroll;
    }

    private void toggleGuide() {
        guideOpen = !guideOpen;
        guideContentView.setVisibility(guideOpen ? View.VISIBLE : View.GONE);
        guideToggleBtn.setText(guideOpen
                ? "How to Get Your Own Server (Steps) ▴"
                : "How to Get Your Own Server (Steps) ▾");
    }

    private void toggleLocalServer() {
        if (localServer.isRunning()) {
            localServer.stop();
            serverStatusView.setText("○ Local server stopped");
            serverStatusView.setTextColor(Color.parseColor("#94A3B8"));
            toggleServerBtn.setText("Start Your Own Server");
            showStatus("On-device Burn Relay stopped (RAM wiped).", false);
            return;
        }
        final boolean allowOpen = openUploadsCheck != null && openUploadsCheck.isChecked();
        executor.execute(() -> {
            try {
                localServer.setOpenUploads(allowOpen);
                String lanUrl = localServer.start(LocalBurnRelayServer.DEFAULT_PORT);
                String otp = localServer.issueOtpLocal();
                RelayClient.PairResult pair = null;
                if (otp != null) {
                    try {
                        pair = RelayClient.bindWithOtp(lanUrl, otp, "This phone");
                    } catch (Exception ignored) {
                        pair = RelayClient.bindWithOtp(localServer.getLocalUrl(), otp, "This phone");
                    }
                }
                final RelayClient.PairResult finalPair = pair;
                mainHandler.post(() -> {
                    if (finalPair != null) {
                        deviceToken = finalPair.deviceToken;
                        deviceId = finalPair.deviceId;
                        pairedServerUrl = lanUrl;
                        RelayClient.setActiveDeviceToken(deviceToken, lanUrl);
                        prefs.edit()
                                .putString(KEY_DEVICE_TOKEN, deviceToken)
                                .putString(KEY_DEVICE_ID, deviceId)
                                .putString(KEY_PAIRED_URL, lanUrl)
                                .apply();
                        updatePairStatusUi(null);
                    }
                    serverStatusView.setText("● Running in RAM: " + lanUrl + " (2-view self-destruct)");
                    serverStatusView.setTextColor(Color.parseColor("#86EFAC"));
                    toggleServerBtn.setText("Stop Server");
                    burnUrlInput.setText(lanUrl);
                    hostSpinner.setSelection(1); // select burn-relay automatically
                    showStatus("Your own Burn Relay server is live & paired at " + lanUrl, false);
                });
            } catch (Exception e) {
                mainHandler.post(() -> showStatus("Could not start local server: " + e.getMessage(), true));
            }
        });
    }

    private void startServerCheck() {
        final String burnBase = burnUrlInput.getText().toString().trim();
        setBusy(true);
        showStatus("Checking active servers...", false);
        executor.execute(() -> {
            String report = RelayClient.checkServers(burnBase);
            mainHandler.post(() -> {
                showStatus("Server Status:\n" + report, false);
                setBusy(false);
            });
        });
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) {
            return;
        }
        String type = intent.getType();
        if (type != null && type.startsWith("text/")) {
            String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
            intent.setAction(null);
            if (shared != null && !shared.trim().isEmpty()) {
                String extracted = extractFirstUrl(shared);
                urlInput.setText(extracted != null ? extracted : shared.trim());
                showStatus("Link pasted from share sheet. Tap 'Fetch URL in RAM & Create Link' to upload.", false);
            }
        } else if (type != null && type.startsWith("video/")) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            intent.setAction(null);
            if (uri != null) {
                String name = queryDisplayName(uri);
                new AlertDialog.Builder(this)
                        .setTitle("Upload Shared Video?")
                        .setMessage("Send \"" + name + "\" into RAM and create a link using host \"" + HOSTS[hostSpinner.getSelectedItemPosition()] + "\"?")
                        .setPositiveButton("Upload", (d, w) -> startUriRelay(uri))
                        .setNegativeButton("Cancel", null)
                        .show();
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

    private void confirmPublicFallback(RelayClient.PublicFallbackRequiredException req) {
        final String expire = EXPIRIES[expireSpinner.getSelectedItemPosition()];
        new AlertDialog.Builder(this)
                .setTitle("Upload to Public Host?")
                .setMessage(req.reason + "\n\nFree public hosts (tmpfiles, litterbox, etc.) make links accessible to anyone with the URL and do NOT delete after 2 views.\n\nUpload to a public host anyway?")
                .setPositiveButton("Upload to Public Host", (d, w) -> {
                    setBusy(true);
                    showStatus("Uploading to active public host...", false);
                    executor.execute(() -> {
                        try {
                            RelayClient.RelayResult res = RelayClient.uploadPublicFallback(
                                    req.pendingData,
                                    req.filename,
                                    req.mimeType,
                                    expire,
                                    msg -> mainHandler.post(() -> showStatus(msg, false))
                            );
                            mainHandler.post(() -> showSuccess(res));
                        } catch (Exception e) {
                            mainHandler.post(() -> showStatus(e.getMessage() != null ? e.getMessage() : "Public upload failed.", true));
                        } finally {
                            mainHandler.post(() -> setBusy(false));
                        }
                    });
                })
                .setNegativeButton("Cancel", (d, w) -> showStatus("Upload cancelled (kept private — nothing sent to public hosts).", false))
                .show();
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
            } catch (RelayClient.PublicFallbackRequiredException fallback) {
                mainHandler.post(() -> confirmPublicFallback(fallback));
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
            } catch (RelayClient.PublicFallbackRequiredException fallback) {
                mainHandler.post(() -> confirmPublicFallback(fallback));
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
        lastHost = res.host;
        lastMaxViews = res.maxViews;
        double mb = res.sizeBytes / (1024.0 * 1024.0);
        if (res.maxViews > 0) {
            showStatus(String.format(Locale.US, "Done — %.2f MB in RAM on %s (%d-view self-destruct).", mb, res.host, res.maxViews), false);
            resultMetaView.setText(String.format(Locale.US, "Host: %s · %.2f MB · %d views max", res.host, mb, res.maxViews));
        } else {
            showStatus(String.format(Locale.US, "Done — %.2f MB uploaded via RAM to %s.", mb, res.host), false);
            resultMetaView.setText(String.format(Locale.US, "Host: %s · %.2f MB", res.host, mb));
        }
        resultUrlView.setText(res.publicUrl);
        destroyBtn.setVisibility(res.deleteUrl.isEmpty() ? View.GONE : View.VISIBLE);
        boolean canDirectShare = !deviceToken.isEmpty() && !getTargetRelayUrl().isEmpty();
        directSendBtn.setVisibility(canDirectShare ? View.VISIBLE : View.GONE);
        resultCard.setVisibility(View.VISIBLE);

        if (canDirectShare && directShareCheck.isChecked()) {
            sendLastLinkDirectToAi();
        }
    }

    private String getTargetRelayUrl() {
        String typed = burnUrlInput.getText().toString().trim();
        if (!typed.isEmpty()) return typed;
        return pairedServerUrl;
    }

    private void updatePairStatusUi(String overrideText) {
        if (overrideText != null && !overrideText.isEmpty()) {
            pairStatusView.setText(overrideText);
            pairStatusView.setTextColor(deviceToken.isEmpty() ? Color.parseColor("#94A3B8") : Color.parseColor("#86EFAC"));
            return;
        }
        if (deviceToken.isEmpty()) {
            pairStatusView.setText("○ Not bound to an AI server yet (0 / 4 devices)");
            pairStatusView.setTextColor(Color.parseColor("#94A3B8"));
        } else {
            pairStatusView.setText("● Bound to " + pairedServerUrl + " (tap Check Devices for count)");
            pairStatusView.setTextColor(Color.parseColor("#86EFAC"));
        }
    }

    private boolean isPairedTarget(String baseUrl) {
        if (deviceToken.isEmpty() || pairedServerUrl.isEmpty() || baseUrl == null) return false;
        return baseUrl.replaceAll("/+$", "").equalsIgnoreCase(pairedServerUrl.replaceAll("/+$", ""));
    }

    private void startBindWithOtp() {
        final String baseUrl = getTargetRelayUrl();
        final String otp = otpInput.getText().toString().trim();
        final String name = deviceNameInput.getText().toString().trim();
        if (baseUrl.isEmpty()) {
            showStatus("Enter the Burn Relay Server URL first (or start Your Own Server).", true);
            return;
        }
        if (otp.length() != 6) {
            showStatus("Enter the 6-digit OTP shown by your AI / server.", true);
            return;
        }
        setBusy(true);
        showStatus("Binding with 6-digit OTP...", false);
        executor.execute(() -> {
            try {
                RelayClient.PairResult res = RelayClient.bindWithOtp(baseUrl, otp, name);
                mainHandler.post(() -> {
                    deviceToken = res.deviceToken;
                    deviceId = res.deviceId;
                    pairedServerUrl = baseUrl.replaceAll("/+$", "");
                    RelayClient.setActiveDeviceToken(deviceToken, pairedServerUrl);
                    prefs.edit()
                            .putString(KEY_DEVICE_TOKEN, deviceToken)
                            .putString(KEY_DEVICE_ID, deviceId)
                            .putString(KEY_PAIRED_URL, pairedServerUrl)
                            .apply();
                    otpInput.setText("");
                    updatePairStatusUi("● Bound! Connected devices: " + res.connectedDevices + " / " + res.maxDevices);
                    showStatus("Device bound securely (" + res.connectedDevices + "/" + res.maxDevices + "). Direct Share is ready!", false);
                });
            } catch (Exception e) {
                mainHandler.post(() -> showStatus("Pairing failed: " + e.getMessage(), true));
            } finally {
                mainHandler.post(() -> setBusy(false));
            }
        });
    }

    private void startRequestNewOtp() {
        final String baseUrl = getTargetRelayUrl();
        if (localServer.isRunning() && (baseUrl.isEmpty() || baseUrl.equals(localServer.getLanUrl()) || baseUrl.equals(localServer.getLocalUrl()))) {
            String otp = localServer.issueOtpLocal();
            if (otp == null) {
                showStatus("Device limit reached (4/4). Unpair a device first.", true);
                return;
            }
            copyText("Pairing OTP", otp, "OTP copied!");
            updatePairStatusUi("● New AI OTP: " + otp + " (5 min, single-use) · " + localServer.getDeviceCount() + " / 4 devices");
            showStatus("Give this 6-digit OTP to your AI model to bind: " + otp, false);
            return;
        }
        if (baseUrl.isEmpty()) {
            showStatus("Enter your Burn Relay Server URL (or start Your Own Server) first.", true);
            return;
        }
        if (!isPairedTarget(baseUrl)) {
            showStatus("Bind with this server's OTP first before minting a new OTP.", true);
            return;
        }
        setBusy(true);
        showStatus("Generating single-use 6-digit OTP...", false);
        executor.execute(() -> {
            try {
                RelayClient.OtpResult res = RelayClient.requestNewOtp(baseUrl, deviceToken);
                mainHandler.post(() -> {
                    copyText("Pairing OTP", res.otp, "OTP copied!");
                    updatePairStatusUi("● New AI OTP: " + res.otp + " (" + res.expiresIn + "s) · " + res.connectedDevices + " / " + res.maxDevices + " devices");
                    showStatus("Give this 6-digit OTP to another AI model to bind: " + res.otp, false);
                });
            } catch (Exception e) {
                mainHandler.post(() -> showStatus("OTP failed: " + e.getMessage(), true));
            } finally {
                mainHandler.post(() -> setBusy(false));
            }
        });
    }

    private void startCheckDevices() {
        final String baseUrl = getTargetRelayUrl();
        if (baseUrl.isEmpty()) {
            showStatus("Enter your Burn Relay Server URL first.", true);
            return;
        }
        if (!isPairedTarget(baseUrl)) {
            showStatus("Bind with this server's OTP first to view connected devices.", true);
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            try {
                String summary = RelayClient.fetchDevicesSummary(baseUrl, deviceToken);
                mainHandler.post(() -> {
                    updatePairStatusUi(summary);
                    showStatus(summary, false);
                });
            } catch (Exception e) {
                mainHandler.post(() -> showStatus("Device check failed: " + e.getMessage(), true));
            } finally {
                mainHandler.post(() -> setBusy(false));
            }
        });
    }

    private void unpairDevice() {
        final String oldUrl = pairedServerUrl;
        final String oldToken = deviceToken;
        final String oldId = deviceId;
        deviceToken = "";
        deviceId = "";
        pairedServerUrl = "";
        RelayClient.setActiveDeviceToken("", "");
        prefs.edit().remove(KEY_DEVICE_TOKEN).remove(KEY_DEVICE_ID).remove(KEY_PAIRED_URL).apply();
        directSendBtn.setVisibility(View.GONE);
        updatePairStatusUi(null);
        showStatus("Unpairing device...", false);
        if (!oldUrl.isEmpty() && !oldToken.isEmpty() && !oldId.isEmpty()) {
            executor.execute(() -> {
                boolean revoked = RelayClient.revokeDeviceOnServer(oldUrl, oldToken, oldId);
                mainHandler.post(() -> showStatus(
                        revoked ? "Device unpaired and removed from server." : "Device unpaired locally (server unreachable or already removed).",
                        false
                ));
            });
        } else {
            showStatus("Device unpaired locally.", false);
        }
    }

    private void sendLastLinkDirectToAi() {
        if (lastPublicUrl.isEmpty()) return;
        final String baseUrl = pairedServerUrl;
        if (baseUrl.isEmpty() || deviceToken.isEmpty()) {
            showStatus("Pair with an AI server via OTP first to use Direct Share.", true);
            return;
        }
        executor.execute(() -> {
            try {
                RelayClient.pushToInbox(baseUrl, deviceToken, lastPublicUrl, lastDeleteUrl, lastHost, "video.mp4", lastMaxViews);
                mainHandler.post(() -> showStatus("Sent directly to connected AI inbox!", false));
            } catch (Exception e) {
                mainHandler.post(() -> showStatus("Direct Share failed: " + e.getMessage(), true));
            }
        });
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
                    directSendBtn.setVisibility(View.GONE);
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
            statusView.setBackground(roundRect("#0B1018", "#253147", dp(10)));
        }
    }

    private void setBusy(boolean busy) {
        relayUrlBtn.setEnabled(!busy);
        pickFileBtn.setEnabled(!busy);
        checkServersBtn.setEnabled(!busy);
        updateBtn.setEnabled(!busy);
        destroyBtn.setEnabled(!busy);
        directSendBtn.setEnabled(!busy);
        bindBtn.setEnabled(!busy);
        addAiOtpBtn.setEnabled(!busy);
        devicesBtn.setEnabled(!busy);
        unpairBtn.setEnabled(!busy);
        hostSpinner.setEnabled(!busy);
        expireSpinner.setEnabled(!busy);
    }

    private void copyText(String label, String text, String toastMsg) {
        if (text == null || text.isEmpty()) return;
        ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cb != null) {
            cb.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
        }
    }

    private void shareLastLink() {
        if (lastPublicUrl.isEmpty()) return;
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_TEXT, lastPublicUrl);
        startActivity(Intent.createChooser(share, "Share RAM Burn Relay Link"));
    }

    private void openExternalUri(String uriStr, String fallbackToast) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uriStr));
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, fallbackToast, Toast.LENGTH_SHORT).show();
        }
    }

    private String queryDisplayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return "video.mp4";
    }

    private String extractFirstUrl(String text) {
        Matcher m = FIRST_URL.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private LinearLayout cardContainer() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        c.setBackground(roundRect("#121926", "#1F2A3E", dp(16)));
        return c;
    }

    private TextView sectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#64748B"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, dp(10));
        return tv;
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#94A3B8"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        return tv;
    }

    private EditText styledInput(String hint) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#475569"));
        et.setTextColor(Color.parseColor("#F1F5F9"));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        et.setSingleLine(true);
        et.setPadding(dp(12), dp(11), dp(12), dp(11));
        et.setBackground(roundRect("#0B1018", "#253147", dp(10)));
        return et;
    }

    private Spinner makeSpinner(String[] items) {
        Spinner s = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(adapter);
        s.setPadding(dp(8), dp(8), dp(8), dp(8));
        s.setBackground(roundRect("#0B1018", "#253147", dp(10)));
        return s;
    }

    private Button accentButton(String text, String bgHex, String fgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        b.setBackground(roundRect(bgHex, bgHex, dp(10)));
        b.setPadding(dp(10), dp(11), dp(10), dp(11));
        return b;
    }

    private Button secondaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor("#E2E8F0"));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setBackground(roundRect("#1A2436", "#2D3B55", dp(10)));
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        return b;
    }

    private Button dangerButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor("#FECACA"));
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setBackground(roundRect("#3B1219", "#991B1B", dp(10)));
        b.setPadding(dp(10), dp(11), dp(10), dp(11));
        return b;
    }

    private GradientDrawable roundRect(String fillHex, String strokeHex, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(fillHex));
        d.setCornerRadius(radiusPx);
        d.setStroke(dp(1), Color.parseColor(strokeHex));
        return d;
    }

    private LinearLayout.LayoutParams matchWrap(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()
        );
    }
}
