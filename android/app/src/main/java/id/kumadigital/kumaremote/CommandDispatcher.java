package id.kumadigital.kumaremote;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.os.BatteryManager;
import android.os.Environment;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * The command set shared by both transports. Direct mode reaches it over
 * HTTP after token pairing; relay mode reaches it inside encrypted frames
 * after the owner approves the session. The MJPEG stream and token pairing
 * are direct-mode only and deliberately not handled here.
 */
public class CommandDispatcher {
    private final Context context;

    public CommandDispatcher(Context context) {
        this.context = context.getApplicationContext();
    }

    public static final class Result {
        public final int status;
        public final String contentType;
        /** Response body bytes, or null when {@link #file} is set. */
        public final byte[] body;
        /** A file to stream (direct mode) or read with a cap (relay mode). */
        public final File file;

        private Result(int status, String contentType, byte[] body, File file) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
            this.file = file;
        }

        public long length() {
            return file != null ? file.length() : body.length;
        }

        public byte[] readAll() throws Exception {
            if (file == null) return body;
            try (FileInputStream in = new FileInputStream(file)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[65536];
                int n;
                while ((n = in.read(buffer)) >= 0) out.write(buffer, 0, n);
                return out.toByteArray();
            }
        }
    }

    public static Result json(int status, JSONObject json) {
        return new Result(status, "application/json",
                json.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    public static Result error(int status, String message) {
        try {
            return json(status, new JSONObject().put("ok", false).put("error", message));
        } catch (Exception e) {
            return new Result(status, "application/json",
                    "{\"ok\":false}".getBytes(StandardCharsets.UTF_8), null);
        }
    }

    /**
     * Runs one command. {@code path} has no query string; query parameters
     * arrive in {@code query} and the JSON request body in {@code body}
     * (never null).
     */
    public Result dispatch(String method, String path, Map<String, String> query,
                           JSONObject body) {
        try {
            switch (path) {
                case "/api/status": return status();
                case "/api/shot.jpg": return shot(query);
                case "/api/tap": return tap(body, false);
                case "/api/longpress": return tap(body, true);
                case "/api/swipe": return swipe(body);
                case "/api/key": return key(body);
                case "/api/text": return text(body);
                case "/api/apps": return apps();
                case "/api/launch": return launch(body);
                case "/api/files": return files(query);
                case "/api/file": return file(query);
                default: return error(404, "not found");
            }
        } catch (Exception e) {
            return error(500, "command failed: " + e.getMessage());
        }
    }

    // ---------- endpoints ----------

    private int[] displaySize() {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = context.getSystemService(WindowManager.class);
        wm.getDefaultDisplay().getRealMetrics(metrics);
        return new int[]{metrics.widthPixels, metrics.heightPixels};
    }

    private Result status() throws Exception {
        int[] size = displaySize();
        BatteryManager battery = context.getSystemService(BatteryManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        ControlAccessibilityService acc = ControlAccessibilityService.instance;
        JSONObject json = new JSONObject()
                .put("ok", true)
                .put("accessibility", acc != null)
                .put("projection", ProjectionService.running)
                .put("frameAgeMs", FrameStore.hasFrame()
                        ? System.currentTimeMillis() - FrameStore.latestAt() : -1)
                .put("width", size[0])
                .put("height", size[1])
                .put("battery", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
                .put("screenOn", power.isInteractive())
                .put("foreground", acc != null ? acc.foregroundPackage() : "")
                .put("pairedClients", Pairing.tokenCount(context))
                .put("model", android.os.Build.MODEL)
                .put("android", android.os.Build.VERSION.RELEASE);
        return json(200, json);
    }

    /** Latest stream frame, or an accessibility screenshot as fallback. */
    public Bitmap currentFrame() {
        ProjectionService.requestResize();
        Bitmap frame = FrameStore.copyLatest();
        if (frame != null) return frame;
        ControlAccessibilityService acc = ControlAccessibilityService.instance;
        if (acc != null) return acc.screenshot();
        return null;
    }

    public static byte[] jpeg(Bitmap bitmap, float scale, int quality) {
        Bitmap scaled = bitmap;
        if (scale > 0 && scale < 1) {
            scaled = Bitmap.createScaledBitmap(bitmap,
                    Math.max(1, (int) (bitmap.getWidth() * scale)),
                    Math.max(1, (int) (bitmap.getHeight() * scale)), true);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out);
        if (scaled != bitmap) scaled.recycle();
        return out.toByteArray();
    }

    private Result shot(Map<String, String> query) {
        Bitmap frame = currentFrame();
        if (frame == null) {
            return error(503, "no frame available: turn on accessibility control "
                    + "or start the screen stream");
        }
        float scale = parseFloat(query.get("scale"), 1f);
        int quality = (int) parseFloat(query.get("quality"), 80f);
        byte[] data = jpeg(frame, scale, quality);
        frame.recycle();
        return new Result(200, "image/jpeg", data, null);
    }

    private Result tap(JSONObject body, boolean longPress) throws Exception {
        ControlAccessibilityService acc = ControlAccessibilityService.instance;
        if (acc == null) return accessibilityOff();
        int[] size = displaySize();
        float x = (float) body.optDouble("x", -1) * size[0];
        float y = (float) body.optDouble("y", -1) * size[1];
        long duration = longPress ? body.optLong("duration", 600) : body.optLong("duration", 60);
        boolean ok = acc.gesture(new float[]{x}, new float[]{y}, duration);
        return json(ok ? 200 : 500, new JSONObject().put("ok", ok));
    }

    private Result swipe(JSONObject body) throws Exception {
        ControlAccessibilityService acc = ControlAccessibilityService.instance;
        if (acc == null) return accessibilityOff();
        int[] size = displaySize();
        float x1 = (float) body.optDouble("x1", 0) * size[0];
        float y1 = (float) body.optDouble("y1", 0) * size[1];
        float x2 = (float) body.optDouble("x2", 0) * size[0];
        float y2 = (float) body.optDouble("y2", 0) * size[1];
        long duration = body.optLong("duration", 300);
        int steps = 12;
        float[] xs = new float[steps];
        float[] ys = new float[steps];
        for (int i = 0; i < steps; i++) {
            float t = i / (float) (steps - 1);
            xs[i] = x1 + (x2 - x1) * t;
            ys[i] = y1 + (y2 - y1) * t;
        }
        boolean ok = acc.gesture(xs, ys, duration);
        return json(ok ? 200 : 500, new JSONObject().put("ok", ok));
    }

    private Result key(JSONObject body) throws Exception {
        String action = body.optString("action", "");
        boolean ok;
        if (action.equals("wake")) {
            PowerManager power = context.getSystemService(PowerManager.class);
            PowerManager.WakeLock lock = power.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "kumaremote:wake");
            lock.acquire(3000);
            ok = true;
        } else {
            ControlAccessibilityService acc = ControlAccessibilityService.instance;
            if (acc == null) return accessibilityOff();
            ok = action.equals("enter") ? acc.imeEnter() : acc.global(action);
        }
        return json(ok ? 200 : 500, new JSONObject().put("ok", ok));
    }

    private Result text(JSONObject body) throws Exception {
        ControlAccessibilityService acc = ControlAccessibilityService.instance;
        if (acc == null) return accessibilityOff();
        boolean ok = acc.setText(body.optString("text", ""), body.optBoolean("append", false));
        return json(ok ? 200 : 500, new JSONObject().put("ok", ok)
                .put("error", ok ? "" : "no text field is focused"));
    }

    private Result apps() throws Exception {
        PackageManager pm = context.getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> list = pm.queryIntentActivities(intent, 0);
        JSONArray array = new JSONArray();
        for (ResolveInfo info : list) {
            array.put(new JSONObject()
                    .put("label", info.loadLabel(pm).toString())
                    .put("package", info.activityInfo.packageName));
        }
        return json(200, new JSONObject().put("ok", true).put("apps", array));
    }

    private Result launch(JSONObject body) throws Exception {
        String pkg = body.optString("package", "");
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(pkg);
        if (intent == null) return error(404, "app not found");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
        return json(200, new JSONObject().put("ok", true));
    }

    // ---------- files (needs all-files access granted in the app) ----------

    private File resolveSharedPath(String path) throws Exception {
        File root = new File("/storage/emulated/0").getCanonicalFile();
        File target = new File(path == null || path.isEmpty()
                ? root.getPath() : path).getCanonicalFile();
        if (!target.getPath().equals(root.getPath())
                && !target.getPath().startsWith(root.getPath() + "/")) {
            return null;
        }
        return target;
    }

    private Result files(Map<String, String> query) throws Exception {
        if (!Environment.isExternalStorageManager()) {
            return error(503, "all-files access is not allowed in the Kuma Remote app");
        }
        File dir = resolveSharedPath(query.get("path"));
        if (dir == null) return error(403, "path is outside shared storage");
        File[] entries = dir.listFiles();
        if (entries == null) return error(404, "folder not found or not readable");
        java.util.Arrays.sort(entries, (a, b) -> {
            if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
            return a.getName().compareToIgnoreCase(b.getName());
        });
        JSONArray array = new JSONArray();
        for (File entry : entries) {
            array.put(new JSONObject()
                    .put("name", entry.getName())
                    .put("path", entry.getPath())
                    .put("dir", entry.isDirectory())
                    .put("size", entry.isDirectory() ? 0 : entry.length())
                    .put("modified", entry.lastModified()));
        }
        return json(200, new JSONObject().put("ok", true)
                .put("path", dir.getPath()).put("files", array));
    }

    private Result file(Map<String, String> query) throws Exception {
        if (!Environment.isExternalStorageManager()) {
            return error(503, "all-files access is not allowed in the Kuma Remote app");
        }
        File target = resolveSharedPath(query.get("path"));
        if (target == null || !target.isFile()) return error(404, "file not found");
        return new Result(200, "application/octet-stream", null, target);
    }

    private Result accessibilityOff() {
        return error(503, "Kuma Remote accessibility control is not on");
    }

    public static float parseFloat(String value, float fallback) {
        try {
            return value == null ? fallback : Float.parseFloat(value);
        } catch (Exception e) {
            return fallback;
        }
    }
}
