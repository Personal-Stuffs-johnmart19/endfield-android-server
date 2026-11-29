package dev.endfield.localprobe;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(24), dp(40), dp(24), dp(24));

        TextView title = new TextView(this);
        title.setText("Local server test");
        title.setTextSize(28);
        title.setTypeface(null, Typeface.BOLD);
        layout.addView(title);

        TextView instructions = new TextView(this);
        instructions.setText("Start Endfield Local Server on this phone. The test uses a dedicated synthetic profile.");
        instructions.setTextSize(16);
        instructions.setPadding(0, dp(12), 0, dp(16));
        layout.addView(instructions);

        Button run = new Button(this);
        run.setText("Run local test");
        layout.addView(run, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView status = new TextView(this);
        status.setText("Ready");
        status.setTextSize(16);
        status.setPadding(0, dp(16), 0, 0);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        layout.addView(status);

        run.setOnClickListener(view -> {
            run.setEnabled(false);
            status.setText("Checking local server…");
            worker.execute(() -> {
                String result = runTest(probeUid());
                runOnUiThread(() -> {
                    if (!isDestroyed()) {
                        status.setText(result);
                        run.setEnabled(true);
                    }
                });
            });
        });

        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
    }

    private String probeUid() {
        SharedPreferences settings = getSharedPreferences("local_probe", MODE_PRIVATE);
        String uid = settings.getString("synthetic_uid", "");
        if (uid != null && uid.matches("zzProbe[0-9a-f]{9}")) {
            return uid;
        }
        String generated = "zzProbe" + UUID.randomUUID().toString().replace("-", "").substring(0, 9);
        settings.edit().putString("synthetic_uid", generated).apply();
        return generated;
    }

    private static String runTest(String uid) {
        try {
            int scene = LoopbackProbe.run(uid);
            return "Passed: server discovery, synthetic login, and initial scene sync.\nScene ID: " + scene;
        } catch (LoopbackProbe.ProbeFailure error) {
            return "Test failed: " + error.getMessage();
        } catch (ConnectException error) {
            return "Connection refused. Start Endfield Local Server and wait for both services.";
        } catch (SocketTimeoutException error) {
            return "The local server did not answer before the test deadline.";
        } catch (IOException error) {
            return "The connection closed before the local test finished.";
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
