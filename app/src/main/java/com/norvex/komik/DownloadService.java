package com.norvex.komik;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Service latar: tahan CPU + WiFi selama ada unduhan (http-DM dipolling,
 * torrent thread jalan di sini logikanya via DownloadCenter).
 * Mati sendiri saat antrean kosong.
 */
public class DownloadService extends Service {

    private static final String CH = "komik_bg";
    private PowerManager.WakeLock wl;
    private WifiManager.WifiLock wifi;

    public static void ensureRunning(Context ctx) {
        try {
            Intent it = new Intent(ctx, DownloadService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(it);
            else ctx.startService(it);
        } catch (Exception ignored1) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                NotificationChannel ch = new NotificationChannel(CH, "Unduhan latar", NotificationManager.IMPORTANCE_LOW);
                try { nm.createNotificationChannel(ch); } catch (Exception ignored2) {}
            }
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CH);
            else b = new Notification.Builder(this);
            b.setContentTitle("Komik: unduhan latar aktif")
             .setContentText("Menahan CPU + WiFi selama mengunduh")
             .setSmallIcon(android.R.drawable.stat_sys_download);
            startForeground(3101, b.build());
        } catch (Exception ignored3) {}
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Komik:dl");
            wl.setReferenceCounted(false);
            try { wl.acquire(12 * 3600 * 1000L); } catch (Exception ignored4) { try { wl.acquire(); } catch (Exception ignored5) {} }
        } catch (Exception ignored6) {}
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Komik:dl");
            wifi.setReferenceCounted(false);
            try { wifi.acquire(); } catch (Exception ignored7) {}
        } catch (Exception ignored8) {}
        // pantau antrean: kosong 10 detik -> stopSelf
        new Thread(() -> {
            try {
                int empty = 0;
                while (true) {
                    try { Thread.sleep(2000); } catch (Exception ignored9) { break; }
                    boolean busy = DownloadCenter.hasActive();
                    if (busy) empty = 0;
                    else if (++empty >= 5) break;
                }
            } catch (Exception ignored10) {
            } finally {
                try { stopSelf(); } catch (Exception ignored11) {}
            }
        }).start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception ignored12) {}
        try { if (wifi != null && wifi.isHeld()) wifi.release(); } catch (Exception ignored13) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
