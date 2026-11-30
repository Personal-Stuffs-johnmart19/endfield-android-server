package dev.endfield.localserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.BindException;
import android.graphics.drawable.Icon;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;

public final class ServerService extends Service {
    static final String START = "dev.endfield.localserver.START";
    static final String STOP = "dev.endfield.localserver.STOP";
    static final String IMPORT = "dev.endfield.localserver.IMPORT_ASSETS";
    static final String HOST = "127.0.0.1";
    static final int CONFIG_PORT = 10001;
    static final int GAME_PORT = 30000;
    static final String CONFIG_URL = "http://" + HOST + ":" + CONFIG_PORT;
    static final String GAME_ADDRESS = HOST + ":" + GAME_PORT;

    private static final String CHANNEL = "local-server";
    private static final int NOTIFICATION_ID = 1;
    private static final int LOG_LIMIT = 8_192;
    private static final long START_LIMIT_MS = 180_000;
    private static final String PID_BANNER = "LR_ANDROID_CHILD_PID ";
    private static final String LOOPBACK_LOG_TAG = "EndfieldLoopback";
    private static final int MAX_TIMEOUT_LINE = 80;
    private static final Pattern CONFIG_TIMEOUT = Pattern.compile(
            "error\\(http\\): failed to receive request from '127\\.0\\.0\\.1:([1-9][0-9]{0,4})': Timeout");
    private static final StringBuilder LOG = new StringBuilder();

    enum Phase { IDLE, IMPORTING, STARTING, RUNNING, STOPPING, FAILED }
    enum HttpsPhase {
        OFF("HTTPS is off."),
        STARTING("Reading the selected HTTPS identity."),
        READY("HTTPS ready at " + HttpsFrontend.URL),
        INVALID("Could not read the identity. Check the password and IP certificate."),
        UNAVAILABLE("The HTTPS listener could not start on port " + HttpsFrontend.PORT + ".");

        final String summary;

        HttpsPhase(String summary) {
            this.summary = summary;
        }
    }

    static final class Status {
        final Phase phase;
        final String summary;

        Status(Phase phase, String summary) {
            this.phase = phase;
            this.summary = summary;
        }
    }

    private static volatile Status status = new Status(Phase.IDLE, "Server stopped.");
    private static volatile ServerService activeService;
    private static volatile HttpsPhase httpsPhase = HttpsPhase.OFF;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Child> children = new ArrayList<>();
    private final Object httpsLock = new Object();
    private HttpsFrontend https;
    private Thread httpsSetup;
    private volatile boolean cancelled;
    private volatile boolean destroyed;
    private Thread worker;

    static Status status() {
        return status;
    }

    static HttpsPhase httpsPhase() {
        return httpsPhase;
    }

    // The Activity hands the password over in-process, without an Intent or persisted URI grant.
    static boolean enableHttps(Uri document, char[] password) {
        ServerService service = activeService;
        return service != null && service.startHttps(document, password);
    }

    static String logs() {
        synchronized (LOG) {
            return LOG.toString();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeService = this;
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Local server", NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (STOP.equals(action)) {
            if (worker == null) {
                stopSelf();
            } else {
                requestStop();
            }
            return START_NOT_STICKY;
        }

        if (!START.equals(action) && !IMPORT.equals(action)) {
            if (worker == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (worker != null) return START_NOT_STICKY;
        Uri document = IMPORT.equals(action) ? intent.getData() : null;
        if (IMPORT.equals(action) && document == null) {
            setStatus(Phase.FAILED, "Choose a runtime assets ZIP.");
            stopSelf();
            return START_NOT_STICKY;
        }

        cancelled = false;
        Phase phase = document != null ? Phase.IMPORTING : Phase.STARTING;
        String starting = document != null ? "Importing runtime assets." : "Starting both loopback services.";
        status = new Status(phase, starting);
        append(starting);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification(starting), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification(starting));
        }
        worker = new Thread(() -> run(document), "endfield-server-owner");
        worker.start();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (activeService == this) activeService = null;
        if (worker != null) requestStop();
        super.onDestroy();
    }

    private void requestStop() {
        if (cancelled) return;
        cancelled = true;
        setStatus(Phase.STOPPING, "Stopping.");
        worker.interrupt();
    }

    private void run(Uri document) {
        Phase outcome = Phase.IDLE;
        String summary = "Server stopped.";
        try {
            AssetStore store = new AssetStore(this);
            if (document != null) {
                store.install(this, document, () -> cancelled, this::preflight);
                summary = "Runtime assets imported. Ready to start.";
            } else {
                store.recover();
                if (!store.ready()) throw new WorkError("Import the runtime assets ZIP first.");
                runServers(store.runtime());
            }
        } catch (InterruptedException failure) {
            if (!cancelled) {
                outcome = Phase.FAILED;
                summary = "Server work was interrupted.";
            } else if (document != null) {
                summary = "Import cancelled.";
            }
        } catch (WorkError failure) {
            if (!cancelled) {
                outcome = Phase.FAILED;
                summary = failure.getMessage();
            }
        } catch (IOException | SecurityException failure) {
            if (!cancelled) {
                outcome = Phase.FAILED;
                summary = document != null
                        ? "Could not import the ZIP. Check that it contains only assets/ and fits in storage."
                        : "Could not open the server runtime or a packaged executable.";
                append("Platform error " + failure.getClass().getSimpleName());
            }
        } finally {
            // An interruption should cancel work, not skip process reaping.
            boolean interrupted = Thread.interrupted();
            stopHttps();
            stopProcesses();
            if (interrupted) Thread.currentThread().interrupt();
            Phase result = outcome;
            String message = summary;
            main.post(() -> {
                worker = null;
                status = new Status(result, message);
                append(message);
                if (!destroyed) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                }
            });
        }
    }

    private boolean startHttps(Uri document, char[] password) {
        if (!"content".equals(document.getScheme())) return false;
        synchronized (httpsLock) {
            if (cancelled || destroyed || status.phase != Phase.RUNNING
                    || https != null || httpsSetup != null) return false;
            httpsPhase = HttpsPhase.STARTING;
            httpsSetup = new Thread(() -> prepareHttps(document, password), "endfield-https-setup");
            httpsSetup.setDaemon(true);
            httpsSetup.start();
        }
        return true;
    }

    private void prepareHttps(Uri document, char[] password) {
        HttpsPhase result = HttpsPhase.INVALID;
        HttpsFrontend frontend = null;
        try {
            SSLContext identity;
            try (InputStream input = getContentResolver().openInputStream(document)) {
                if (input == null) return;
                identity = HttpsFrontend.readIdentity(input, password);
            }
            if (Thread.currentThread().isInterrupted()) return;
            result = HttpsPhase.UNAVAILABLE;
            frontend = new HttpsFrontend(identity);
            result = HttpsPhase.READY;
        } catch (BindException failure) {
            result = HttpsPhase.UNAVAILABLE;
        } catch (IOException | GeneralSecurityException | SecurityException | IllegalArgumentException failure) {
            // Status is fixed text and never contains the provider URI, password, or certificate details.
        } finally {
            Arrays.fill(password, '\0');
            completeHttps(frontend, result);
        }
    }

    private void completeHttps(HttpsFrontend frontend, HttpsPhase result) {
        synchronized (httpsLock) {
            if (!cancelled && !destroyed && status.phase == Phase.RUNNING
                    && Thread.currentThread() == httpsSetup) {
                httpsSetup = null;
                https = frontend;
                httpsPhase = result;
                append(result.summary);
                if (frontend != null) frontend.start(() -> httpsFailed(frontend));
                return;
            }
        }
        if (frontend != null) frontend.close();
    }

    private void httpsFailed(HttpsFrontend frontend) {
        synchronized (httpsLock) {
            if (frontend != https) return;
            https = null;
            httpsPhase = HttpsPhase.UNAVAILABLE;
            append(httpsPhase.summary);
        }
    }

    private void stopHttps() {
        HttpsFrontend frontend;
        synchronized (httpsLock) {
            if (httpsSetup != null) httpsSetup.interrupt();
            httpsSetup = null;
            frontend = https;
            https = null;
            httpsPhase = HttpsPhase.OFF;
        }
        if (frontend != null) frontend.close();
    }

    private void preflight(Path staging) throws IOException, InterruptedException {
        checkCancelled();
        File executable = nativeFile("libpreflight_exec.so");
        if (!executable.exists()) {
            append("Runtime catalog checks passed. This build has no native asset preflight.");
            return;
        }
        setStatus(Phase.IMPORTING, "Validating the imported runtime with the server's asset loader.");
        Child child = startChild(executable, staging, null);
        if (!child.process.waitFor(START_LIMIT_MS, TimeUnit.MILLISECONDS)) {
            throw new WorkError("Runtime validation timed out. The previous pack is still installed.");
        }
        if (child.process.exitValue() != 0) {
            throw new WorkError("The server rejected this runtime pack (code " + child.process.exitValue()
                    + "). Import the matching asset version.");
        }
        checkCancelled();
    }

    private void runServers(Path directory) throws IOException, InterruptedException {
        checkCancelled();
        ensurePortVacant(CONFIG_PORT);
        ensurePortVacant(GAME_PORT);
        Child config = startChild(nativeFile("libconfsv_exec.so"), directory, CONFIG_PORT);
        Child game = startChild(nativeFile("libgamesv_exec.so"), directory, GAME_PORT);
        long deadline = SystemClock.elapsedRealtime() + START_LIMIT_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            checkCancelled();
            requireAlive(config.process, "Configuration server");
            requireAlive(game.process, "Game server");
            if (config.listening && game.listening && configIsReady() && canConnect(GAME_PORT)) {
                checkCancelled();
                setStatus(Phase.RUNNING, "Configuration HTTP and game TCP are ready on this device.");
                break;
            }
            Thread.sleep(250);
        }
        if (status.phase != Phase.RUNNING) {
            checkCancelled();
            throw new WorkError("The local services did not become ready in time.");
        }
        while (true) {
            checkCancelled();
            requireAlive(config.process, "Configuration server");
            requireAlive(game.process, "Game server");
            Thread.sleep(500);
        }
    }

    private File nativeFile(String name) {
        return new File(getApplicationInfo().nativeLibraryDir, name);
    }

    private Child startChild(File executable, Path directory, Integer port)
            throws IOException, InterruptedException {
        File supervisor = nativeFile("libsupervisor_exec.so");
        if (!executable.canExecute() || !supervisor.canExecute()) {
            throw new WorkError("The required native executables are missing or cannot run on this device.");
        }
        List<String> command = new ArrayList<>();
        command.add(supervisor.getAbsolutePath());
        command.add(Integer.toString(android.os.Process.myPid()));
        command.add(executable.getAbsolutePath());
        if (port != null) Collections.addAll(command, "-l", HOST + ":" + port);
        checkCancelled();
        Process process = new ProcessBuilder(command).directory(directory.toFile())
                .redirectErrorStream(true).start();
        Child child = new Child(process, port != null);
        children.add(child);
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // Exit detection owns a child that already closed.
        }
        Thread reader = new Thread(() -> readChild(child, port), "endfield-native-output");
        reader.setDaemon(true);
        reader.start();
        return child;
    }

    private void readChild(Child child, Integer port) {
        String signature = port == null ? null : "listening at " + HOST + ":" + port;
        char[] buffer = new char[1024];
        StringBuilder timeoutLine = port != null && port == CONFIG_PORT
                ? new StringBuilder(MAX_TIMEOUT_LINE) : null;
        try (BufferedReader input = new BufferedReader(
                new InputStreamReader(child.process.getInputStream(), StandardCharsets.UTF_8))) {
            // The packaged supervisor prints its PID before exec. It is retained by the server.
            StringBuilder firstLine = new StringBuilder(48);
            for (int next; firstLine.length() < 48 && (next = input.read()) != -1 && next != '\n'; ) {
                firstLine.append((char) next);
            }
            if (firstLine.indexOf(PID_BANNER) == 0 && firstLine.length() < 48) {
                try {
                    int pid = Integer.parseInt(firstLine.substring(PID_BANNER.length()));
                    if (pid > 1 && pid != android.os.Process.myPid()) child.pid = pid;
                } catch (NumberFormatException ignored) {
                    // Process termination still works when an older supervisor omits the PID.
                }
            }
            String tail = firstLine.toString();
            for (int count; (count = input.read(buffer)) != -1; ) {
                // Drain native output without keeping account IDs or request payloads.
                if (timeoutLine != null) readConfigTimeouts(buffer, count, timeoutLine);
                if (child.listening || child.reportedError) continue;
                String chunk = tail + new String(buffer, 0, count);
                if (signature != null && chunk.contains(signature)) {
                    child.listening = true;
                    append(port == CONFIG_PORT ? "Configuration listener bound." : "Game listener bound.");
                }
                String problem = startupProblem(chunk);
                if (problem != null) {
                    child.reportedError = true;
                    append(problem);
                }
                tail = chunk.substring(Math.max(0, chunk.length() - 80));
            }
        } catch (IOException ignored) {
            // The worker reports any child exit.
        }
    }

    private static void readConfigTimeouts(char[] buffer, int count, StringBuilder line) {
        for (int i = 0; i < count; i++) {
            char c = buffer[i];
            if (c == '\n') {
                if (line.length() < MAX_TIMEOUT_LINE) {
                    int peerPort = configTimeoutPort(line);
                    if (peerPort != 0) Log.i(LOOPBACK_LOG_TAG, "confsv_idle_timeout peer_port=" + peerPort);
                }
                line.setLength(0);
            } else if (line.length() < MAX_TIMEOUT_LINE) {
                line.append(c);
            }
        }
    }

    private static int configTimeoutPort(CharSequence line) {
        Matcher event = CONFIG_TIMEOUT.matcher(line);
        if (!event.matches()) return 0;
        int port = Integer.parseInt(event.group(1));
        return port <= 65_535 ? port : 0;
    }

    private static String startupProblem(String output) {
        if (output.contains("failed to load assets:")) return "The game server could not load the runtime assets.";
        if (output.contains("Another instance of this server might be already running")
                || output.contains("Failed to listen at")) return "A local listener could not bind.";
        if (output.contains("prctl(PR_SET_PDEATHSIG):") || output.contains("execv:")) {
            return "Android could not launch the packaged server process.";
        }
        return null;
    }

    private static void requireAlive(Process process, String service) throws WorkError {
        if (!process.isAlive()) throw new WorkError(service + " exited with code " + process.exitValue() + ".");
    }

    private static void ensurePortVacant(int port) throws WorkError {
        if (canConnect(port)) throw new WorkError("Loopback port " + port + " is already occupied.");
    }

    private static boolean canConnect(int port) {
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            socket.connect(new InetSocketAddress(HOST, port), 300);
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    private static boolean configIsReady() {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(CONFIG_URL + "/get_server_list").toURL()
                    .openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(500);
            connection.setReadTimeout(500);
            connection.setRequestProperty("Connection", "close");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return false;
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] chunk = new byte[1024];
                long deadline = SystemClock.elapsedRealtime() + 1_500;
                for (int count; (count = input.read(chunk)) != -1; ) {
                    if (body.size() + count > 16_384 || SystemClock.elapsedRealtime() >= deadline) return false;
                    body.write(chunk, 0, count);
                }
                JSONArray list = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8))
                        .optJSONArray("servers");
                if (list == null || list.length() != 1) return false;
                JSONObject expected = list.optJSONObject(0);
                return expected != null && HOST.equals(expected.optString("addr"))
                        && expected.optInt("port") == GAME_PORT;
            }
        } catch (IOException | JSONException failure) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void checkCancelled() throws InterruptedException {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private void stopProcesses() {
        for (Child child : children) stopChild(child);
        for (Child child : children) {
            try {
                if (!child.process.waitFor(3, TimeUnit.SECONDS)) {
                    append("A local process needed forced termination.");
                    child.process.destroyForcibly();
                    child.process.waitFor(1, TimeUnit.SECONDS);
                }
            } catch (InterruptedException ignored) {
                child.process.destroyForcibly();
            }
        }
        children.clear();
    }

    private static void stopChild(Child child) {
        if (!child.process.isAlive()) return;
        int pid = child.pid;
        if (child.server && pid > 1) {
            try {
                Os.kill(pid, OsConstants.SIGINT);
                return;
            } catch (ErrnoException ignored) {
                // Process may have exited after the liveness check.
            }
        }
        child.process.destroy();
    }

    private void setStatus(Phase phase, String message) {
        synchronized (this) {
            if (cancelled && phase != Phase.STOPPING) return;
            status = new Status(phase, message);
        }
        append(message);
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(message));
    }

    private static void append(String message) {
        synchronized (LOG) {
            LOG.append(message).append('\n');
            if (LOG.length() > LOG_LIMIT) LOG.delete(0, LOG.length() - LOG_LIMIT);
        }
    }

    private Notification notification(String message) {
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), flags);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, ServerService.class).setAction(STOP),
                flags);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Endfield Local Server")
                .setContentText(message)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Stop", stop).build())
                .build();
    }

    private static final class Child {
        final Process process;
        final boolean server;
        volatile int pid;
        volatile boolean listening;
        boolean reportedError;

        Child(Process process, boolean server) {
            this.process = process;
            this.server = server;
        }
    }

    private static final class WorkError extends IOException {
        private static final long serialVersionUID = 1L;
        WorkError(String message) {
            super(message);
        }
    }
}
