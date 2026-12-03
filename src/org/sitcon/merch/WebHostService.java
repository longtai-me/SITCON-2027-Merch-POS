package org.sitcon.merch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import java.util.List;

/**
 * SITCON 2027 紀念品攤位網頁主機前景服務：
 * 預設關閉，無 BOOT_COMPLETED；僅在使用者於 NB55「設定」手動開啟時才啟動（預設埠 8081）。
 */
public class WebHostService extends Service {
    public static final String ACTION_START = "org.sitcon.merch.WEB_START";
    public static final String ACTION_RESTART = "org.sitcon.merch.WEB_RESTART";
    public static final String ACTION_STOP = "org.sitcon.merch.WEB_STOP";

    private static final String CHANNEL_ID = "sitcon_merch_web_host";
    private static final int NOTIF_ID = 2027;

    public static void start(Context c) {
        Intent it = new Intent(c, WebHostService.class);
        it.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(it);
        else c.startService(it);
    }

    public static void restartIfRunning(Context c) {
        if (!AppCore.get(c).isWebRunning()) return;
        Intent it = new Intent(c, WebHostService.class);
        it.setAction(ACTION_RESTART);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(it);
        else c.startService(it);
    }

    public static void stopHost(Context c) {
        AppCore.get(c).stopWebServer();
        c.stopService(new Intent(c, WebHostService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        AppCore core = AppCore.get(this);
        if (ACTION_STOP.equals(action)) {
            core.stopWebServer();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIF_ID, buildNotification(core));
        try {
            if (ACTION_RESTART.equals(action)) core.restartWebServer();
            else core.startWebServer();
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(core));
        } catch (Exception e) {
            core.setWebError(e.getMessage());
            stopForeground(true);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        AppCore.get(this).stopWebServer();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "SITCON 2027 紀念品網頁主機", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("顯示 SITCON 紀念品網頁版位址並保持區網連線");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(AppCore core) {
        List<String> urls = core.getLanUrls();
        String text = urls.isEmpty()
                ? ("已啟動（埠 " + core.getWebPort() + "，請連接 Wi-Fi 或熱點）")
                : ("同區網開啟：" + urls.get(0));
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent openPi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), piFlags);
        PendingIntent stopPi = PendingIntent.getService(this, 1,
                new Intent(this, WebHostService.class).setAction(ACTION_STOP), piFlags);

        int iconRes = getApplicationInfo().icon;
        if (iconRes == 0) iconRes = android.R.drawable.ic_dialog_info;
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return nb.setSmallIcon(iconRes)
                .setContentTitle("SITCON 2027 紀念品・" + (core.isWebTlsActive() || core.webTlsEnabled() ? "HTTPS" : "HTTP") + " 網頁主機運作中")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(0, "停止主機", stopPi).build())
                .build();
    }
}
