package id.kumadigital.kumaremote;

import android.graphics.Bitmap;

public class FrameStore {
    private static Bitmap latest;
    private static long latestAt;

    public static synchronized void put(Bitmap bitmap) {
        Bitmap old = latest;
        latest = bitmap;
        latestAt = System.currentTimeMillis();
        if (old != null && old != bitmap) old.recycle();
    }

    public static synchronized Bitmap copyLatest() {
        if (latest == null || latest.isRecycled()) return null;
        return latest.copy(Bitmap.Config.ARGB_8888, false);
    }

    public static synchronized long latestAt() { return latestAt; }
    public static synchronized boolean hasFrame() { return latest != null && !latest.isRecycled(); }

    public static synchronized void clear() {
        if (latest != null) latest.recycle();
        latest = null;
        latestAt = 0;
    }
}
