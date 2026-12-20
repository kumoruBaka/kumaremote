package id.kumadigital.kumaremote;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Settings-style single screen: large title, section headers, preference
 * rows with a summary line, switches and buttons. The theme follows the
 * system light/dark setting and, on Android 12+, the wallpaper accent;
 * every color pairing is checked against AA contrast with a fallback.
 * All text lives in strings.xml.
 */
public class MainActivity extends Activity implements RelayClient.Listener {
    private static final int REQ_PROJECTION = 10;
    private static final int REQ_NOTIFICATIONS = 11;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 2000);
        }
    };

    private boolean updatingUi;
    private Switch accessibilitySwitch;
    private TextView accessibilitySummary;
    private Switch serverSwitch;
    private TextView serverSummary;
    private TextView streamSummary;
    private Button streamButton;
    private TextView pairedSummary;
    private View directPairBox;
    private TextView directPairSummary;
    private EditText relayUrlInput;
    private TextView roomCodeView;
    private Button regenerateButton;
    private TextView relayStatusSummary;
    private View fingerprintBox;
    private TextView fingerprintView;
    private Button connectButton;
    private View relayPairBox;
    private TextView relayPairSummary;
    private TextView batterySummary;
    private TextView allFilesSummary;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQ_NOTIFICATIONS);
        }
        setContentView(buildLayout());
        relayUrlInput.setText(RelayClient.get(this).savedUrl());
        RelayClient.get(this).addListener(this);
    }

    @Override
    protected void onDestroy() {
        RelayClient.get(this).removeListener(this);
        super.onDestroy();
    }

    @Override
    public void onRelayStateChanged() {
        runOnUiThread(this::refresh);
    }

    // ---------- layout ----------

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private View buildLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(0, 0, 0, dp(32));

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(28);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextColor(primaryTextColor());
        title.setPadding(dp(20), dp(32), dp(20), dp(4));
        root.addView(title);

        TextView subtitle = bodyText(getString(R.string.main_subtitle));
        subtitle.setPadding(dp(20), 0, dp(20), dp(8));
        root.addView(subtitle);

        // Direct connection
        root.addView(sectionHeader(R.string.section_direct));
        root.addView(introText(R.string.direct_intro));

        accessibilitySwitch = new Switch(this);
        accessibilitySwitch.setContentDescription(getString(R.string.accessibility_title));
        accessibilitySwitch.setOnCheckedChangeListener((button, checked) -> {
            if (!updatingUi) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });
        accessibilitySummary = summaryText();
        root.addView(row(getString(R.string.accessibility_title), accessibilitySummary,
                accessibilitySwitch, v ->
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
        root.addView(divider());

        serverSwitch = new Switch(this);
        serverSwitch.setContentDescription(getString(R.string.server_title));
        serverSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updatingUi) return;
            if (checked) {
                if (!ServerManager.get(this).start()) {
                    Toast.makeText(this, getString(R.string.server_start_failed,
                            ServerManager.PORT), Toast.LENGTH_LONG).show();
                }
            } else {
                ServerManager.get(this).stopAll();
            }
            refresh();
        });
        serverSummary = summaryText();
        root.addView(row(getString(R.string.server_title), serverSummary, serverSwitch, null));
        root.addView(divider());

        streamSummary = summaryText();
        streamButton = secondaryButton(getString(R.string.stream_start), v -> {
            if (ProjectionService.running) {
                stopService(new Intent(this, ProjectionService.class));
                refresh();
            } else {
                startProjection();
            }
        });
        root.addView(row(getString(R.string.stream_title), streamSummary, streamButton, null));
        root.addView(divider());

        pairedSummary = summaryText();
        Button revokeButton = secondaryButton(getString(R.string.revoke), v -> confirmRevoke());
        root.addView(row(getString(R.string.paired_title), pairedSummary, revokeButton, null));

        directPairSummary = summaryText();
        directPairBox = pairBox(R.string.direct_pair_title, directPairSummary,
                v -> { Pairing.decide(true); Notifications.hidePairRequest(this); refresh(); },
                v -> { Pairing.decide(false); Notifications.hidePairRequest(this); refresh(); });
        root.addView(directPairBox);

        // Relay
        root.addView(sectionHeader(R.string.section_relay));
        root.addView(introText(R.string.relay_intro));

        TextView urlLabel = labelText(R.string.relay_url_label);
        urlLabel.setPadding(dp(20), dp(8), dp(20), 0);
        root.addView(urlLabel);
        relayUrlInput = new EditText(this);
        relayUrlInput.setHint(R.string.relay_url_hint);
        relayUrlInput.setHintTextColor(getColor(R.color.summary_text));
        relayUrlInput.setTextSize(16);
        relayUrlInput.setSingleLine(true);
        relayUrlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        relayUrlInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        relayUrlInput.setMinHeight(dp(56));
        relayUrlInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        LinearLayout.LayoutParams urlParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        urlParams.setMargins(dp(20), 0, dp(20), dp(8));
        relayUrlInput.setLayoutParams(urlParams);
        root.addView(relayUrlInput);

        roomCodeView = new TextView(this);
        roomCodeView.setTextSize(28);
        roomCodeView.setTypeface(Typeface.MONOSPACE);
        roomCodeView.setLetterSpacing(0.15f);
        roomCodeView.setTextColor(primaryTextColor());
        roomCodeView.setTextIsSelectable(true);
        regenerateButton = secondaryButton(getString(R.string.relay_room_regenerate),
                v -> RelayClient.get(this).regenerateRoomCode());
        LinearLayout roomRow = new LinearLayout(this);
        roomRow.setOrientation(LinearLayout.HORIZONTAL);
        roomRow.setGravity(Gravity.CENTER_VERTICAL);
        roomRow.setPadding(dp(20), dp(8), dp(20), 0);
        LinearLayout roomTexts = new LinearLayout(this);
        roomTexts.setOrientation(LinearLayout.VERTICAL);
        roomTexts.addView(labelText(R.string.relay_room_label));
        roomTexts.addView(roomCodeView);
        TextView roomSummary = summaryText();
        roomSummary.setText(R.string.relay_room_summary);
        roomTexts.addView(roomSummary);
        roomRow.addView(roomTexts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        roomRow.addView(regenerateButton);
        root.addView(roomRow);

        relayStatusSummary = summaryText();
        root.addView(row(getString(R.string.relay_status_label), relayStatusSummary, null, null));

        fingerprintView = new TextView(this);
        fingerprintView.setTextSize(16);
        fingerprintView.setTypeface(Typeface.MONOSPACE);
        fingerprintView.setTextColor(primaryTextColor());
        fingerprintView.setTextIsSelectable(true);
        LinearLayout fingerprintTexts = new LinearLayout(this);
        fingerprintTexts.setOrientation(LinearLayout.VERTICAL);
        fingerprintTexts.setPadding(dp(20), dp(4), dp(20), dp(8));
        fingerprintTexts.addView(labelText(R.string.relay_fingerprint_label));
        fingerprintTexts.addView(fingerprintView);
        TextView fingerprintSummary = summaryText();
        fingerprintSummary.setText(R.string.relay_fingerprint_summary);
        fingerprintTexts.addView(fingerprintSummary);
        fingerprintBox = fingerprintTexts;
        root.addView(fingerprintBox);

        relayPairSummary = summaryText();
        relayPairBox = pairBox(R.string.relay_pair_title, relayPairSummary,
                v -> RelayClient.get(this).approve(),
                v -> RelayClient.get(this).deny());
        root.addView(relayPairBox);

        connectButton = primaryButton(getString(R.string.relay_connect), v -> {
            RelayClient relay = RelayClient.get(this);
            if (relay.isActive()) {
                relay.disconnect();
            } else {
                String url = relayUrlInput.getText().toString().trim();
                if (url.isEmpty()) {
                    Toast.makeText(this, R.string.relay_url_missing,
                            Toast.LENGTH_LONG).show();
                    relayUrlInput.requestFocus();
                    return;
                }
                relay.connect(url);
            }
            refresh();
        });
        LinearLayout.LayoutParams connectParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        connectParams.setMargins(dp(20), dp(12), dp(20), 0);
        connectButton.setLayoutParams(connectParams);
        root.addView(connectButton);

        // Permissions
        root.addView(sectionHeader(R.string.section_permissions));

        batterySummary = summaryText();
        Button batteryButton = secondaryButton(getString(R.string.allow),
                v -> requestBattery());
        root.addView(row(getString(R.string.battery_title), batterySummary, batteryButton, null));
        root.addView(divider());

        allFilesSummary = summaryText();
        Button allFilesButton = secondaryButton(getString(R.string.allow),
                v -> requestAllFiles());
        root.addView(row(getString(R.string.all_files_title), allFilesSummary,
                allFilesButton, null));

        Button refreshButton = secondaryButton(getString(R.string.refresh), v -> refresh());
        LinearLayout.LayoutParams refreshParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        refreshParams.setMargins(dp(20), dp(24), dp(20), 0);
        refreshButton.setLayoutParams(refreshParams);
        root.addView(refreshButton);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(root);
        return scroll;
    }

    private TextView bodyText(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(15);
        view.setTextColor(getColor(R.color.summary_text));
        view.setLineSpacing(0, 1.2f);
        return view;
    }

    private TextView introText(int stringId) {
        TextView view = bodyText(getString(stringId));
        view.setTextSize(14);
        view.setPadding(dp(20), 0, dp(20), dp(8));
        return view;
    }

    private TextView sectionHeader(int stringId) {
        TextView view = new TextView(this);
        view.setText(stringId);
        view.setTextSize(14);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setTextColor(accentColor());
        view.setPadding(dp(20), dp(28), dp(20), dp(8));
        return view;
    }

    private TextView labelText(int stringId) {
        TextView view = new TextView(this);
        view.setText(stringId);
        view.setTextSize(14);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setTextColor(primaryTextColor());
        return view;
    }

    private TextView summaryText() {
        TextView view = new TextView(this);
        view.setTextSize(14);
        view.setTextColor(getColor(R.color.summary_text));
        view.setLineSpacing(0, 1.2f);
        return view;
    }

    /** Preference row: title plus summary on the left, control on the right. */
    private View row(String title, TextView summary, View trailing,
                     View.OnClickListener clickListener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(64));
        row.setPadding(dp(20), dp(12), dp(20), dp(12));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTextColor(primaryTextColor());
        texts.addView(titleView);
        texts.addView(summary);
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (trailing != null) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMarginStart(dp(16));
            row.addView(trailing, params);
        }
        if (clickListener != null) {
            row.setOnClickListener(clickListener);
            TypedValue ripple = new TypedValue();
            if (getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackground, ripple, true)) {
                row.setBackgroundResource(ripple.resourceId);
            }
        }
        return row;
    }

    private View divider() {
        View view = new View(this);
        view.setBackgroundColor(getColor(R.color.divider));
        view.setAlpha(0.35f);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
        params.setMarginStart(dp(20));
        view.setLayoutParams(params);
        return view;
    }

    /** Approve/deny panel shown while a pairing request waits. */
    private View pairBox(int titleId, TextView summary,
                         View.OnClickListener onApprove, View.OnClickListener onDeny) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable border = new GradientDrawable();
        border.setCornerRadius(dp(12));
        border.setStroke(Math.max(1, dp(1)), getColor(R.color.divider));
        box.setBackground(border);
        TextView title = new TextView(this);
        title.setText(titleId);
        title.setTextSize(16);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextColor(primaryTextColor());
        box.addView(title);
        box.addView(summary);
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        Button approve = primaryButton(getString(R.string.approve), onApprove);
        Button deny = secondaryButton(getString(R.string.deny), onDeny);
        LinearLayout.LayoutParams approveParams = new LinearLayout.LayoutParams(0, dp(52), 1);
        approveParams.setMarginEnd(dp(8));
        buttons.addView(approve, approveParams);
        buttons.addView(deny, new LinearLayout.LayoutParams(0, dp(52), 1));
        LinearLayout.LayoutParams buttonsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonsParams.topMargin = dp(12);
        box.addView(buttons, buttonsParams);
        LinearLayout.LayoutParams boxParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        boxParams.setMargins(dp(20), dp(12), dp(20), 0);
        box.setLayoutParams(boxParams);
        box.setVisibility(View.GONE);
        return box;
    }

    private Button secondaryButton(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setMinHeight(dp(48));
        button.setOnClickListener(listener);
        return button;
    }

    private Button primaryButton(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setMinHeight(dp(52));
        int accent = accentColor();
        button.setTextColor(bestOnColor(accent));
        GradientDrawable normal = new GradientDrawable();
        normal.setCornerRadius(dp(12));
        normal.setColor(accent);
        GradientDrawable pressed = new GradientDrawable();
        pressed.setCornerRadius(dp(12));
        pressed.setColor(blend(accent, Color.BLACK, 0.18f));
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_pressed}, pressed);
        background.addState(new int[]{}, normal);
        button.setBackground(background);
        button.setOnClickListener(listener);
        return button;
    }

    // ---------- colors ----------

    private boolean isNight() {
        return (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private int backgroundColor() {
        TypedValue value = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.colorBackground, value, true)
                && value.type >= TypedValue.TYPE_FIRST_COLOR_INT
                && value.type <= TypedValue.TYPE_LAST_COLOR_INT) {
            return value.data;
        }
        return isNight() ? Color.BLACK : Color.WHITE;
    }

    private int primaryTextColor() {
        TypedValue value = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.textColorPrimary, value, true)
                && value.type >= TypedValue.TYPE_FIRST_COLOR_INT
                && value.type <= TypedValue.TYPE_LAST_COLOR_INT) {
            return value.data;
        }
        return isNight() ? Color.WHITE : Color.BLACK;
    }

    /**
     * Wallpaper accent on Android 12+, checked against the window
     * background. If it would not meet AA contrast for text, the checked
     * fallback accent is used instead.
     */
    private int accentColor() {
        if (Build.VERSION.SDK_INT >= 31) {
            int dynamic = getColor(isNight()
                    ? android.R.color.system_accent1_200
                    : android.R.color.system_accent1_600);
            if (contrast(dynamic, backgroundColor()) >= 4.5) return dynamic;
        }
        return getColor(R.color.accent_fallback);
    }

    /** Black or white, whichever reads better on the given color. */
    private int bestOnColor(int color) {
        return contrast(Color.WHITE, color) >= contrast(Color.BLACK, color)
                ? Color.WHITE : Color.BLACK;
    }

    private int blend(int color, int other, float amount) {
        int r = Math.round(Color.red(color) * (1 - amount) + Color.red(other) * amount);
        int g = Math.round(Color.green(color) * (1 - amount) + Color.green(other) * amount);
        int b = Math.round(Color.blue(color) * (1 - amount) + Color.blue(other) * amount);
        return Color.rgb(r, g, b);
    }

    private double contrast(int first, int second) {
        double l1 = luminance(first);
        double l2 = luminance(second);
        double lighter = Math.max(l1, l2);
        double darker = Math.min(l1, l2);
        return (lighter + 0.05) / (darker + 0.05);
    }

    private double luminance(int color) {
        return 0.2126 * linear(Color.red(color))
                + 0.7152 * linear(Color.green(color))
                + 0.0722 * linear(Color.blue(color));
    }

    private double linear(int channel) {
        double c = channel / 255.0;
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    // ---------- actions ----------

    private void startProjection() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        Intent intent;
        if (Build.VERSION.SDK_INT >= 34) {
            intent = manager.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay());
        } else {
            intent = manager.createScreenCaptureIntent();
        }
        startActivityForResult(intent, REQ_PROJECTION);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PROJECTION && resultCode == RESULT_OK && data != null) {
            ServerManager.get(this).start();
            Intent service = new Intent(this, ProjectionService.class)
                    .putExtra("resultCode", resultCode)
                    .putExtra("data", data);
            startForegroundService(service);
            Toast.makeText(this, R.string.stream_started, Toast.LENGTH_SHORT).show();
        }
        refresh();
    }

    private void confirmRevoke() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.revoke_confirm_title)
                .setMessage(R.string.revoke_confirm_message)
                .setPositiveButton(R.string.revoke, (dialog, which) -> {
                    Pairing.revokeAll(this);
                    Toast.makeText(this, R.string.revoke_done, Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void requestAllFiles() {
        if (Environment.isExternalStorageManager()) {
            Toast.makeText(this, R.string.already_allowed, Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + getPackageName()));
        startActivity(intent);
    }

    private void requestBattery() {
        PowerManager power = getSystemService(PowerManager.class);
        if (!power.isIgnoringBatteryOptimizations(getPackageName())) {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } else {
            Toast.makeText(this, R.string.already_allowed, Toast.LENGTH_SHORT).show();
        }
    }

    // ---------- status ----------

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        handler.removeCallbacks(poll);
        handler.postDelayed(poll, 2000);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(poll);
        String url = relayUrlInput.getText().toString().trim();
        if (!url.isEmpty()) RelayClient.get(this).saveUrl(url);
        super.onPause();
    }

    private void refresh() {
        if (accessibilitySwitch == null) return;
        updatingUi = true;
        try {
            boolean accessibility = ControlAccessibilityService.instance != null;
            accessibilitySwitch.setChecked(accessibility);
            accessibilitySummary.setText(accessibility
                    ? R.string.accessibility_on : R.string.accessibility_off);

            boolean server = ServerManager.get(this).isRunning();
            serverSwitch.setChecked(server);
            if (!server) {
                serverSummary.setText(R.string.server_off);
            } else {
                String ip = ServerManager.tailscaleIp();
                if (ip != null) {
                    serverSummary.setText(getString(R.string.server_on_url,
                            "http://" + ip + ":" + ServerManager.PORT + "/"));
                } else {
                    serverSummary.setText(getString(R.string.server_on_no_tailscale,
                            ServerManager.PORT));
                }
            }

            streamSummary.setText(ProjectionService.running
                    ? R.string.stream_on : R.string.stream_off);
            streamButton.setText(ProjectionService.running
                    ? R.string.stream_stop : R.string.stream_start);

            int paired = Pairing.tokenCount(this);
            pairedSummary.setText(paired == 0
                    ? getString(R.string.paired_none)
                    : getResources().getQuantityString(
                            R.plurals.paired_count, paired, paired));

            if (Pairing.pendingLabel != null) {
                directPairSummary.setText(getString(R.string.direct_pair_summary,
                        Pairing.pendingLabel, Pairing.pendingIp));
                directPairBox.setVisibility(View.VISIBLE);
            } else {
                directPairBox.setVisibility(View.GONE);
            }

            RelayClient relay = RelayClient.get(this);
            roomCodeView.setText(relay.roomCode());
            regenerateButton.setEnabled(!relay.isActive());
            relayUrlInput.setEnabled(!relay.isActive());
            relayStatusSummary.setText(relayStatusText(relay));
            if (relay.fingerprint() != null) {
                fingerprintView.setText(relay.fingerprint());
                fingerprintBox.setVisibility(View.VISIBLE);
            } else {
                fingerprintBox.setVisibility(View.GONE);
            }
            if (relay.state() == RelayClient.State.PAIR_PENDING) {
                relayPairSummary.setText(getString(R.string.relay_pair_summary,
                        relay.pendingLabel(), relay.fingerprint()));
                relayPairBox.setVisibility(View.VISIBLE);
            } else {
                relayPairBox.setVisibility(View.GONE);
            }
            connectButton.setText(relay.isActive()
                    ? R.string.relay_disconnect : R.string.relay_connect);

            PowerManager power = getSystemService(PowerManager.class);
            batterySummary.setText(power.isIgnoringBatteryOptimizations(getPackageName())
                    ? R.string.battery_allowed : R.string.battery_not_allowed);
            allFilesSummary.setText(Environment.isExternalStorageManager()
                    ? R.string.all_files_allowed : R.string.all_files_not_allowed);
        } finally {
            updatingUi = false;
        }
    }

    private String relayStatusText(RelayClient relay) {
        switch (relay.state()) {
            case CONNECTING:
                return getString(R.string.relay_state_connecting);
            case WAITING_FOR_CONTROLLER:
                return getString(R.string.relay_state_waiting, relay.roomCode());
            case HANDSHAKE:
                return getString(R.string.relay_state_handshake);
            case PAIR_PENDING:
                return getString(R.string.relay_state_pair_pending);
            case CONNECTED:
                return getString(R.string.relay_state_connected, relay.controllerLabel());
            case ERROR:
                return getString(R.string.relay_state_error, relay.errorMessage());
            default:
                return getString(R.string.relay_state_disconnected);
        }
    }
}
