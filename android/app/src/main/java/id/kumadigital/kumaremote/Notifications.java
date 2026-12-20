package id.kumadigital.kumaremote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/** All notification text comes from strings.xml. */
public class Notifications {
    public static final int ID_SERVER = 1001;
    public static final int ID_PAIR = 1002;
    public static final int ID_STREAM = 1003;
    public static final int ID_RELAY = 1004;
    public static final int ID_RELAY_PAIR = 1005;
    private static final String CHANNEL = "kuma_remote";

    private static void ensureChannel(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL, context.getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_HIGH);
            channel.setDescription(
                    context.getString(R.string.notification_channel_description));
            manager.createNotificationChannel(channel);
        }
    }

    private static PendingIntent actionIntent(Context context, String action, int code) {
        Intent intent = new Intent(context, ActionReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(context, code, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent openAppIntent(Context context) {
        Intent open = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static Notification.Builder base(Context context) {
        ensureChannel(context);
        return new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentIntent(openAppIntent(context));
    }

    public static Notification serverNotification(Context context, String text) {
        return base(context)
                .setContentTitle(context.getString(R.string.notification_server_title))
                .setContentText(text)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null,
                        context.getString(R.string.notification_stop),
                        actionIntent(context, ActionReceiver.ACTION_STOP, 1)).build())
                .build();
    }

    public static void showServer(Context context, String text) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.notify(ID_SERVER, serverNotification(context, text));
    }

    public static void hideServer(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.cancel(ID_SERVER);
    }

    public static void showPairRequest(Context context, String fromIp, String label) {
        Notification notification = base(context)
                .setContentTitle(context.getString(R.string.notification_pair_title))
                .setContentText(context.getString(
                        R.string.notification_pair_text, label, fromIp))
                .setStyle(new Notification.BigTextStyle().bigText(context.getString(
                        R.string.notification_pair_big, label, fromIp)))
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null,
                        context.getString(R.string.approve),
                        actionIntent(context, ActionReceiver.ACTION_PAIR_ALLOW, 2)).build())
                .addAction(new Notification.Action.Builder(null,
                        context.getString(R.string.deny),
                        actionIntent(context, ActionReceiver.ACTION_PAIR_DENY, 3)).build())
                .build();
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.notify(ID_PAIR, notification);
    }

    public static void hidePairRequest(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.cancel(ID_PAIR);
    }

    public static Notification relayNotification(Context context, String text) {
        return base(context)
                .setContentTitle(context.getString(R.string.notification_relay_title))
                .setContentText(text)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null,
                        context.getString(R.string.notification_disconnect),
                        actionIntent(context, ActionReceiver.ACTION_RELAY_DISCONNECT, 4)).build())
                .build();
    }

    /** Refreshes the ongoing relay notification text in place. */
    public static void updateRelay(Context context, String text) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.notify(ID_RELAY, relayNotification(context, text));
    }

    public static void showRelayPairRequest(Context context, String label,
                                            String fingerprint) {
        Notification notification = base(context)
                .setContentTitle(context.getString(R.string.notification_relay_pair_title))
                .setContentText(context.getString(
                        R.string.notification_relay_pair_text, label))
                .setStyle(new Notification.BigTextStyle().bigText(context.getString(
                        R.string.notification_relay_pair_big, label, fingerprint)))
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null,
                        context.getString(R.string.approve),
                        actionIntent(context, ActionReceiver.ACTION_RELAY_ALLOW, 5)).build())
                .addAction(new Notification.Action.Builder(null,
                        context.getString(R.string.deny),
                        actionIntent(context, ActionReceiver.ACTION_RELAY_DENY, 6)).build())
                .build();
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.notify(ID_RELAY_PAIR, notification);
    }

    public static void hideRelayPairRequest(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.cancel(ID_RELAY_PAIR);
    }
}
