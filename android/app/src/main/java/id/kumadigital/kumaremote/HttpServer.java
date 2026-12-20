package id.kumadigital.kumaremote;

import android.content.Context;
import android.graphics.Bitmap;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Direct mode: a small HTTP server for the owner's own Tailscale network.
 * Only CGNAT 100.64.0.0/10 (Tailscale) and loopback connections are
 * accepted; everything else is refused before routing, token or not.
 * Commands run through {@link CommandDispatcher}, shared with relay mode.
 * Token pairing and the MJPEG stream exist only here.
 */
public class HttpServer {
    private final Context context;
    private final CommandDispatcher dispatcher;
    private final int port;
    private ServerSocket socket;
    private ExecutorService pool;
    private volatile boolean running;

    public HttpServer(Context context, int port) {
        this.context = context.getApplicationContext();
        this.dispatcher = new CommandDispatcher(context);
        this.port = port;
    }

    public boolean start() {
        try {
            socket = new ServerSocket(port);
        } catch (IOException e) {
            return false;
        }
        running = true;
        pool = Executors.newCachedThreadPool();
        Thread acceptor = new Thread(() -> {
            while (running) {
                try {
                    Socket client = socket.accept();
                    pool.execute(() -> handle(client));
                } catch (IOException e) {
                    if (running) {
                        try { Thread.sleep(200); } catch (InterruptedException ignored) { }
                    }
                }
            }
        }, "kuma-http-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        return true;
    }

    public void stop() {
        running = false;
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
        if (pool != null) pool.shutdownNow();
    }

    public boolean isRunning() { return running; }

    // ---------- request handling ----------

    private static class Request {
        String method;
        String path;
        Map<String, String> query = new HashMap<>();
        Map<String, String> headers = new HashMap<>();
        String body = "";
    }

    private void handle(Socket client) {
        try (Socket c = client) {
            c.setSoTimeout(120000);
            InetAddress remote = c.getInetAddress();
            boolean local = remote.isLoopbackAddress();
            if (!local && !ServerManager.isTailscaleAddress(remote)) {
                // Not on the tailnet: refuse everything, even with a token.
                respond(c.getOutputStream(), 403, "text/plain",
                        "direct mode accepts Tailscale connections only"
                                .getBytes(StandardCharsets.UTF_8));
                return;
            }
            Request req = readRequest(c.getInputStream());
            if (req == null) return;
            route(c, req, remote.getHostAddress());
        } catch (Exception ignored) {
        }
    }

    private Request readRequest(InputStream in) throws IOException {
        BufferedInputStream input = new BufferedInputStream(in);
        String line = readLine(input);
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(" ");
        if (parts.length < 2) return null;
        Request req = new Request();
        req.method = parts[0];
        String target = parts[1];
        int q = target.indexOf('?');
        req.path = q >= 0 ? target.substring(0, q) : target;
        if (q >= 0) {
            for (String pair : target.substring(q + 1).split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    req.query.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                }
            }
        }
        int contentLength = 0;
        String header;
        while ((header = readLine(input)) != null && !header.isEmpty()) {
            int colon = header.indexOf(':');
            if (colon > 0) {
                String name = header.substring(0, colon).trim().toLowerCase();
                String value = header.substring(colon + 1).trim();
                req.headers.put(name, value);
                if (name.equals("content-length")) {
                    try { contentLength = Integer.parseInt(value); } catch (Exception ignored) { }
                }
            }
        }
        if (contentLength > 0 && contentLength < 1_000_000) {
            byte[] body = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = input.read(body, read, contentLength - read);
                if (n < 0) break;
                read += n;
            }
            req.body = new String(body, 0, read, StandardCharsets.UTF_8);
        }
        return req;
    }

    private String readLine(BufferedInputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int ch;
        while ((ch = input.read()) != -1) {
            if (ch == '\n') break;
            if (ch != '\r') out.write(ch);
            if (out.size() > 16384) break;
        }
        if (ch == -1 && out.size() == 0) return null;
        return out.toString(StandardCharsets.UTF_8.name());
    }

    private boolean authorized(Request req) {
        String token = req.query.get("t");
        String auth = req.headers.get("authorization");
        if (auth != null && auth.startsWith("Bearer ")) token = auth.substring(7);
        return Pairing.isValid(context, token);
    }

    private void route(Socket client, Request req, String remoteIp) throws Exception {
        OutputStream out = client.getOutputStream();
        String path = req.path;

        if (path.equals("/") || path.equals("/index.html")) {
            respond(out, 200, "text/html; charset=utf-8",
                    WebUi.HTML.getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (path.equals("/api/pair") && req.method.equals("POST")) {
            JSONObject body = jsonBody(req);
            String label = body.optString("label", "Tailscale device");
            if (label.length() > 60) label = label.substring(0, 60);
            boolean allowed = Pairing.requestApproval(context, remoteIp, label);
            if (!allowed) {
                respondResult(out, CommandDispatcher.error(403,
                        "pairing was denied or timed out"));
                return;
            }
            String token = Pairing.issueToken(context);
            respondResult(out, CommandDispatcher.json(200,
                    new JSONObject().put("ok", true).put("token", token)));
            return;
        }
        if (!authorized(req)) {
            respondResult(out, CommandDispatcher.error(401, "unauthorized"));
            return;
        }
        if (path.equals("/api/stream.mjpg")) {
            stream(client, out, req);
            return;
        }
        respondResult(out, dispatcher.dispatch(req.method, path, req.query, jsonBody(req)));
    }

    /** MJPEG stream, direct mode only. Relay mode uses single screenshots. */
    private void stream(Socket client, OutputStream out, Request req) throws Exception {
        float scale = CommandDispatcher.parseFloat(req.query.get("scale"), 0.5f);
        int quality = (int) CommandDispatcher.parseFloat(req.query.get("quality"), 60f);
        int fps = (int) CommandDispatcher.parseFloat(req.query.get("fps"), 8f);
        long interval = 1000L / Math.max(1, Math.min(20, fps));
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: multipart/x-mixed-replace; boundary=kumaframe\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.flush();
        long lastSentFrameAt = 0;
        while (running && !client.isClosed()) {
            long started = System.currentTimeMillis();
            Bitmap frame = FrameStore.copyLatest();
            if (frame == null) {
                // No projection: fall back to accessibility screenshots, slower.
                ControlAccessibilityService acc = ControlAccessibilityService.instance;
                if (acc != null) frame = acc.screenshot();
                if (frame == null) {
                    Thread.sleep(1000);
                    continue;
                }
            } else if (FrameStore.latestAt() == lastSentFrameAt) {
                frame.recycle();
                Thread.sleep(50);
                continue;
            }
            lastSentFrameAt = FrameStore.latestAt();
            byte[] data = CommandDispatcher.jpeg(frame, scale, quality);
            frame.recycle();
            out.write(("--kumaframe\r\nContent-Type: image/jpeg\r\nContent-Length: "
                    + data.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(data);
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            long elapsed = System.currentTimeMillis() - started;
            if (elapsed < interval) Thread.sleep(interval - elapsed);
        }
    }

    private JSONObject jsonBody(Request req) {
        try {
            return req.body.isEmpty() ? new JSONObject() : new JSONObject(req.body);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void respondResult(OutputStream out, CommandDispatcher.Result result)
            throws Exception {
        String head = "HTTP/1.1 " + result.status + " " + statusText(result.status) + "\r\n"
                + "Content-Type: " + result.contentType + "\r\n"
                + "Content-Length: " + result.length() + "\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        if (result.file != null) {
            try (FileInputStream in = new FileInputStream(result.file)) {
                byte[] buffer = new byte[65536];
                int n;
                while ((n = in.read(buffer)) >= 0) out.write(buffer, 0, n);
            }
        } else {
            out.write(result.body);
        }
        out.flush();
    }

    private void respond(OutputStream out, int code, String type, byte[] data)
            throws IOException {
        String head = "HTTP/1.1 " + code + " " + statusText(code) + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }

    private String statusText(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 413: return "Payload Too Large";
            case 503: return "Service Unavailable";
            default: return "Error";
        }
    }
}
