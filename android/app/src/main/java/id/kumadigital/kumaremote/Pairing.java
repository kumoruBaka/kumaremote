package id.kumadigital.kumaremote;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Token store + one pending pairing approval at a time. */
public class Pairing {
    private static final String PREFS = "pairing";
    private static final String KEY_TOKENS = "tokens";
    private static CountDownLatch pendingLatch;
    private static AtomicReference<Boolean> pendingDecision;
    public static volatile String pendingLabel;
    public static volatile String pendingIp;

    private static final Object LOCK = new Object();

    public static boolean requestApproval(Context context, String ip, String label) {
        CountDownLatch latch;
        AtomicReference<Boolean> decision;
        synchronized (LOCK) {
            if (pendingLatch != null) return false;
            latch = new CountDownLatch(1);
            decision = new AtomicReference<>(false);
            pendingLatch = latch;
            pendingDecision = decision;
            pendingLabel = label;
            pendingIp = ip;
        }
        Notifications.showPairRequest(context, ip, label);
        boolean decided = false;
        try {
            // Wait WITHOUT holding the lock, otherwise decide() can never run.
            decided = latch.await(90, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        boolean allowed = decided && decision.get();
        synchronized (LOCK) {
            if (pendingLatch == latch) {
                pendingLatch = null;
                pendingDecision = null;
                pendingLabel = null;
                pendingIp = null;
            }
        }
        Notifications.hidePairRequest(context);
        return allowed;
    }

    public static void decide(boolean allow) {
        CountDownLatch latch;
        AtomicReference<Boolean> decision;
        synchronized (LOCK) {
            latch = pendingLatch;
            decision = pendingDecision;
        }
        if (latch != null && decision != null) {
            decision.set(allow);
            latch.countDown();
        }
    }

    public static String issueToken(Context context) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        String token = sb.toString();
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Set<String> tokens = new HashSet<>(prefs.getStringSet(KEY_TOKENS, new HashSet<>()));
        tokens.add(token);
        prefs.edit().putStringSet(KEY_TOKENS, tokens).apply();
        return token;
    }

    public static boolean isValid(Context context, String token) {
        if (token == null || token.isEmpty()) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getStringSet(KEY_TOKENS, new HashSet<>()).contains(token);
    }

    public static int tokenCount(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getStringSet(KEY_TOKENS, new HashSet<>()).size();
    }

    public static void revokeAll(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_TOKENS).apply();
    }
}
