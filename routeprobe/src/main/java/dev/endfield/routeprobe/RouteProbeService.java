package dev.endfield.routeprobe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.Network;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.util.Arrays;

public final class RouteProbeService extends VpnService {
    private static final String TAG = "EndfieldRouteProbe";
    private static final String GAME = "com.gryphline.endfield.gp";
    private static final String CHANNEL = "route_probe";
    private static final int NOTIFICATION_ID = 1;
    private static final int PACKET_LIMIT = 2048;
    private static final int OBSERVE_MS = 30_000;
    private static final int LOCAL_PORT = 10001;
    private static final int LOCAL_DIAL_MS = 1500;
    private static final int LOCAL_HOLD_MS = 7000;

    static volatile boolean active;
    static volatile String status = "Ready";
    private volatile ParcelFileDescriptor tunnel;
    private Thread observer;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (active) return START_NOT_STICKY;
        try {
            startVisible();
            Builder builder = new Builder()
                    .setSession("Endfield Route Probe")
                    .addAllowedApplication(GAME)
                    .setMtu(1280)
                    .addAddress("192.0.2.2", 32)
                    .addAddress("fd00:dead:beef::2", 128)
                    .addRoute("0.0.0.0", 0)
                    .addRoute("::", 0)
                    .setBlocking(false);
            int resolvers = keepUnderlyingResolvers(builder);
            ParcelFileDescriptor opened = builder.establish();
            if (opened == null) throw new IOException("VPN permission revoked");
            tunnel = opened;
            active = true;
            status = "VPN ready. Launch Endfield before login.";
            Log.i(TAG, "ready package=" + GAME + " resolver_routes=" + resolvers);
            observer = new Thread(() -> observe(opened), "EndfieldRouteObserver");
            observer.start();
        } catch (PackageManager.NameNotFoundException error) {
            status = "The expected Endfield package is unavailable.";
            Log.w(TAG, "start_failed package_unavailable");
            stopSelf(startId);
        } catch (IOException | RuntimeException error) {
            status = "Android could not establish the diagnostic VPN.";
            Log.w(TAG, "start_failed type=" + error.getClass().getSimpleName());
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private int keepUnderlyingResolvers(Builder builder) {
        ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
        Network network = connectivity.getActiveNetwork();
        if (network == null) return 0;
        LinkProperties properties = connectivity.getLinkProperties(network);
        if (properties == null) return 0;
        int count = 0;
        for (InetAddress address : properties.getDnsServers()) {
            if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isMulticastAddress()) continue;
            // Exclusions are address routes. The diagnostic does not send or relay DNS requests.
            builder.excludeRoute(new IpPrefix(address, address.getAddress().length * 8));
            count++;
        }
        return count;
    }

    private void startVisible() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Route probe", NotificationManager.IMPORTANCE_LOW));
        PendingIntent openApp = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Endfield route probe")
                .setContentText("Endfield traffic is blocked during the diagnostic.")
                .setContentIntent(openApp)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void observe(ParcelFileDescriptor opened) {
        StructPollfd input = new StructPollfd();
        input.fd = opened.getFileDescriptor();
        input.events = (short) OsConstants.POLLIN;
        StructPollfd[] descriptors = {input};
        byte[] prefix = new byte[SynHeader.PREFIX_BYTES];
        long deadline = SystemClock.elapsedRealtime() + OBSERVE_MS;
        int consumed = 0;
        try {
            while (tunnel == opened && consumed < PACKET_LIMIT) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) break;
                if (Os.poll(descriptors, (int) Math.min(remaining, 200)) == 0) continue;
                if ((input.revents & OsConstants.POLLIN) == 0) throw new IOException("TUN descriptor unavailable");
                int size;
                try {
                    size = Os.read(input.fd, prefix, 0, prefix.length);
                } catch (ErrnoException error) {
                    if (error.errno == OsConstants.EAGAIN) continue;
                    throw error;
                }
                consumed++;
                SynHeader.Match match = SynHeader.match(prefix, size);
                Arrays.fill(prefix, (byte) 0);
                if (match != null && tunnel == opened) {
                    connectLocal(opened, match);
                    return;
                }
            }
            report(opened, "result=no_syn packets=" + consumed,
                    "No TCP connection attempt was observed. Close Endfield, then stop the probe.");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException | ErrnoException error) {
            report(opened, "result=observation_error type=" + error.getClass().getSimpleName(),
                    "The observation stopped. Close Endfield, then stop the probe.");
        } finally {
            Arrays.fill(prefix, (byte) 0);
        }
    }

    private void connectLocal(ParcelFileDescriptor opened, SynHeader.Match match)
            throws InterruptedException {
        String fields = " ip_version=" + match.version() + " dst_port=" + match.destinationPort();
        report(opened, "syn" + fields, "Connection attempt observed. Checking the local service…");
        if (tunnel != opened || Thread.currentThread().isInterrupted()) return;
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            socket.connect(new InetSocketAddress(loopback, LOCAL_PORT), LOCAL_DIAL_MS);
            report(opened, "result=connected" + fields + " local_source_port=" + socket.getLocalPort(),
                    "Local service reached. Close Endfield, then stop the probe.");
            // Leave the empty socket open long enough for the local HTTP service's own deadline.
            Thread.sleep(LOCAL_HOLD_MS);
        } catch (IOException error) {
            report(opened, "result=local_connect_failed" + fields + " type=" + error.getClass().getSimpleName(),
                    "Connection attempt observed. The local service could not be reached.");
        }
    }

    private void report(ParcelFileDescriptor owner, String event, String message) {
        if (tunnel != owner) return;
        status = message;
        Log.i(TAG, event);
    }

    @Override
    public void onRevoke() {
        // Android calls onRevoke from a binder thread.
        stopSelf();
    }

    @Override
    public void onDestroy() {
        ParcelFileDescriptor opened = tunnel;
        tunnel = null;
        if (observer != null) observer.interrupt();
        if (opened != null) {
            try {
                opened.close();
            } catch (IOException ignored) {
                // Android already closed the interface.
            }
            status = "Route probe stopped.";
            Log.i(TAG, "stopped");
        }
        active = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
