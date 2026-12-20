package id.kumadigital.kumaremote;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Relay mode client, implementing docs/PROTOCOL.md.
 *
 * The phone dials out to a relay the owner runs and joins a room with a
 * code shown on screen. Keys are fresh per session, commands travel in
 * AES-256-GCM frames the relay cannot read, and no command runs until the
 * owner approves the pairing request on this phone. Approval never
 * carries over to the next connection.
 */
public class RelayClient {
    public enum State {
        DISCONNECTED, CONNECTING, WAITING_FOR_CONTROLLER, HANDSHAKE,
        PAIR_PENDING, CONNECTED, ERROR
    }

    public interface Listener {
        void onRelayStateChanged();
    }

    /** Relay responses are capped at 8 MB (see docs/PROTOCOL.md). */
    public static final long MAX_RESPONSE_BYTES = 8L * 1024 * 1024;
    private static final long APPROVAL_TIMEOUT_MS = 90_000;
    private static final String PREFS = "relay";
    private static final String KEY_URL = "url";
    // No 0/O/1/I: the owner reads this code off the screen and types it.
    private static final String ROOM_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private static RelayClient instance;

    private final Context context;
    private final CommandDispatcher dispatcher;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final SecureRandom random = new SecureRandom();

    private State state = State.DISCONNECTED;
    private String roomCode = generateRoomCode();
    private String errorMessage;
    private String fingerprint;
    private String pendingLabel;
    private String controllerLabel;
    private boolean approved;
    private long lastRequestId;
    private int generation;
    private WebSocketClient webSocket;
    private KeyPair keyPair;
    private byte[] controllerPub;
    private byte[] sessionKey;
    private ExecutorService requestExecutor;
    private Runnable approvalTimeout;

    private RelayClient(Context context) {
        this.context = context.getApplicationContext();
        this.dispatcher = new CommandDispatcher(context);
    }

    public static synchronized RelayClient get(Context context) {
        if (instance == null) instance = new RelayClient(context);
        return instance;
    }

    // ---------- state for the UI ----------

    public synchronized State state() { return state; }
    public synchronized String roomCode() { return roomCode; }
    public synchronized String errorMessage() { return errorMessage; }
    public synchronized String fingerprint() { return fingerprint; }
    public synchronized String pendingLabel() { return pendingLabel; }
    public synchronized String controllerLabel() { return controllerLabel; }

    public synchronized boolean isActive() {
        return state != State.DISCONNECTED && state != State.ERROR;
    }

    public void addListener(Listener listener) { listeners.addIfAbsent(listener); }
    public void removeListener(Listener listener) { listeners.remove(listener); }

    private void notifyListeners() {
        for (Listener listener : listeners) listener.onRelayStateChanged();
    }

    public String savedUrl() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_URL, "");
    }

    public void saveUrl(String url) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_URL, url).apply();
    }

    private String generateRoomCode() {
        StringBuilder code = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            code.append(ROOM_ALPHABET.charAt(random.nextInt(ROOM_ALPHABET.length())));
        }
        return code.toString();
    }

    /** New room code. Only meaningful while not connected. */
    public synchronized void regenerateRoomCode() {
        if (isActive()) return;
        roomCode = generateRoomCode();
        notifyListeners();
    }

    // ---------- connect / disconnect ----------

    public void connect(String relayUrl) {
        final String joinUrl;
        final int gen;
        synchronized (this) {
            if (isActive()) return;
            String url = relayUrl == null ? "" : relayUrl.trim();
            try {
                joinUrl = WebSocketClient.buildJoinUrl(url, roomCode);
            } catch (IllegalArgumentException e) {
                state = State.ERROR;
                errorMessage = e.getMessage();
                notifyListeners();
                return;
            }
            saveUrl(url);
            errorMessage = null;
            state = State.CONNECTING;
            gen = ++generation;
            resetSessionLocked();
            requestExecutor = Executors.newSingleThreadExecutor();
        }
        notifyListeners();
        startRelayService(context.getString(
                R.string.notification_relay_text, roomCode()));
        Thread thread = new Thread(() -> {
            WebSocketClient ws = new WebSocketClient(new WebSocketClient.Listener() {
                @Override public void onText(String text) { handleFrame(gen, text); }
                @Override public void onClose(String error) { handleClose(gen, error); }
            });
            synchronized (RelayClient.this) {
                if (gen != generation) return;
                webSocket = ws;
            }
            try {
                ws.connect(joinUrl);
            } catch (Exception e) {
                handleClose(gen, e.getMessage() == null ? e.toString() : e.getMessage());
                return;
            }
            synchronized (RelayClient.this) {
                if (gen == generation && state == State.CONNECTING) {
                    state = State.WAITING_FOR_CONTROLLER;
                }
            }
            notifyListeners();
        }, "kuma-relay-connect");
        thread.setDaemon(true);
        thread.start();
    }

    /** Owner-initiated disconnect. The next session gets a fresh room code. */
    public void disconnect() {
        WebSocketClient ws;
        synchronized (this) {
            generation++;
            ws = webSocket;
            webSocket = null;
            state = State.DISCONNECTED;
            errorMessage = null;
            resetSessionLocked();
            roomCode = generateRoomCode();
            stopRequestExecutorLocked();
        }
        if (ws != null) ws.close();
        Notifications.hideRelayPairRequest(context);
        context.stopService(new Intent(context, RelayService.class));
        notifyListeners();
    }

    private void handleClose(int gen, String error) {
        synchronized (this) {
            if (gen != generation) return;
            if (state == State.DISCONNECTED || state == State.ERROR) return;
            generation++;
            webSocket = null;
            state = State.ERROR;
            errorMessage = error == null ? "the relay closed the connection" : error;
            resetSessionLocked();
            roomCode = generateRoomCode();
            stopRequestExecutorLocked();
        }
        Notifications.hideRelayPairRequest(context);
        context.stopService(new Intent(context, RelayService.class));
        notifyListeners();
    }

    private void failSession(int gen, String error) {
        WebSocketClient ws;
        synchronized (this) {
            if (gen != generation) return;
            generation++;
            ws = webSocket;
            webSocket = null;
            state = State.ERROR;
            errorMessage = error;
            resetSessionLocked();
            roomCode = generateRoomCode();
            stopRequestExecutorLocked();
        }
        if (ws != null) ws.close();
        Notifications.hideRelayPairRequest(context);
        context.stopService(new Intent(context, RelayService.class));
        notifyListeners();
    }

    /** Clears per-controller session material and makes fresh keys. */
    private void resetSessionLocked() {
        cancelApprovalTimeoutLocked();
        if (sessionKey != null) java.util.Arrays.fill(sessionKey, (byte) 0);
        sessionKey = null;
        controllerPub = null;
        fingerprint = null;
        pendingLabel = null;
        controllerLabel = null;
        approved = false;
        lastRequestId = 0;
        try {
            keyPair = RelayCrypto.generateKeyPair();
        } catch (Exception e) {
            keyPair = null;
        }
    }

    private void stopRequestExecutorLocked() {
        if (requestExecutor != null) requestExecutor.shutdownNow();
        requestExecutor = null;
    }

    private void startRelayService(String text) {
        try {
            context.startForegroundService(new Intent(context, RelayService.class)
                    .putExtra(RelayService.EXTRA_TEXT, text));
        } catch (Exception ignored) {
            // Started from the background without exemption: the socket
            // still works while the process lives.
        }
    }

    // ---------- pairing approval ----------

    public void approve() {
        synchronized (this) {
            if (state != State.PAIR_PENDING) return;
            cancelApprovalTimeoutLocked();
            approved = true;
            controllerLabel = pendingLabel;
            pendingLabel = null;
            state = State.CONNECTED;
        }
        Notifications.hideRelayPairRequest(context);
        // approve() runs on the UI thread (button tap) or the main handler
        // (notification action). Socket writes there throw
        // NetworkOnMainThreadException, so send from a worker thread.
        final int gen = generation;
        new Thread(() -> {
            try {
                sendEncrypted(new JSONObject().put("type", "pair-approved"));
            } catch (Exception e) {
                failSession(gen, "could not send the approval: "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
                return;
            }
            if (state() == State.CONNECTED) {
                Notifications.updateRelay(context, context.getString(
                        R.string.notification_relay_connected_text, controllerLabel()));
            }
            notifyListeners();
        }, "relay-approve").start();
        notifyListeners();
    }

    public void deny() {
        synchronized (this) {
            if (state != State.PAIR_PENDING) return;
            cancelApprovalTimeoutLocked();
        }
        Notifications.hideRelayPairRequest(context);
        // Same main-thread socket rule as approve(): send, then disconnect,
        // from a worker thread. A denied session ends here; the controller
        // cannot retry with the same keys or room code.
        new Thread(() -> {
            try {
                sendEncrypted(new JSONObject().put("type", "pair-denied"));
            } catch (Exception ignored) { }
            disconnect();
        }, "relay-deny").start();
    }

    private void scheduleApprovalTimeoutLocked(final int gen) {
        cancelApprovalTimeoutLocked();
        approvalTimeout = () -> {
            synchronized (RelayClient.this) {
                if (gen != generation || state != State.PAIR_PENDING) return;
            }
            deny();
        };
        mainHandler.postDelayed(approvalTimeout, APPROVAL_TIMEOUT_MS);
    }

    private void cancelApprovalTimeoutLocked() {
        if (approvalTimeout != null) mainHandler.removeCallbacks(approvalTimeout);
        approvalTimeout = null;
    }

    // ---------- incoming frames ----------

    private void handleFrame(int gen, String text) {
        JSONObject frame;
        try {
            frame = new JSONObject(text);
        } catch (Exception e) {
            failSession(gen, "relay sent a frame that is not JSON");
            return;
        }
        String type = frame.optString("type", "");
        try {
            switch (type) {
                case "peer-joined":
                    synchronized (this) {
                        if (gen == generation && state == State.WAITING_FOR_CONTROLLER
                                && "controller".equals(frame.optString("role"))) {
                            state = State.HANDSHAKE;
                        }
                    }
                    notifyListeners();
                    break;
                case "peer-left":
                    handlePeerLeft(gen, frame.optString("role"));
                    break;
                case "error":
                    failSession(gen, frame.optString("error", "relay error"));
                    break;
                case "hello":
                    handleHello(gen, frame);
                    break;
                case "enc":
                    handleEncrypted(gen, frame);
                    break;
                default:
                    // Unknown plaintext frame types are ignored so newer
                    // relays stay compatible; they cannot run commands.
                    break;
            }
        } catch (Exception e) {
            failSession(gen, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private void handlePeerLeft(int gen, String role) {
        synchronized (this) {
            if (gen != generation || !"controller".equals(role)) return;
            if (state == State.DISCONNECTED || state == State.ERROR) return;
            // The room stays open with the same code; the next controller
            // gets fresh keys and needs a fresh approval.
            resetSessionLocked();
            state = State.WAITING_FOR_CONTROLLER;
        }
        Notifications.hideRelayPairRequest(context);
        if (state() == State.WAITING_FOR_CONTROLLER) {
            Notifications.updateRelay(context, context.getString(
                    R.string.notification_relay_text, roomCode()));
        }
        notifyListeners();
    }

    private void handleHello(int gen, JSONObject frame) throws Exception {
        if (!"controller".equals(frame.optString("role"))) return;
        byte[] peerPub = RelayCrypto.fromBase64(frame.optString("pub", ""));
        if (peerPub.length < 50 || peerPub.length > 200) {
            failSession(gen, "controller sent an invalid public key");
            return;
        }
        String helloReply;
        synchronized (this) {
            if (gen != generation) return;
            if (controllerPub != null) {
                // A second hello mid-session would swap keys under an
                // approval the owner already gave. Refuse the session.
                failSession(gen, "controller sent a second hello");
                return;
            }
            if (keyPair == null) {
                failSession(gen, "could not generate session keys");
                return;
            }
            byte[] phonePub = RelayCrypto.publicKeyBytes(keyPair);
            controllerPub = peerPub;
            sessionKey = RelayCrypto.deriveSessionKey(keyPair, phonePub, peerPub, peerPub);
            fingerprint = RelayCrypto.fingerprint(phonePub, peerPub);
            state = State.HANDSHAKE;
            helloReply = new JSONObject()
                    .put("type", "hello")
                    .put("role", "phone")
                    .put("pub", RelayCrypto.base64(phonePub))
                    .toString();
        }
        sendPlain(helloReply);
        notifyListeners();
    }

    private void handleEncrypted(int gen, JSONObject frame) throws Exception {
        byte[] key;
        synchronized (this) {
            if (gen != generation) return;
            key = sessionKey;
        }
        if (key == null) {
            failSession(gen, "encrypted frame arrived before the key exchange");
            return;
        }
        byte[] iv = RelayCrypto.fromBase64(frame.optString("iv", ""));
        byte[] data = RelayCrypto.fromBase64(frame.optString("data", ""));
        byte[] plaintext;
        try {
            plaintext = RelayCrypto.decrypt(key,
                    RelayCrypto.AAD_CONTROLLER_TO_PHONE, iv, data);
        } catch (Exception e) {
            failSession(gen, "a relay frame failed decryption");
            return;
        }
        JSONObject inner = new JSONObject(new String(plaintext, StandardCharsets.UTF_8));
        String type = inner.optString("type", "");
        if (type.equals("pair-request")) {
            handlePairRequest(gen, inner);
        } else if (type.equals("request")) {
            ExecutorService executor;
            synchronized (this) {
                executor = requestExecutor;
            }
            if (executor != null) {
                executor.execute(() -> handleRequest(gen, inner));
            }
        }
        // Other encrypted types cannot run commands and are ignored.
    }

    private void handlePairRequest(int gen, JSONObject inner) {
        String label = sanitizeLabel(inner.optString("label", "Controller"));
        String print;
        synchronized (this) {
            if (gen != generation || approved || state == State.PAIR_PENDING) return;
            if (sessionKey == null) return;
            pendingLabel = label;
            state = State.PAIR_PENDING;
            print = fingerprint;
            scheduleApprovalTimeoutLocked(gen);
        }
        Notifications.showRelayPairRequest(context, label, print);
        notifyListeners();
    }

    private String sanitizeLabel(String label) {
        String cleaned = label.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (cleaned.isEmpty()) cleaned = "Controller";
        if (cleaned.length() > 60) cleaned = cleaned.substring(0, 60);
        return cleaned;
    }

    // ---------- commands ----------

    private void handleRequest(int gen, JSONObject inner) {
        long id = inner.optLong("id", -1);
        String method = inner.optString("method", "GET");
        String rawPath = inner.optString("path", "");
        JSONObject body = inner.optJSONObject("body");
        if (body == null) body = new JSONObject();

        CommandDispatcher.Result rejection = null;
        synchronized (this) {
            if (gen != generation) return;
            if (id <= lastRequestId) {
                // Replay protection inside the session.
                rejection = CommandDispatcher.error(400,
                        "request id must increase within a session");
            } else {
                lastRequestId = id;
                if (!approved) {
                    rejection = CommandDispatcher.error(403, "pairing not approved");
                }
            }
        }
        if (rejection != null) {
            sendResponseQuietly(id, rejection);
            return;
        }

        String path = rawPath;
        Map<String, String> query = new HashMap<>();
        int q = rawPath.indexOf('?');
        if (q >= 0) {
            path = rawPath.substring(0, q);
            for (String pair : rawPath.substring(q + 1).split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    try {
                        query.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                                URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                    } catch (Exception ignored) { }
                }
            }
        }

        if (path.equals("/api/stream.mjpg")) {
            sendResponseQuietly(id, CommandDispatcher.error(400,
                    "streaming is not available over relay; use /api/shot.jpg"));
            return;
        }
        if (path.equals("/api/pair")) {
            sendResponseQuietly(id, CommandDispatcher.error(400,
                    "token pairing is not available over relay"));
            return;
        }

        CommandDispatcher.Result result = dispatcher.dispatch(method, path, query, body);
        if (result.length() > MAX_RESPONSE_BYTES) {
            sendResponseQuietly(id, CommandDispatcher.error(413,
                    "response is larger than the 8 MB relay limit"));
            return;
        }
        sendResponseQuietly(id, result);
    }

    private void sendResponseQuietly(long id, CommandDispatcher.Result result) {
        try {
            JSONObject response = new JSONObject()
                    .put("type", "response")
                    .put("id", id)
                    .put("status", result.status)
                    .put("contentType", result.contentType);
            if ("application/json".equals(result.contentType)) {
                response.put("body", new JSONObject(
                        new String(result.readAll(), StandardCharsets.UTF_8)));
            } else {
                response.put("bodyBase64", RelayCrypto.base64(result.readAll()));
            }
            sendEncrypted(response);
        } catch (Exception e) {
            failSession(generation, "could not send a response: " + e.getMessage());
        }
    }

    // ---------- sending ----------

    private void sendPlain(String text) throws Exception {
        WebSocketClient ws;
        synchronized (this) { ws = webSocket; }
        if (ws == null) throw new IllegalStateException("relay is not connected");
        ws.sendText(text);
    }

    private void sendEncrypted(JSONObject inner) throws Exception {
        byte[] key;
        synchronized (this) { key = sessionKey; }
        if (key == null) throw new IllegalStateException("no relay session key");
        RelayCrypto.Encrypted encrypted = RelayCrypto.encrypt(key,
                RelayCrypto.AAD_PHONE_TO_CONTROLLER,
                inner.toString().getBytes(StandardCharsets.UTF_8));
        sendPlain(new JSONObject()
                .put("type", "enc")
                .put("iv", RelayCrypto.base64(encrypted.iv))
                .put("data", RelayCrypto.base64(encrypted.data))
                .toString());
    }
}
