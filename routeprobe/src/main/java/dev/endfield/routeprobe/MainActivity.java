package dev.endfield.routeprobe;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private static final int VPN_CONSENT = 1;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Button start;
    private Button stop;
    private TextView status;
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            status.setText(RouteProbeService.status);
            start.setEnabled(!RouteProbeService.active);
            stop.setEnabled(RouteProbeService.active);
            main.postDelayed(this, 250);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(24), dp(24), dp(20));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        TextView title = new TextView(this);
        title.setText("Endfield route probe");
        title.setTextSize(28);
        title.setTypeface(null, Typeface.BOLD);
        content.addView(title);

        TextView instructions = new TextView(this);
        instructions.setText("Run before login. This test drops Endfield traffic and opens a separate local test socket. Close Endfield before stopping the probe.");
        instructions.setTextSize(16);
        instructions.setPadding(0, dp(12), 0, dp(16));
        content.addView(instructions);

        start = new Button(this);
        start.setText("Start route probe");
        start.setOnClickListener(view -> requestConsent());
        content.addView(start);
        stop = new Button(this);
        stop.setText("Stop route probe");
        stop.setEnabled(false);
        stop.setOnClickListener(view -> stopService(new Intent(this, RouteProbeService.class)));
        content.addView(stop);

        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, dp(16), 0, 0);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status);
        setContentView(scroll);
    }

    @SuppressWarnings("deprecation")
    private void requestConsent() {
        ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            RouteProbeService.status = "An existing VPN is active. Stop it before running this diagnostic.";
            return;
        }
        Intent consent = VpnService.prepare(this);
        if (consent == null) startProbe();
        else startActivityForResult(consent, VPN_CONSENT);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != VPN_CONSENT) return;
        if (result == RESULT_OK && VpnService.prepare(this) == null) startProbe();
        else RouteProbeService.status = "VPN permission was not granted.";
    }

    private void startProbe() {
        start.setEnabled(false);
        RouteProbeService.status = "Starting VPN diagnostic…";
        try {
            startForegroundService(new Intent(this, RouteProbeService.class));
        } catch (IllegalStateException | SecurityException exception) {
            RouteProbeService.status = "Android could not start the VPN diagnostic.";
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        refresh.run();
    }

    @Override
    protected void onStop() {
        main.removeCallbacks(refresh);
        super.onStop();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
