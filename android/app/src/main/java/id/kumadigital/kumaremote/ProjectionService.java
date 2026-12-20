package id.kumadigital.kumaremote;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.nio.ByteBuffer;

public class ProjectionService extends Service {
    public static volatile boolean running;
    private static volatile ProjectionService instance;
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private boolean shuttingDown;
    private MediaProjection.Callback callback;
    private int width;
    private int height;
    private int density;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification notification = Notifications.serverNotification(this,
                getString(R.string.notification_stream_text));
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Notifications.ID_STREAM, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(Notifications.ID_STREAM, notification);
        }
        if (intent == null || !intent.hasExtra("resultCode")) {
            stopSelf();
            return START_NOT_STICKY;
        }
        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        try {
            projection = manager.getMediaProjection(resultCode, data);
        } catch (Exception e) {
            stopSelf();
            return START_NOT_STICKY;
        }
        shuttingDown = false;
        callback = new MediaProjection.Callback() {
            @Override public void onStop() { shutdown(); }
        };
        projection.registerCallback(callback, null);

        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = getSystemService(WindowManager.class);
        wm.getDefaultDisplay().getRealMetrics(metrics);
        width = metrics.widthPixels;
        height = metrics.heightPixels;
        density = metrics.densityDpi;

        thread = new HandlerThread("kuma-capture");
        thread.start();
        handler = new Handler(thread.getLooper());
        createReaderAndDisplay();
        instance = this;
        running = true;
        ServerManager.get(this).start();
        return START_NOT_STICKY;
    }

    private void createReaderAndDisplay() {
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(r -> {
            Image image = null;
            try {
                image = r.acquireLatestImage();
                if (image == null) return;
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer buffer = plane.getBuffer();
                int pixelStride = plane.getPixelStride();
                int rowStride = plane.getRowStride();
                int rowPadding = rowStride - pixelStride * width;
                Bitmap bitmap = Bitmap.createBitmap(
                        width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888);
                bitmap.copyPixelsFromBuffer(buffer);
                if (rowPadding != 0) {
                    Bitmap cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height);
                    bitmap.recycle();
                    bitmap = cropped;
                }
                FrameStore.put(bitmap);
            } catch (Exception ignored) {
            } finally {
                if (image != null) image.close();
            }
        }, handler);
        if (virtualDisplay == null) {
            virtualDisplay = projection.createVirtualDisplay(
                    "KumaRemote", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, handler);
        } else {
            virtualDisplay.resize(width, height, density);
            virtualDisplay.setSurface(reader.getSurface());
        }
    }

    /** Called by the HTTP layer before serving a frame, to follow rotation. */
    public static void requestResize() {
        ProjectionService service = instance;
        if (service != null && service.handler != null) {
            service.handler.post(service::checkResize);
        }
    }

    private void checkResize() {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = getSystemService(WindowManager.class);
        wm.getDefaultDisplay().getRealMetrics(metrics);
        if (metrics.widthPixels != width || metrics.heightPixels != height) {
            width = metrics.widthPixels;
            height = metrics.heightPixels;
            density = metrics.densityDpi;
            if (reader != null) reader.close();
            createReaderAndDisplay();
        }
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    private synchronized void shutdown() {
        // Idempotent: projection.stop() fires Callback.onStop(), which calls
        // back into here. The old version could recurse and crash the
        // process, which is what made Settings report the accessibility
        // service as malfunctioning after stopping the server.
        if (shuttingDown) return;
        shuttingDown = true;
        running = false;
        if (instance == this) instance = null;
        FrameStore.clear();
        VirtualDisplay display = virtualDisplay;
        ImageReader imageReader = reader;
        MediaProjection mediaProjection = projection;
        virtualDisplay = null;
        reader = null;
        projection = null;
        try { if (display != null) display.release(); } catch (Exception ignored) { }
        try { if (imageReader != null) imageReader.close(); } catch (Exception ignored) { }
        if (mediaProjection != null) {
            try {
                if (callback != null) mediaProjection.unregisterCallback(callback);
            } catch (Exception ignored) { }
            try { mediaProjection.stop(); } catch (Exception ignored) { }
        }
        callback = null;
        if (thread != null) thread.quitSafely();
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Exception ignored) { }
        stopSelf();
    }
}
