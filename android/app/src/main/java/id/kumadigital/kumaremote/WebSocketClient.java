package id.kumadigital.kumaremote;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal WebSocket client (RFC 6455), written by hand because the app
 * ships with no external libraries. Supports ws:// and wss://, client
 * masking, fragmented incoming messages, ping/pong, and text messages up
 * to 8 MB. Pure Java so it can be tested against a desktop relay.
 */
public class WebSocketClient {
    public static final int MAX_MESSAGE_BYTES = 8 * 1024 * 1024;
    private static final int OP_CONTINUATION = 0x0;
    private static final int OP_TEXT = 0x1;
    private static final int OP_BINARY = 0x2;
    private static final int OP_CLOSE = 0x8;
    private static final int OP_PING = 0x9;
    private static final int OP_PONG = 0xA;
    private static final SecureRandom RANDOM = new SecureRandom();

    public interface Listener {
        void onText(String text);
        /** error is null for a clean close. Called at most once. */
        void onClose(String error);
    }

    private final Listener listener;
    private final Object sendLock = new Object();
    private Socket socket;
    private InputStream input;
    private OutputStream output;
    private volatile boolean open;
    private volatile boolean closeNotified;

    public WebSocketClient(Listener listener) {
        this.listener = listener;
    }

    /**
     * Turns what the owner typed into the join URL from docs/PROTOCOL.md:
     * a bare relay address gets the /ws path, and role/room are appended.
     */
    public static String buildJoinUrl(String base, String roomCode) {
        String trimmed = base == null ? "" : base.trim();
        URI uri = URI.create(trimmed);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.US);
        if (!scheme.equals("ws") && !scheme.equals("wss")) {
            throw new IllegalArgumentException("Relay address must start with ws:// or wss://");
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("Relay address has no host");
        }
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (path.isEmpty() || path.equals("/") || path.equals("/ws/")) path = "/ws";
        StringBuilder query = new StringBuilder();
        if (uri.getQuery() != null) {
            for (String pair : uri.getQuery().split("&")) {
                String name = pair.split("=", 2)[0];
                if (!name.equals("role") && !name.equals("room") && !pair.isEmpty()) {
                    if (query.length() > 0) query.append('&');
                    query.append(pair);
                }
            }
        }
        if (query.length() > 0) query.append('&');
        query.append("role=phone&room=").append(roomCode);
        StringBuilder url = new StringBuilder();
        url.append(scheme).append("://").append(uri.getHost());
        if (uri.getPort() >= 0) url.append(':').append(uri.getPort());
        url.append(path).append('?').append(query);
        return url.toString();
    }

    /** Blocking connect + handshake; call from a background thread. */
    public void connect(String url) throws IOException {
        URI uri = URI.create(url);
        boolean tls = "wss".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        int port = uri.getPort() >= 0 ? uri.getPort() : (tls ? 443 : 80);
        String target = uri.getRawPath();
        if (uri.getRawQuery() != null) target += "?" + uri.getRawQuery();

        socket = connectSocket(host, port, tls);
        input = new BufferedInputStream(socket.getInputStream(), 65536);
        output = socket.getOutputStream();

        byte[] keyBytes = new byte[16];
        RANDOM.nextBytes(keyBytes);
        String key = Base64.getEncoder().encodeToString(keyBytes);
        String hostHeader = uri.getPort() >= 0 ? host + ":" + port : host;
        String request = "GET " + target + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "\r\n";
        output.write(request.getBytes(StandardCharsets.UTF_8));
        output.flush();

        String statusLine = readHeaderLine();
        if (statusLine == null || !statusLine.contains(" 101")) {
            closeSocket();
            throw new IOException("Relay refused the WebSocket upgrade: "
                    + (statusLine == null ? "no response" : statusLine.trim()));
        }
        String accept = null;
        String line;
        while ((line = readHeaderLine()) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim()
                    .equalsIgnoreCase("Sec-WebSocket-Accept")) {
                accept = line.substring(colon + 1).trim();
            }
        }
        String expected;
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            expected = Base64.getEncoder().encodeToString(sha1.digest(
                    (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                            .getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            closeSocket();
            throw new IOException("SHA-1 unavailable", e);
        }
        if (!expected.equals(accept)) {
            closeSocket();
            throw new IOException("Relay sent a bad Sec-WebSocket-Accept header");
        }
        open = true;
        Thread reader = new Thread(this::readLoop, "kuma-relay-ws-read");
        reader.setDaemon(true);
        reader.start();
        Thread pinger = new Thread(this::pingLoop, "kuma-relay-ws-ping");
        pinger.setDaemon(true);
        pinger.start();
    }

    /**
     * Connects to the first address that answers. A hostname can resolve
     * to both IPv6 and IPv4 while the relay only listens on one of them,
     * so every resolved address gets a try. The hostname itself is kept
     * for SNI and certificate verification either way.
     */
    private static Socket connectSocket(String host, int port, boolean tls)
            throws IOException {
        IOException lastError = null;
        for (InetAddress address : InetAddress.getAllByName(host)) {
            Socket plain = new Socket();
            try {
                plain.connect(new InetSocketAddress(address, port), 15000);
                plain.setTcpNoDelay(true);
                if (!tls) return plain;
                SSLSocket ssl = (SSLSocket) ((SSLSocketFactory)
                        SSLSocketFactory.getDefault())
                        .createSocket(plain, host, port, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                if (!host.matches("[0-9.]+") && !host.contains(":")) {
                    params.setServerNames(java.util.Collections.singletonList(
                            new SNIHostName(host)));
                }
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                return ssl;
            } catch (IOException e) {
                lastError = e;
                try { plain.close(); } catch (IOException ignored) { }
            }
        }
        throw lastError != null ? lastError
                : new IOException("Could not resolve relay host " + host);
    }

    public boolean isOpen() { return open; }

    public void sendText(String text) throws IOException {
        sendFrame(OP_TEXT, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Sends a close frame and shuts the socket down. Safe to call twice. */
    public void close() {
        if (open) {
            try { sendFrame(OP_CLOSE, new byte[0]); } catch (Exception ignored) { }
        }
        open = false;
        closeSocket();
    }

    private void closeSocket() {
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
    }

    private void notifyClose(String error) {
        if (closeNotified) return;
        closeNotified = true;
        open = false;
        listener.onClose(error);
    }

    private void pingLoop() {
        while (open) {
            try {
                Thread.sleep(25000);
                if (open) sendFrame(OP_PING, new byte[0]);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                return; // the read loop reports the failure
            }
        }
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        synchronized (sendLock) {
            if (output == null) throw new IOException("WebSocket is not connected");
            byte[] mask = new byte[4];
            RANDOM.nextBytes(mask);
            output.write(encodeFrame(opcode, payload, mask));
            output.flush();
        }
    }

    /**
     * Encodes one masked client frame. Static and socket-free so the frame
     * format can be unit tested on a desktop JDK.
     */
    static byte[] encodeFrame(int opcode, byte[] payload, byte[] mask) {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
        frame.write(0x80 | opcode);
        long length = payload.length;
        if (length < 126) {
            frame.write(0x80 | (int) length);
        } else if (length <= 0xFFFF) {
            frame.write(0x80 | 126);
            frame.write((int) (length >> 8) & 0xFF);
            frame.write((int) length & 0xFF);
        } else {
            frame.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) frame.write((int) (length >> (8 * i)) & 0xFF);
        }
        frame.write(mask, 0, 4);
        for (int i = 0; i < payload.length; i++) {
            frame.write(payload[i] ^ mask[i % 4]);
        }
        return frame.toByteArray();
    }

    static final class Frame {
        final boolean fin;
        final int opcode;
        final byte[] payload;

        Frame(boolean fin, int opcode, byte[] payload) {
            this.fin = fin;
            this.opcode = opcode;
            this.payload = payload;
        }
    }

    /**
     * Reads one frame, or returns null on a clean end of stream at a frame
     * boundary. Rejects frames larger than {@link #MAX_MESSAGE_BYTES}.
     */
    static Frame readFrame(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) return null;
        int second = readByte(in);
        boolean fin = (first & 0x80) != 0;
        int opcode = first & 0x0F;
        boolean masked = (second & 0x80) != 0;
        long length = second & 0x7F;
        if (length == 126) {
            length = (readByte(in) << 8) | readByte(in);
        } else if (length == 127) {
            length = 0;
            for (int i = 0; i < 8; i++) length = (length << 8) | readByte(in);
        }
        if (length < 0 || length > MAX_MESSAGE_BYTES) {
            throw new IOException("Relay frame is larger than 8 MB");
        }
        byte[] mask = masked ? readFully(in, 4) : null;
        byte[] payload = readFully(in, (int) length);
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
        }
        return new Frame(fin, opcode, payload);
    }

    /**
     * Reassembles fragmented data messages. Control frames are handled by
     * the caller and never reach this class. Returns the complete message
     * payload, or null while fragments are still arriving.
     */
    static final class MessageAssembler {
        private ByteArrayOutputStream fragments;
        private int fragmentOpcode = -1;

        /** Opcode of the message most recently completed by accept(). */
        int completedOpcode = -1;

        byte[] accept(Frame frame) throws IOException {
            switch (frame.opcode) {
                case OP_TEXT:
                case OP_BINARY:
                    if (fragments != null) {
                        throw new IOException(
                                "New message started before fragments finished");
                    }
                    if (frame.fin) {
                        completedOpcode = frame.opcode;
                        return frame.payload;
                    }
                    fragments = new ByteArrayOutputStream();
                    fragments.write(frame.payload);
                    fragmentOpcode = frame.opcode;
                    return null;
                case OP_CONTINUATION:
                    if (fragments == null) {
                        throw new IOException("Continuation frame without a message");
                    }
                    fragments.write(frame.payload);
                    if (fragments.size() > MAX_MESSAGE_BYTES) {
                        throw new IOException("Relay message is larger than 8 MB");
                    }
                    if (!frame.fin) return null;
                    byte[] complete = fragments.toByteArray();
                    completedOpcode = fragmentOpcode;
                    fragments = null;
                    fragmentOpcode = -1;
                    return complete;
                default:
                    throw new IOException("Unknown WebSocket opcode " + frame.opcode);
            }
        }
    }

    private String readHeaderLine() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int ch;
        while ((ch = input.read()) != -1) {
            if (ch == '\n') break;
            if (ch != '\r') line.write(ch);
            if (line.size() > 16384) throw new IOException("Relay header line too long");
        }
        if (ch == -1 && line.size() == 0) return null;
        return line.toString(StandardCharsets.UTF_8.name());
    }

    private void readLoop() {
        String error = null;
        MessageAssembler assembler = new MessageAssembler();
        try {
            while (open) {
                Frame frame = readFrame(input);
                if (frame == null) break;
                switch (frame.opcode) {
                    case OP_PING:
                        sendFrame(OP_PONG, frame.payload);
                        break;
                    case OP_PONG:
                        break;
                    case OP_CLOSE:
                        try { sendFrame(OP_CLOSE, new byte[0]); } catch (Exception ignored) { }
                        open = false;
                        break;
                    default:
                        byte[] message = assembler.accept(frame);
                        if (message != null) deliver(assembler.completedOpcode, message);
                        break;
                }
            }
        } catch (Exception e) {
            if (open) error = e.getMessage() == null ? e.toString() : e.getMessage();
        } finally {
            boolean wasOpen = open;
            open = false;
            closeSocket();
            notifyClose(wasOpen || error != null ? error : null);
        }
    }

    private void deliver(int opcode, byte[] payload) throws IOException {
        if (opcode != OP_TEXT) {
            throw new IOException("Relay sent a binary frame; only text is part of the protocol");
        }
        listener.onText(new String(payload, StandardCharsets.UTF_8));
    }

    private static int readByte(InputStream in) throws IOException {
        int value = in.read();
        if (value < 0) throw new IOException("Relay closed the connection");
        return value;
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(data, read, length - read);
            if (n < 0) throw new IOException("Relay closed the connection mid-frame");
            read += n;
        }
        return data;
    }
}
