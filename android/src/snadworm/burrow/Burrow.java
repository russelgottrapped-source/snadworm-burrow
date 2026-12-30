package snadworm.burrow;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ProxyInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.OsConstants;
import android.util.Base64;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Keeps Burrow itself, a Go program, running next to the app.
 *
 * VPN mode sends nothing through the VPN: it has no routes. Android leaves an app with a VPN alone, and passes its proxy
 * on to browsers and other apps. That proxy is Burrow, which knows the service addresses, the exit and the ad blocker.
 */
public class Burrow extends VpnService {
    static final int PROXY = 47881;
    static volatile String key = "";     // signs the app in to the page, new at every start
    static volatile boolean awake;       // the page answers
    static volatile boolean vpn;
    static volatile String trouble = "";

    private Process program;
    private ParcelFileDescriptor tunnel;
    private boolean ending;
    private final Handler main = new Handler(Looper.getMainLooper());

    static SharedPreferences settings(Context c) { return c.getSharedPreferences("app", MODE_PRIVATE); }

    static File folder() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Burrow");
    }

    static void wake(Context c) { c.startForegroundService(new Intent(c, Burrow.class)); }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        NotificationManager notes = getSystemService(NotificationManager.class);
        notes.createNotificationChannel(new NotificationChannel("on", "Burrow is running", NotificationManager.IMPORTANCE_LOW));
        notes.createNotificationChannel(new NotificationChannel("alerts", "Alerts", NotificationManager.IMPORTANCE_DEFAULT));
        startForeground(1, note("on", "Connected to your devices while this is here.").setOngoing(true).build());
        settings(this).edit().putBoolean("run", true).apply();
        if (program == null) begin();
        applyVpn();
        return START_STICKY;
    }

    private Notification.Builder note(String channel, String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, Main.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, channel).setSmallIcon(R.drawable.icon).setContentTitle("Burrow")
                .setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setContentIntent(open);
    }

    private void begin() {
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        key = Base64.encodeToString(random, Base64.NO_WRAP);
        ProcessBuilder b = new ProcessBuilder(getApplicationInfo().nativeLibraryDir + "/libburrow.so",
                "-attached", "-window=false", "-name", Build.MODEL, "-data", new File(getFilesDir(), "burrow").getPath(),
                "-inbox", folder().getPath(), "-web", "127.0.0.1:47443", "-dns", "127.0.0.1:47853");
        b.environment().put("BURROW_KEY", key);
        b.redirectErrorStream(true);
        try {
            program = b.start(); // it stops by itself when this app does, because its input ends then
        } catch (Exception e) {
            trouble = "The worm can't surface. " + e.getMessage();
            return;
        }
        Process mine = program;
        new Thread(() -> {
            String last = "";
            try (BufferedReader r = new BufferedReader(new InputStreamReader(mine.getInputStream()))) {
                for (String line; (line = r.readLine()) != null; last = line) {
                    if (line.startsWith("ALERT\t")) {
                        getSystemService(NotificationManager.class).notify((int) (System.nanoTime() >>> 20), note("alerts", line.substring(6)).setAutoCancel(true).build());
                    } else if (line.startsWith("Burrow is awake")) {
                        trouble = "";
                        awake = true;
                    } else {
                        Log.i("Burrow", line);
                    }
                }
                int code = mine.waitFor();
                String why = last;
                main.post(() -> stopped(mine, code, why));
            } catch (Exception e) {
                main.post(() -> stopped(mine, 1, e.getMessage()));
            }
        }).start();
    }

    private void stopped(Process which, int code, String why) {
        if (which != program || ending) return;
        program = null;
        awake = false;
        closeTunnel(); // or browsers would keep asking a proxy that is gone
        if (code == 0) { // the owner chose Stop Burrow
            settings(this).edit().putBoolean("run", false).apply();
            stopForeground(true);
            stopSelf();
            return;
        }
        trouble = why;
        main.postDelayed(() -> { if (program == null && !ending) { begin(); applyVpn(); } }, 3000);
    }

    private void applyVpn() {
        boolean want = settings(this).getBoolean("vpn", false) && program != null;
        if (!want) { closeTunnel(); return; }
        if (tunnel != null) return;
        try {
            if (VpnService.prepare(this) != null) return; // the owner has to allow it again, in the app
            tunnel = new Builder().setSession("Burrow").addAddress("10.111.222.1", 32)
                    .allowFamily(OsConstants.AF_INET).allowFamily(OsConstants.AF_INET6).setMetered(false)
                    .setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", PROXY, Arrays.asList("127.0.0.1", "localhost")))
                    .establish();
        } catch (Exception e) {
            Log.w("Burrow", "VPN mode", e);
        }
        vpn = tunnel != null;
    }

    private void closeTunnel() {
        vpn = false;
        try { if (tunnel != null) tunnel.close(); } catch (Exception ignored) { }
        tunnel = null;
    }

    /** Another VPN took over, or the owner switched this one off in Android's settings. The rest keeps running. */
    @Override public void onRevoke() {
        settings(this).edit().putBoolean("vpn", false).apply();
        closeTunnel();
    }

    @Override public void onDestroy() {
        ending = true;
        awake = false;
        closeTunnel();
        if (program != null) program.destroy();
        super.onDestroy();
    }
}
