package my.svitlo.energy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Якір процесу у foreground-режимі.
 *
 * Постійне сповіщення утримує процес, а власний таймер перевіряє графік
 * за обраним у меню інтервалом (WorkManager у Doze може запізнитися).
 * Wakelock беремо лише з вимкненим екраном і увімкненими сповіщеннями.
 */
public class KeepAliveService extends Service {

    // Новий ID: старий канал міг бути створений з IMPORTANCE_LOW і не оновлюється.
    private static final String CHANNEL = "mk_energy_anchor_v2";
    private static final int NOTIFICATION_ID = 1002;
    static final String ACTION_STOP = "my.svitlo.energy.STOP_KEEPALIVE";
    static final String ACTION_EXIT = "my.svitlo.energy.EXIT_APP";
    private static final int REQ_OPEN_APP = 4102;
    private static final int REQ_MENU_APP = 4106;
    private static final int REQ_EXIT_APP = 4104;
    private static final long CHECK_MS = 15L * 60L * 1000L;
    /** Нагадування за 30 хв не має залежати від обраного інтервалу 30 с … 60 хв. */
    private static final long HEADSUP_POLL_MS = 2L * 60L * 1000L;
    private static final long WAKELOCK_TIMEOUT_MS = 10L * 60L * 1000L;
    private static final long WAKELOCK_RENEW_MS = 9L * 60L * 1000L;
    /** Вендорські прошивки іноді змивають іконку — відновлюємо її раз на хвилину. */
    private static final long REPUBLISH_MS = 60L * 1000L;

    /** Інтервал перевірок беремо з меню: 30 с … 60 хв. */
    private long checkIntervalMs() {
        try {
            SharedPreferences sp = getSharedPreferences(
                    MainActivity.PREFS, Context.MODE_PRIVATE);
            long sec = sp.getInt(MainActivity.KEY_MENU_INTERVAL, 60);
            if (sec < 30) sec = 30;
            if (sec > 3600) sec = 3600;
            return sec * 1000L;
        } catch (Throwable ignored) { return CHECK_MS; }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean screenReceiverRegistered;
    private volatile boolean running;

    private final Runnable checkRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            try {
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        try { NotifyWorker.performCheck(getApplicationContext()); }
                        catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}
            handler.postDelayed(this, checkIntervalMs());
        }
    };

    /** Часте опитування лише коли увімкнене нагадування за 30 хв. */
    private final Runnable headsupRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            try {
                SharedPreferences sp = getSharedPreferences(
                        MainActivity.PREFS, Context.MODE_PRIVATE);
                if (sp.getBoolean(MainActivity.KEY_HEADSUP, false) &&
                        MainActivity.notificationsEnabled(getApplicationContext())) {
                    executor.execute(new Runnable() {
                        @Override
                        public void run() {
                            try { NotifyWorker.checkHeadsUp(getApplicationContext()); }
                            catch (Throwable ignored) {}
                        }
                    });
                }
            } catch (Throwable ignored) {}
            handler.postDelayed(this, HEADSUP_POLL_MS);
        }
    };

    private final Runnable renewWakeLock = new Runnable() {
        @Override
        public void run() {
            updateWakeLock();
        }
    };

    /** Тримаємо значок у шторці навіть якщо система його прибрала. */
    private final Runnable republishRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            try {
                NotificationManager nm =
                        (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification());
            } catch (Throwable ignored) {}
            handler.postDelayed(this, REPUBLISH_MS);
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateWakeLock();
        }
    };

    public static void start(Context c) {
        try {
            Intent i = new Intent(c, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception e) {
            Log.e("Svitlo", "KeepAlive.start failed", e);
        }
    }

    public static void stop(Context c) {
        try {
            Intent i = new Intent(c, KeepAliveService.class).setAction(ACTION_STOP);
            c.stopService(i);
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIFICATION_ID);
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_EXIT.equals(action)) {
            MainActivity.exitApp(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (MainActivity.shouldSkipBackground(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        // Контракт startForegroundService(): одразу викликаємо startForeground.
        try {
            publishForeground();
            Log.i("Svitlo", "KeepAlive foreground published");
        } catch (Exception e) {
            Log.e("Svitlo", "KeepAlive startForeground failed", e);
            stopSelf();
            return START_NOT_STICKY;
        }

        registerScreenReceiver();
        running = true;
        handler.removeCallbacks(checkRunnable);
        handler.postDelayed(checkRunnable, 5000L);
        handler.removeCallbacks(headsupRunnable);
        handler.postDelayed(headsupRunnable, 10000L);
        handler.removeCallbacks(republishRunnable);
        handler.postDelayed(republishRunnable, REPUBLISH_MS);
        updateWakeLock();
        return START_STICKY;
    }

    private void updateWakeLock() {
        if (isScreenOff() && MainActivity.notificationsEnabled(this) && !MainActivity.isSilentMode(this)) {
            acquireWakeLock();
        } else {
            releaseWakeLock();
        }
    }

    private boolean isScreenOff() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && !pm.isInteractive();
        } catch (Exception e) {
            return false;
        }
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            boolean wasHeld = wakeLock != null && wakeLock.isHeld();
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Svitlo::schedule");
                wakeLock.setReferenceCounted(false);
            } else if (wasHeld) {
                wakeLock.release();
            }
            wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            acquireWifiLock();
            handler.removeCallbacks(renewWakeLock);
            handler.postDelayed(renewWakeLock, WAKELOCK_RENEW_MS);
        } catch (Exception e) {
            wakeLock = null;
            handler.removeCallbacks(renewWakeLock);
        }
    }

    private void releaseWakeLock() {
        releaseWifiLock();
        handler.removeCallbacks(renewWakeLock);
        if (wakeLock == null) return;
        try { if (wakeLock.isHeld()) wakeLock.release(); }
        catch (Exception ignored) {}
        wakeLock = null;
    }

    /** Wi-Fi не має засинати разом з екраном — запити до API мають проходити вчасно. */
    @SuppressWarnings("deprecation")
    private void acquireWifiLock() {
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                wifiLock = wm.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Svitlo::wifi");
                wifiLock.setReferenceCounted(false);
            }
            if (!wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception e) {
            wifiLock = null;
        }
    }

    private void releaseWifiLock() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); }
        catch (Exception ignored) {}
        wifiLock = null;
    }

    /** Щохвилинний «тік» системи, поки екран увімкнений, — віджет іде рівно. */
    private final BroadcastReceiver widgetTick = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            try { ScheduleWidget.updateAll(context); } catch (Throwable ignored) {}
        }
    };
    private boolean widgetTickRegistered;

    private void registerScreenReceiver() {
        if (!widgetTickRegistered) {
            try {
                IntentFilter t = new IntentFilter();
                t.addAction(Intent.ACTION_TIME_TICK);
                t.addAction(Intent.ACTION_SCREEN_ON);
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(widgetTick, t, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiver(widgetTick, t);
                }
                widgetTickRegistered = true;
            } catch (Exception ignored) {}
        }
        if (screenReceiverRegistered) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenReceiver, f);
            }
            screenReceiverRegistered = true;
        } catch (Exception ignored) {}
    }

    private void unregisterScreenReceiver() {
        if (widgetTickRegistered) {
            widgetTickRegistered = false;
            try { unregisterReceiver(widgetTick); } catch (Exception ignored) {}
        }
        if (!screenReceiverRegistered) return;
        screenReceiverRegistered = false;
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // У режимі «Без бару» не відновлюємо foreground-сповіщення.
        if (!MainActivity.shouldSkipBackground(this) &&
                MainActivity.notificationsEnabled(this) && !MainActivity.isSilentMode(this)) {
            try { publishForeground(); }
            catch (Exception ignored) {}
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacks(checkRunnable);
        handler.removeCallbacks(headsupRunnable);
        handler.removeCallbacks(republishRunnable);
        releaseWakeLock();
        unregisterScreenReceiver();
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Exception ignored) {}
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIFICATION_ID);
        } catch (Exception ignored) {}
        try { executor.shutdownNow(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    /** Однаковий виклик для старту і для відновлення після смахування з «недавніх». */
    private void publishForeground() {
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (Exception e) {
            // Як у Комори: якщо типова версія відхилена — пробуємо звичайну.
            Log.e("Svitlo", "startForeground(type) failed: " + e.getMessage());
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "Робота у фоні", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Постійний значок: поки він є, перевірка графіка жива");
            ch.setShowBadge(false);
            ch.enableVibration(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }

        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, REQ_OPEN_APP, open, flags);

        // Кнопка «Меню» у шторці — замість плаваючої кнопки на сторінці.
        Intent menu = new Intent(this, MainActivity.class);
        menu.setAction(MainActivity.ACTION_SHOW_MENU);
        menu.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent menuPi = PendingIntent.getActivity(this, REQ_MENU_APP, menu, flags);

        Intent exitIntent = new Intent(this, KeepAliveService.class).setAction(ACTION_EXIT);
        PendingIntent exitPi = PendingIntent.getService(this, REQ_EXIT_APP, exitIntent, flags);

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_notify)
                .setContentTitle("Світло МК")
                .setContentText("Робота в фоні · Меню / Завершення")
                .setOngoing(true)
                .setAutoCancel(false)
                .setLocalOnly(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .addAction(R.drawable.ic_more_vert, "Меню", menuPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Завершення", exitPi)
                .setShowWhen(false);
        b.setDefaults(0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
