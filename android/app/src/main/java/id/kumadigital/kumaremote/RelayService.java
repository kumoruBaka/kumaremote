package id.kumadigital.kumaremote;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground service that keeps the process (and the outbound relay
 * WebSocket) alive while relay mode is connected. The notification text
 * is refreshed by {@link RelayClient} as the session state changes.
 */
public class RelayService extends Service {
    public static final String EXTRA_TEXT = "text";

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String text = intent != null ? intent.getStringExtra(EXTRA_TEXT) : null;
        if (text == null) {
            text = getString(R.string.notification_relay_text,
                    RelayClient.get(this).roomCode());
        }
        Notification notification = Notifications.relayNotification(this, text);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifications.ID_RELAY, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Notifications.ID_RELAY, notification, 0);
        } else {
            startForeground(Notifications.ID_RELAY, notification);
        }
        // Not sticky: if the process dies, the socket is gone too, and a
        // restarted service would show a connection that does not exist.
        return START_NOT_STICKY;
    }
}
