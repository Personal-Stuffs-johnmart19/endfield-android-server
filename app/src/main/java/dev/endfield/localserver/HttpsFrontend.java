package dev.endfield.localserver;

import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

final class HttpsFrontend implements Closeable {
    static final int PORT = 10443;
    static final String URL = "https://" + ServerService.HOST + ":" + PORT;
    private static final String LOG_TAG = "EndfieldHttps";
    private static final int MAX_CONNECTIONS = 4;
    private static final int MAX_IDENTITY_BYTES = 1024 * 1024;
    private static final int HANDSHAKE_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 10_000;
    private static final int CONNECTION_LIMIT_SECONDS = 20;

    private final SSLServerSocket listener;
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1,
            work -> background(work, "endfield-https-timeout"));
    private final Set<Connection> connections = new HashSet<>();
    private boolean closed;

    static SSLContext readIdentity(InputStream input, char[] password)
            throws IOException, GeneralSecurityException {
        byte[] identity = new byte[MAX_IDENTITY_BYTES + 1];
        try {
            int size = 0;
            for (int count; size < identity.length
                    && (count = input.read(identity, size, identity.length - size)) != -1; ) size += count;
            if (size > MAX_IDENTITY_BYTES) throw new IOException("Identity exceeds size limit.");
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (InputStream bytes = new ByteArrayInputStream(identity, 0, size)) {
                store.load(bytes, password);
            }
            X509Certificate leaf = null;
            for (Enumeration<String> aliases = store.aliases(); aliases.hasMoreElements(); ) {
                String alias = aliases.nextElement();
                if (!store.isKeyEntry(alias)) continue;
                Certificate candidate = store.getCertificate(alias);
                if (leaf != null || !(candidate instanceof X509Certificate)) {
                    throw new GeneralSecurityException("Expected one certificate and its private key.");
                }
                leaf = (X509Certificate) candidate;
            }
            if (leaf == null || !matchesLoopback(leaf)) {
                throw new GeneralSecurityException("The identity must have a 127.0.0.1 IP SAN.");
            }
            leaf.checkValidity();
            KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(store, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            return context;
        } finally {
            Arrays.fill(identity, (byte) 0);
        }
    }

    private static boolean matchesLoopback(X509Certificate certificate) throws GeneralSecurityException {
        Collection<List<?>> names = certificate.getSubjectAlternativeNames();
        if (names == null) return false;
        for (List<?> name : names) {
            if (name.size() == 2 && Integer.valueOf(7).equals(name.get(0))
                    && ServerService.HOST.equals(name.get(1))) return true;
        }
        return false;
    }

    HttpsFrontend(SSLContext context) throws IOException {
        listener = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
        try {
            List<String> protocols = new ArrayList<>();
            for (String protocol : listener.getSupportedProtocols()) {
                if ("TLSv1.2".equals(protocol) || "TLSv1.3".equals(protocol)) protocols.add(protocol);
            }
            if (protocols.isEmpty()) throw new IOException("Modern TLS is unavailable.");
            listener.setEnabledProtocols(protocols.toArray(new String[0]));
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(ServerService.HOST, PORT), MAX_CONNECTIONS);
        } catch (IOException | RuntimeException failure) {
            closeQuietly(listener);
            throw failure;
        }
        deadlines.setRemoveOnCancelPolicy(true);
    }

    void start(Runnable listenerFailed) {
        background(() -> accept(listenerFailed), "endfield-https-accept").start();
    }

    private void accept(Runnable listenerFailed) {
        try {
            while (true) {
                SSLSocket client = (SSLSocket) listener.accept();
                synchronized (this) {
                    if (closed || connections.size() >= MAX_CONNECTIONS) {
                        closeQuietly(client);
                        continue;
                    }
                    Connection connection = new Connection(client);
                    connections.add(connection);
                    connection.deadline = deadlines.schedule(connection::close,
                            CONNECTION_LIMIT_SECONDS, TimeUnit.SECONDS);
                    background(() -> serve(connection), "endfield-https-client").start();
                }
            }
        } catch (IOException failure) {
            synchronized (this) {
                if (closed) return;
            }
            close();
            listenerFailed.run();
        }
    }

    private void serve(Connection connection) {
        try {
            SSLSocket client = connection.client;
            client.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            client.startHandshake();
            String protocol = client.getSession().getProtocol();
            if ("TLSv1.2".equals(protocol) || "TLSv1.3".equals(protocol)) {
                Log.i(LOG_TAG, "tls_handshake protocol=" + protocol + " peer_port=" + client.getPort());
            }
            client.setSoTimeout(READ_TIMEOUT_MS);
            Socket backend = connection.backend;
            backend.connect(new InetSocketAddress(ServerService.HOST, ServerService.CONFIG_PORT), 1000);
            backend.setSoTimeout(READ_TIMEOUT_MS);
            background(() -> copyRequest(connection), "endfield-https-request").start();
            transfer(backend.getInputStream(), client.getOutputStream());
        } catch (IOException ignored) {
            // TLS failures and disconnected clients have no payload diagnostics.
        } finally {
            connection.close();
            connection.deadline.cancel(false);
            synchronized (this) {
                connections.remove(connection);
            }
        }
    }

    private static void copyRequest(Connection connection) {
        try {
            transfer(connection.client.getInputStream(), connection.backend.getOutputStream());
            connection.backend.shutdownOutput();
        } catch (IOException ignored) {
            connection.close();
        }
    }

    private static void transfer(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        for (int count; (count = input.read(buffer)) != -1; ) output.write(buffer, 0, count);
        output.flush();
    }

    @Override
    public void close() {
        List<Connection> active;
        synchronized (this) {
            if (closed) return;
            closed = true;
            active = new ArrayList<>(connections);
        }
        deadlines.shutdownNow();
        closeQuietly(listener);
        for (Connection connection : active) connection.close();
    }

    private static Thread background(Runnable job, String name) {
        Thread thread = new Thread(job, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void closeQuietly(Closeable value) {
        try {
            value.close();
        } catch (IOException ignored) {
            // There is no usable connection after closing.
        }
    }

    private static final class Connection implements Closeable {
        final SSLSocket client;
        final Socket backend = new Socket(Proxy.NO_PROXY);
        ScheduledFuture<?> deadline;

        Connection(SSLSocket client) {
            this.client = client;
        }

        @Override
        public void close() {
            closeQuietly(backend);
            closeQuietly(client);
        }
    }
}
