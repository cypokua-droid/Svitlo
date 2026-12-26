package my.svitlo.energy;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Перевірка без permanent-сповіщення: режим «Без бару».
 * Точний будильник, якщо дозволено, інакше setAndAllowWhileIdle.
 */
public final class CheckAlarmReceiver extends BroadcastReceiver {

    public static final String ACTION_CHECK = "my.svitlo.energy.CHECK_SCHEDULE";
    private static final long INTERVAL_MS = 15L * 60L * 1000L;
    private static final int REQUEST_CODE = 3001;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_CHECK.equals(intent.getAction())) return;
        final Context app = context.getApplicationContext();
        if (MainActivity.shouldSkipBackground(app)) return;
        if (!MainActivity.notificationsEnabled(app) || !MainActivity.isSilentMode(app)) return;

        final PendingResult pending = goAsync();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.execute(() -> {
            PowerManager.WakeLock lock = null;
            try {
                PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Svitlo::alarm");
                    lock.setReferenceCounted(false);
                    lock.acquire(60L * 1000L);
                }
                NotifyWorker.performCheck(app);
            } catch (Throwable ignored) {
            } finally {
                if (lock != null && lock.isHeld()) lock.release();
                schedule(app);
                pending.finish();
                executor.shutdown();
            }
        });
    }

    /** Плануємо наступну перевірку через 15 хвилин. */
    public static void schedule(Context c) {
        if (MainActivity.shouldSkipBackground(c)) { cancel(c); return; }
        if (!MainActivity.notificationsEnabled(c) || !MainActivity.isSilentMode(c)) {
            cancel(c);
            return;
        }
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(c, CheckAlarmReceiver.class).setAction(ACTION_CHECK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(c, REQUEST_CODE, i, flags);
            long at = System.currentTimeMillis() + INTERVAL_MS;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Throwable ignored) {}
    }

    public static void cancel(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(c, CheckAlarmReceiver.class).setAction(ACTION_CHECK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            am.cancel(PendingIntent.getBroadcast(c, REQUEST_CODE, i, flags));
        } catch (Throwable ignored) {}
    }
}
