package id.kumadigital.kumaremote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Notification button actions. The receiver is not exported. */
public class ActionReceiver extends BroadcastReceiver {
    public static final String ACTION_STOP = "id.kumadigital.kumaremote.STOP";
    public static final String ACTION_PAIR_ALLOW = "id.kumadigital.kumaremote.PAIR_ALLOW";
    public static final String ACTION_PAIR_DENY = "id.kumadigital.kumaremote.PAIR_DENY";
    public static final String ACTION_RELAY_ALLOW = "id.kumadigital.kumaremote.RELAY_ALLOW";
    public static final String ACTION_RELAY_DENY = "id.kumadigital.kumaremote.RELAY_DENY";
    public static final String ACTION_RELAY_DISCONNECT =
            "id.kumadigital.kumaremote.RELAY_DISCONNECT";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            ServerManager.get(context).stopAll();
        } else if (ACTION_PAIR_ALLOW.equals(action)) {
            Pairing.decide(true);
            Notifications.hidePairRequest(context);
        } else if (ACTION_PAIR_DENY.equals(action)) {
            Pairing.decide(false);
            Notifications.hidePairRequest(context);
        } else if (ACTION_RELAY_ALLOW.equals(action)) {
            RelayClient.get(context).approve();
        } else if (ACTION_RELAY_DENY.equals(action)) {
            RelayClient.get(context).deny();
        } else if (ACTION_RELAY_DISCONNECT.equals(action)) {
            RelayClient.get(context).disconnect();
        }
    }
}
