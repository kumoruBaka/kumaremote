package id.kumadigital.kumaremote;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

/** Owns the direct-mode HTTP server and its remembered on/off choice. */
public class ServerManager {
    /** Set at build time (KUMA_DIRECT_PORT), 8765 unless a variant overrides it. */
    public static final int PORT = BuildConfig.DIRECT_PORT;
    private static ServerManager instance;
    private final Context context;
    private HttpServer server;
    private long startedAt;

    private ServerManager(Context context) {
        this.context = context.getApplicationContext();
    }

    public static synchronized ServerManager get(Context context) {
        if (instance == null) instance = new ServerManager(context);
        return instance;
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences("server", Context.MODE_PRIVATE);
    }

    /** True unless the user explicitly stopped the server. */
    public boolean isEnabled() {
        return prefs().getBoolean("enabled", true);
    }

    public synchronized boolean start() {
        prefs().edit().putBoolean("enabled", true).apply();
        if (server != null && server.isRunning()) return true;
        server = new HttpServer(context, PORT);
        boolean ok = server.start();
        if (ok) {
            startedAt = System.currentTimeMillis();
            // A foreground service keeps the process (and with it the
            // accessibility service) alive; without it, aggressive battery
            // management kills the process and Settings marks the
            // accessibility service as malfunctioning.
            try {
                context.startForegroundService(new Intent(context, ServerService.class));
            } catch (Exception ignored) {
                Notifications.showServer(context,
                        context.getString(R.string.notification_server_text, PORT));
            }
        }
        return ok;
    }

    public synchronized void stopAll() {
        // Remember the explicit stop so a later accessibility rebind does
        // not resurrect the server behind the user's back.
        prefs().edit().putBoolean("enabled", false).apply();
        if (server != null) server.stop();
        server = null;
        context.stopService(new Intent(context, ProjectionService.class));
        context.stopService(new Intent(context, ServerService.class));
        Notifications.hideServer(context);
    }

    public synchronized boolean isRunning() {
        return server != null && server.isRunning();
    }

    public long startedAt() { return startedAt; }

    /** Tailscale addresses live in the CGNAT range 100.64.0.0/10. */
    public static boolean isTailscaleAddress(InetAddress address) {
        if (!(address instanceof Inet4Address)) return false;
        byte[] b = address.getAddress();
        int first = b[0] & 0xFF;
        int second = b[1] & 0xFF;
        return first == 100 && second >= 64 && second <= 127;
    }

    public static String tailscaleIp() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                Enumeration<InetAddress> addresses = interfaces.nextElement().getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (isTailscaleAddress(address)) return address.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }
}
