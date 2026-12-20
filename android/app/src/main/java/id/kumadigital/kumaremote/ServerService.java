package id.kumadigital.kumaremote;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground service that only keeps the process alive while the direct
 * HTTP server runs. Without it, aggressive battery management on some
 * phones kills the cached process once the screen stream stops, and
 * Settings then reports the accessibility service as malfunctioning.
 */
public class ServerService extends Service {
    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification notification = Notifications.serverNotification(this,
                getString(R.string.notification_server_text, ServerManager.PORT));
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifications.ID_SERVER, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Notifications.ID_SERVER, notification, 0);
        } else {
            startForeground(Notifications.ID_SERVER, notification);
        }
        return START_STICKY;
    }
}
