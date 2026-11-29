package dev.endfield.localserver;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Arrays;

public final class MainActivity extends Activity {
    private static final int SELECT_ASSETS = 1;
    private static final int SHOW_NOTIFICATIONS = 2;
    private static final int SELECT_HTTPS_IDENTITY = 3;
    private static final int INK = 0xff152f2b;
    private static final int SECONDARY = 0xff48605a;
    private static final int TEAL = 0xff12605b;
    private static final int WARNING = 0xff9b3027;
    private static final int PANEL = 0xffffffff;
    private static final int BACKGROUND = 0xffeef4f2;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            renderStatus();
            ui.postDelayed(this, 500);
        }
    };
    private TextView status;
    private TextView dataState;
    private TextView diagnostics;
    private TextView httpsStatus;
    private Button importAssets;
    private Button start;
    private Button stop;
    private Button enableHttps;
    private AssetStore assets;
    private String lastLog = "";
    private boolean startPending;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        assets = new AssetStore(this);
        startPending = state != null && state.getBoolean("startPending");

        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        page.setBackgroundColor(BACKGROUND);
        LinearLayout content = vertical();
        page.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        if (Build.VERSION.SDK_INT >= 30) {
            page.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                content.setPadding(dp(20) + bars.left, dp(20) + bars.top,
                        dp(20) + bars.right, dp(24) + bars.bottom);
                return insets;
            });
        }
        content.setPadding(dp(20), dp(20), dp(20), dp(24));

        TextView title = label("Endfield Local Server", 29, INK, true);
        content.addView(title);
        TextView intro = label("Host the configuration and game services on this device.", 15,
                SECONDARY, false);
        add(content, intro, 8);

        LinearLayout serverPanel = panel();
        add(content, serverPanel, 22);
        status = label("", 22, TEAL, true);
        serverPanel.addView(status);
        dataState = label("", 14, SECONDARY, false);
        add(serverPanel, dataState, 9);

        LinearLayout controls = new LinearLayout(this);
        start = button("Start server", true);
        stop = button("Stop", false);
        addEqual(controls, start, 0);
        addEqual(controls, stop, 10);
        add(serverPanel, controls, 14);
        importAssets = button("Import assets ZIP", false);
        add(serverPanel, importAssets, 6);
        start.setOnClickListener(view -> startServer());
        stop.setOnClickListener(view -> send(ServerService.STOP));
        importAssets.setOnClickListener(view -> chooseAssets());

        LinearLayout connection = panel();
        add(content, connection, 16);
        connection.addView(label("Client connection", 19, INK, true));
        add(connection, label(
                "Use these addresses in a compatible client configured for this local server.",
                14, SECONDARY, false), 8);
        add(connection, label("Configuration HTTP", 13, SECONDARY, true), 15);
        add(connection, endpoint(ServerService.CONFIG_URL), 3);
        add(connection, label("Game TCP", 13, SECONDARY, true), 11);
        add(connection, endpoint(ServerService.GAME_ADDRESS), 3);
        Button copy = button("Copy addresses", false);
        add(connection, copy, 9);
        copy.setOnClickListener(view -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(ClipData.newPlainText("Local server addresses",
                    ServerService.CONFIG_URL + "\n" + ServerService.GAME_ADDRESS));
            if (Build.VERSION.SDK_INT < 33) {
                Toast.makeText(this, "Addresses copied", Toast.LENGTH_SHORT).show();
            }
        });

        LinearLayout httpsPanel = panel();
        add(content, httpsPanel, 16);
        httpsPanel.addView(label("Configuration HTTPS", 19, INK, true));
        httpsStatus = label("", 14, SECONDARY, false);
        add(httpsPanel, httpsStatus, 8);
        enableHttps = button("Enable local HTTPS", false);
        add(httpsPanel, enableHttps, 8);
        enableHttps.setOnClickListener(view -> chooseHttpsIdentity());

        LinearLayout details = panel();
        add(content, details, 16);
        details.addView(label("Diagnostics", 19, INK, true));
        diagnostics = label("Server activity will appear here.", 13, INK, false);
        diagnostics.setTypeface(Typeface.MONOSPACE);
        diagnostics.setTextIsSelectable(true);
        diagnostics.setMaxLines(12);
        diagnostics.setEllipsize(android.text.TextUtils.TruncateAt.START);
        add(details, diagnostics, 8);

        setContentView(page);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.removeCallbacks(refresh);
        refresh.run();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(refresh);
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("startPending", startPending);
        super.onSaveInstanceState(state);
    }

    private void chooseAssets() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.setType("*/*");
        picker.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "application/zip", "application/octet-stream", "application/x-zip-compressed"
        });
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(picker, SELECT_ASSETS);
    }

    private void chooseHttpsIdentity() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        // Providers may label a PKCS#12 file as generic data. The identity loader validates it.
        picker.setType("*/*");
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        startActivityForResult(picker, SELECT_HTTPS_IDENTITY);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        if (requestCode == SELECT_HTTPS_IDENTITY) {
            askIdentityPassword(data.getData());
            return;
        }
        if (requestCode != SELECT_ASSETS) return;
        Intent command = new Intent(this, ServerService.class)
                .setAction(ServerService.IMPORT)
                .setData(data.getData())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startForegroundService(command);
        } catch (IllegalStateException | SecurityException error) {
            Toast.makeText(this, "Keep the app open to import the ZIP.", Toast.LENGTH_LONG).show();
        }
    }

    private void askIdentityPassword(Uri document) {
        LinearLayout body = vertical();
        body.setPadding(dp(20), 0, dp(20), 0);
        EditText password = new EditText(this);
        password.setSingleLine();
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        password.setHint("Identity password");
        body.addView(password);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Unlock HTTPS identity")
                .setMessage("Select a PKCS#12 identity for the current server run with 127.0.0.1 as an IP SAN.")
                .setView(body)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Enable HTTPS", (popup, which) -> {
                    Editable value = password.getText();
                    char[] secret = new char[value.length()];
                    value.getChars(0, value.length(), secret, 0);
                    value.clear();
                    if (!ServerService.enableHttps(document, secret)) {
                        Arrays.fill(secret, '\0');
                        Toast.makeText(this, "Start the server before enabling HTTPS.", Toast.LENGTH_LONG).show();
                    }
                    renderStatus();
                })
                .create();
        dialog.setOnDismissListener(ignored -> password.getText().clear());
        dialog.show();
    }

    private void startServer() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("notificationAsked", false)) {
            startPending = true;
            getPreferences(MODE_PRIVATE).edit().putBoolean("notificationAsked", true).apply();
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, SHOW_NOTIFICATIONS);
        } else {
            send(ServerService.START);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == SHOW_NOTIFICATIONS && startPending) {
            startPending = false;
            send(ServerService.START);
        }
    }

    private void send(String action) {
        Intent intent = new Intent(this, ServerService.class).setAction(action);
        try {
            if (ServerService.STOP.equals(action)) startService(intent);
            else startForegroundService(intent);
        } catch (IllegalStateException | SecurityException error) {
            Toast.makeText(this, "Keep the app open to control the server.", Toast.LENGTH_LONG).show();
        }
    }

    private void renderStatus() {
        ServerService.Status current = ServerService.status();
        boolean dataReady = assets.ready();
        boolean active = current.phase == ServerService.Phase.IMPORTING
                || current.phase == ServerService.Phase.STARTING
                || current.phase == ServerService.Phase.RUNNING
                || current.phase == ServerService.Phase.STOPPING;
        status.setText(current.summary);
        status.setTextColor(current.phase == ServerService.Phase.FAILED ? WARNING : TEAL);
        dataState.setText(dataReady
                ? "Runtime assets available. Saves stay in the app’s private storage."
                : "Choose the runtime assets ZIP to get started.");
        start.setEnabled(!active && dataReady);
        stop.setEnabled(active && current.phase != ServerService.Phase.STOPPING);
        importAssets.setEnabled(!active);
        ServerService.HttpsPhase tls = ServerService.httpsPhase();
        httpsStatus.setText(tls.summary);
        enableHttps.setEnabled(current.phase == ServerService.Phase.RUNNING
                && tls != ServerService.HttpsPhase.STARTING && tls != ServerService.HttpsPhase.READY);
        String log = ServerService.logs();
        if (!lastLog.equals(log)) {
            lastLog = log;
            String[] entries = log.split("\n");
            if (entries.length > 10) {
                log = String.join("\n", java.util.Arrays.copyOfRange(entries, entries.length - 10, entries.length));
            }
            diagnostics.setText(log);
        }
    }

    private LinearLayout vertical() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout panel() {
        LinearLayout view = vertical();
        GradientDrawable background = new GradientDrawable();
        background.setColor(PANEL);
        background.setCornerRadius(dp(16));
        background.setStroke(dp(1), 0xffdae5df);
        view.setBackground(background);
        view.setPadding(dp(16), dp(16), dp(16), dp(16));
        return view;
    }

    private TextView label(String value, int size, int color, boolean bold) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        if (bold) text.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return text;
    }

    private TextView endpoint(String value) {
        TextView text = label(value, 16, INK, false);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextIsSelectable(true);
        return text;
    }

    private Button button(String title, boolean primary) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        int[][] states = { new int[] { -android.R.attr.state_enabled }, new int[] {} };
        button.setTextColor(new ColorStateList(states,
                new int[] { 0xff81938c, primary ? 0xffffffff : INK }));
        button.setBackgroundTintList(new ColorStateList(states,
                new int[] { 0xffe8eeeb, primary ? TEAL : 0xffe0eee8 }));
        return button;
    }

    private void add(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private void addEqual(LinearLayout parent, View view, int left) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        params.leftMargin = dp(left);
        parent.addView(view, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
