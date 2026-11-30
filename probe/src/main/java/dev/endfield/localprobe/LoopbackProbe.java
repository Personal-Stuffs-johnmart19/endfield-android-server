package dev.endfield.localprobe;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/** Minimal client for the local server's synthetic session and flush test. */
final class LoopbackProbe {
    private static final String HOST = "127.0.0.1";
    private static final int GAME_PORT = 30000;
    private static final int IO_TIMEOUT_MS = 4000;
    private static final int MAX_CONFIG = 8192;
    private static final int MAX_FRAMES = 4096;
    private static final int MAX_TRAFFIC = 32 * 1024 * 1024;
    private static final int MAX_MESSAGE = 4 * 1024 * 1024;
    private static final int PART_SIZE = 0xc000;

    // Server proto/pb/endfield.proto, Session.zig and tools/local_protocol_client.py.
    private static final int CS_LOGIN = 13;
    private static final int CS_FLUSH_SYNC = 6;
    private static final int SC_LOGIN = 1;
    private static final int SC_SYNC_BASE_DATA = 2;
    private static final int SC_ERROR = 3;
    private static final int SC_FLUSH_SYNC = 8;
    private static final int SC_ENTER_SCENE_NOTIFY = 24;

    private LoopbackProbe() {}

    static int run(String uid) throws IOException {
        if (!uid.matches("zzProbe[0-9a-f]{9}")) {
            throw new ProbeFailure("Invalid synthetic profile.");
        }
        discover();
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            socket.connect(new InetSocketAddress(HOST, GAME_PORT), IO_TIMEOUT_MS);
            LoginSession session = new LoginSession(socket);
            return session.verify(uid);
        }
    }

    private static void discover() throws IOException {
        URI url = URI.create("http://" + HOST + ":10001/get_server_list");
        HttpURLConnection connection = (HttpURLConnection) url.toURL().openConnection(Proxy.NO_PROXY);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(IO_TIMEOUT_MS);
        connection.setReadTimeout(IO_TIMEOUT_MS);
        long deadline = deadline(8_000);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new ProbeFailure("Server discovery returned an unexpected HTTP status.");
            }
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream response = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                while (true) {
                    remainingMillis(deadline);
                    int count = input.read(buffer);
                    if (count < 0) break;
                    if (response.size() + count > MAX_CONFIG) {
                        throw new ProbeFailure("Server discovery response exceeded its size limit.");
                    }
                    response.write(buffer, 0, count);
                }
                JSONArray servers = new JSONObject(
                        new String(response.toByteArray(), StandardCharsets.UTF_8)).getJSONArray("servers");
                JSONObject entry = servers.getJSONObject(0);
                if (servers.length() != 1 || !"LR".equals(entry.optString("name"))
                        || !HOST.equals(entry.optString("addr")) || entry.optInt("port") != GAME_PORT) {
                    throw new ProbeFailure("Server discovery did not advertise the expected loopback endpoint.");
                }
            }
        } catch (JSONException error) {
            throw new ProbeFailure("Server discovery returned invalid JSON.");
        } finally {
            connection.disconnect();
        }
    }

    private static final class LoginSession {
        private final Socket socket;
        private final InputStream input;
        private final long deadline = deadline(25_000);
        private int traffic;
        private int frames;

        LoginSession(Socket socket) throws IOException {
            this.socket = socket;
            input = socket.getInputStream();
        }

        int verify(String uid) throws IOException {
            ByteArrayOutputStream login = new ByteArrayOutputStream();
            putText(login, 3, "1.7.2");
            putText(login, 5, uid);
            putScalar(login, 16, 1);
            long nonce = System.currentTimeMillis();
            ByteArrayOutputStream flush = new ByteArrayOutputStream();
            putScalar(flush, 1, nonce);
            ByteArrayOutputStream requests = new ByteArrayOutputStream();
            writeFrame(requests, CS_LOGIN, 1, login.toByteArray());
            writeFrame(requests, CS_FLUSH_SYNC, 2, flush.toByteArray());
            requests.writeTo(socket.getOutputStream());

            boolean acknowledged = false;
            long role = 0;
            long sceneRole = 0;
            long scene = 0;
            while (true) {
                Frame message = readMessage();
                if (message.id == SC_ERROR) {
                    throw new ProbeFailure("Synthetic session rejected with code " + scalar(message.body, 1) + ".");
                }
                if (message.id == SC_FLUSH_SYNC) {
                    if (message.sequence != 2 || scalar(message.body, 1) != nonce) {
                        throw new ProbeFailure("Server flush response did not match the test request.");
                    }
                    if (!acknowledged || role == 0 || sceneRole != role || scene <= 0 || scene > Integer.MAX_VALUE) {
                        throw new ProbeFailure("The server did not finish synthetic login and scene sync.");
                    }
                    // Wait for the server to release the synthetic profile before permitting another test.
                    socket.shutdownOutput();
                    socket.setSoTimeout(remainingMillis(deadline));
                    if (input.read() != -1) {
                        throw new ProbeFailure("Unexpected data after the test session closed.");
                    }
                    return (int) scene;
                }
                if (message.sequence != 1) {
                    throw new ProbeFailure("Server response did not match the test request.");
                }
                switch (message.id) {
                    case SC_LOGIN:
                        Field identity = only(message.body, 1, 2);
                        if (identity == null || !uid.equals(new String(message.body, identity.offset,
                                identity.length, StandardCharsets.UTF_8))) {
                            throw new ProbeFailure("Server did not acknowledge the synthetic profile.");
                        }
                        acknowledged = true;
                        break;
                    case SC_SYNC_BASE_DATA:
                        role = scalar(message.body, 3);
                        break;
                    case SC_ENTER_SCENE_NOTIFY:
                        sceneRole = scalar(message.body, 1);
                        scene = scalar(message.body, 2);
                        break;
                    default:
                        // Other login snapshots are validated as frames and discarded.
                }
            }
        }

        private Frame readMessage() throws IOException {
            Frame first = readFrame();
            if (first.index != 0) throw new ProbeFailure("First frame had an invalid part index.");
            if (first.parts <= 1) return first;
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(first.body, 0, first.body.length);
            for (int i = 1; i < first.parts; i++) {
                Frame next = readFrame();
                if (next.id != first.id || next.sequence != first.sequence
                        || next.parts != first.parts || next.index != i
                        || body.size() + next.body.length > MAX_MESSAGE) {
                    throw new ProbeFailure("Invalid multipart server response.");
                }
                body.write(next.body, 0, next.body.length);
            }
            return new Frame(first.id, first.sequence, 0, 0, body.toByteArray());
        }

        private Frame readFrame() throws IOException {
            if (++frames > MAX_FRAMES) throw new ProbeFailure("Server exceeded the test frame limit.");
            byte[] lengths = read(3);
            int headerLength = lengths[0] & 255;
            int bodyLength = (lengths[1] & 255) | ((lengths[2] & 255) << 8);
            traffic += 3 + headerLength + bodyLength;
            if (traffic > MAX_TRAFFIC || headerLength == 0) {
                throw new ProbeFailure("Server exceeded the test response limits.");
            }
            byte[] header = read(headerLength);
            long id = scalar(header, 1);
            long sequence = scalar(header, 2);
            long parts = scalar(header, 4);
            long index = scalar(header, 5);
            if (id <= 0 || id > Integer.MAX_VALUE || parts < 0 || parts > (MAX_MESSAGE - 1) / PART_SIZE + 1
                    || index < 0 || index >= Math.max(1, parts) || scalar(header, 6) != 0
                    || (parts > 1 && (bodyLength <= 0 || bodyLength > PART_SIZE
                        || (index + 1 < parts && bodyLength != PART_SIZE)))) {
                throw new ProbeFailure("Invalid or unsupported server frame.");
            }
            byte[] body = read(bodyLength);
            if (scalar(header, 7) != checksum(body)) {
                throw new ProbeFailure("Server frame checksum did not match.");
            }
            return new Frame((int) id, sequence, (int) parts, (int) index, body);
        }

        private byte[] read(int length) throws IOException {
            byte[] result = new byte[length];
            for (int offset = 0; offset < length;) {
                socket.setSoTimeout(remainingMillis(deadline));
                int count = input.read(result, offset, length - offset);
                if (count < 0) throw new EOFException("Truncated server response.");
                offset += count;
            }
            return result;
        }
    }

    private static void writeFrame(ByteArrayOutputStream stream, int id, int seq, byte[] body) {
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        putScalar(header, 1, id);
        putScalar(header, 2, seq);
        putScalar(header, 7, checksum(body));
        stream.write(header.size());
        stream.write(body.length & 255);
        stream.write(body.length >>> 8);
        byte[] encodedHeader = header.toByteArray();
        stream.write(encodedHeader, 0, encodedHeader.length);
        stream.write(body, 0, body.length);
    }

    private static long checksum(byte[] body) {
        CRC32 crc = new CRC32();
        crc.update(body);
        return crc.getValue();
    }

    private static void putText(ByteArrayOutputStream stream, int tag, String text) {
        byte[] value = text.getBytes(StandardCharsets.UTF_8);
        putVarint(stream, ((long) tag << 3) | 2);
        putVarint(stream, value.length);
        stream.write(value, 0, value.length);
    }

    private static void putScalar(ByteArrayOutputStream stream, int tag, long value) {
        putVarint(stream, (long) tag << 3);
        putVarint(stream, value);
    }

    private static void putVarint(ByteArrayOutputStream stream, long value) {
        while ((value & ~127L) != 0) {
            stream.write((int) (value & 127) | 128);
            value >>>= 7;
        }
        stream.write((int) value);
    }

    private static long scalar(byte[] message, int tag) throws ProbeFailure {
        Field field = only(message, tag, 0);
        return field == null ? 0 : field.value;
    }

    private static Field only(byte[] message, int wanted, int wantedWire) throws ProbeFailure {
        Cursor cursor = new Cursor(message);
        Field match = null;
        while (cursor.offset < message.length) {
            long key = cursor.varint();
            long tag = key >>> 3;
            if (tag == 0 || tag >= (1L << 29)) throw new ProbeFailure("Invalid protobuf field number.");
            int wire = (int) (key & 7);
            long value = 0;
            int length = 0;
            int start = cursor.offset;
            switch (wire) {
                case 0:
                    value = cursor.varint();
                    break;
                case 1:
                    cursor.skip(8);
                    break;
                case 2:
                    long size = cursor.varint();
                    if (size < 0 || size > message.length - cursor.offset) {
                        throw new ProbeFailure("Invalid protobuf field length.");
                    }
                    start = cursor.offset;
                    length = (int) size;
                    cursor.skip(length);
                    break;
                case 5:
                    cursor.skip(4);
                    break;
                default:
                    throw new ProbeFailure("Unsupported protobuf wire type.");
            }
            if (tag == wanted) {
                if (match != null || wire != wantedWire) {
                    throw new ProbeFailure("Invalid protobuf field in server response.");
                }
                match = new Field(value, start, length);
            }
        }
        return match;
    }

    private static final class Cursor {
        private final byte[] bytes;
        private int offset;

        Cursor(byte[] bytes) {
            this.bytes = bytes;
        }

        long varint() throws ProbeFailure {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (offset == bytes.length) throw new ProbeFailure("Truncated protobuf value.");
                int next = bytes[offset++] & 255;
                if (shift == 63 && next > 1) throw new ProbeFailure("Invalid protobuf value.");
                result |= (long) (next & 127) << shift;
                if (next < 128) return result;
            }
            throw new ProbeFailure("Invalid protobuf value.");
        }

        void skip(int count) throws ProbeFailure {
            if (count > bytes.length - offset) throw new ProbeFailure("Truncated protobuf field.");
            offset += count;
        }
    }

    private static long deadline(int millis) {
        return System.nanoTime() + millis * 1_000_000L;
    }

    private static int remainingMillis(long deadline) throws SocketTimeoutException {
        long left = deadline - System.nanoTime();
        if (left <= 0 || Thread.currentThread().isInterrupted()) throw new SocketTimeoutException();
        return (int) Math.max(1, left / 1_000_000L);
    }

    private record Frame(int id, long sequence, int parts, int index, byte[] body) {}
    private record Field(long value, int offset, int length) {}

    static final class ProbeFailure extends IOException {
        private static final long serialVersionUID = 1L;
        ProbeFailure(String message) {
            super(message);
        }
    }
}
