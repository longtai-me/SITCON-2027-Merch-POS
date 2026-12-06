package org.sitcon.merch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SITCON 2027 紀念品攤位網頁主機前景服務：
 * 預設關閉，無 BOOT_COMPLETED；僅在使用者於 NB55「設定」手動開啟時才啟動（預設埠 8081）。
 * 運作期間持有 PARTIAL_WAKE_LOCK 與低延遲 WifiLock 避免螢幕休眠造成 iOS／網頁連線逾時，
 * 並透過 mDNS（_sitconpos._tcp.）廣播供區網內 iOS 收銀端自動探索。
 */
public class WebHostService extends Service {
    public static final String ACTION_START = "org.sitcon.merch.WEB_START";
    public static final String ACTION_RESTART = "org.sitcon.merch.WEB_RESTART";
    public static final String ACTION_STOP = "org.sitcon.merch.WEB_STOP";

    private static final String TAG = "SitconWebHost";
    private static final String CHANNEL_ID = "sitcon_merch_web_host";
    private static final int NOTIF_ID = 2027;
    private static final String NSD_SERVICE_TYPE = "_sitconpos._tcp.";

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener nsdListener;
    private ExecutorService hostExec;
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    public static void start(Context c) {
        AppCore.get(c).setWebHostDesired(true);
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
        AppCore core = AppCore.get(c);
        core.setWebHostDesired(false);
        core.stopWebServer();
        c.stopService(new Intent(c, WebHostService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        ensureChannel();
        hostExec = Executors.newSingleThreadExecutor();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        final String action = intent != null ? intent.getAction() : ACTION_START;
        final AppCore core = AppCore.get(this);
        if (ACTION_STOP.equals(action)) {
            stopped.set(true);
            core.setWebHostDesired(false);
            unregisterNsd();
            releaseLocks();
            stopForeground(true);
            ExecutorService exec = hostExec;
            if (exec != null && !exec.isShutdown()) {
                exec.execute(new Runnable() {
                    @Override public void run() {
                        core.stopWebServer();
                        core.audit("NOTIFICATION", "LOCAL", "WEB_HOST_STOP", "自系統通知列停止網頁主機");
                        core.notifyDataChanged(AppCore.REV_SETTINGS);
                        stopSelf();
                    }
                });
            } else {
                core.stopWebServer();
                core.audit("NOTIFICATION", "LOCAL", "WEB_HOST_STOP", "自系統通知列停止網頁主機");
                core.notifyDataChanged(AppCore.REV_SETTINGS);
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (intent == null && !core.webHostDesired()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        stopped.set(false);
        startForeground(NOTIF_ID, buildNotification(core));
        acquireLocks();
        if (hostExec == null || hostExec.isShutdown()) {
            hostExec = Executors.newSingleThreadExecutor();
        }
        hostExec.execute(new Runnable() {
            @Override public void run() {
                if (stopped.get()) return;
                try {
                    if (ACTION_RESTART.equals(action)) {
                        unregisterNsd();
                        core.restartWebServer();
                    } else {
                        core.startWebServer();
                    }
                    if (stopped.get()) {
                        core.stopWebServer();
                        unregisterNsd();
                        releaseLocks();
                        core.notifyDataChanged(AppCore.REV_SETTINGS);
                        return;
                    }
                    registerNsd(core);
                    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                    if (nm != null) nm.notify(NOTIF_ID, buildNotification(core));
                    core.notifyDataChanged(AppCore.REV_SETTINGS);
                } catch (Exception e) {
                    core.setWebHostDesired(false);
                    core.setWebError(e.getMessage());
                    unregisterNsd();
                    releaseLocks();
                    core.notifyDataChanged(AppCore.REV_SETTINGS);
                    stopForeground(true);
                    stopSelf();
                }
            }
        });
        return START_STICKY;
    }

    @Override public void onDestroy() {
        stopped.set(true);
        if (hostExec != null) {
            try { hostExec.shutdownNow(); } catch (Exception ignored) {}
            hostExec = null;
        }
        unregisterNsd();
        releaseLocks();
        AppCore core = AppCore.get(this);
        core.stopWebServer();
        core.notifyDataChanged(AppCore.REV_SETTINGS);
        super.onDestroy();
    }

    private synchronized void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sitcon:WebHostWakeLock");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Exception e) {
            Log.w(TAG, "acquire wakeLock failed: " + e.getMessage());
        }
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "sitcon:WebHostWifiLock");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception e) {
            Log.w(TAG, "acquire wifiLock failed: " + e.getMessage());
        }
    }

    private synchronized void releaseLocks() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {}
        wifiLock = null;
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
        wakeLock = null;
    }

    private synchronized void registerNsd(AppCore core) {
        unregisterNsd();
        if (stopped.get()) return;
        try {
            NsdManager mgr = (NsdManager) getSystemService(NSD_SERVICE);
            if (mgr == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            String term = core.nb55TerminalName();
            String safeTerm = (term == null || term.trim().isEmpty()) ? "NB55" : term.trim().replaceAll("[^A-Za-z0-9._-]", "");
            if (safeTerm.isEmpty()) safeTerm = "NB55";
            if (safeTerm.length() > 36) safeTerm = safeTerm.substring(0, 36);
            info.setServiceName("SITCON-POS-" + safeTerm);
            info.setServiceType(NSD_SERVICE_TYPE);
            info.setPort(core.getWebPort());
            info.setAttribute("tls", (core.isWebTlsActive() || core.webTlsEnabled()) ? "1" : "0");
            info.setAttribute("ver", AppCore.APP_VERSION);
            NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                    Log.i(TAG, "mDNS registered: " + serviceInfo.getServiceName());
                }
                @Override public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    Log.w(TAG, "mDNS register failed: " + errorCode);
                }
                @Override public void onServiceUnregistered(NsdServiceInfo serviceInfo) {}
                @Override public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
            };
            nsdManager = mgr;
            nsdListener = listener;
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (Exception e) {
            Log.w(TAG, "registerNsd error: " + e.getMessage());
        }
    }

    private synchronized void unregisterNsd() {
        if (nsdManager != null && nsdListener != null) {
            try {
                nsdManager.unregisterService(nsdListener);
            } catch (Exception ignored) {}
        }
        nsdListener = null;
        nsdManager = null;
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
