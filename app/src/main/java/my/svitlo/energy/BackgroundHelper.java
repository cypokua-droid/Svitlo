package my.svitlo.energy;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Діалоги «Фон і батарея» та підказки щодо дозволу батареї. */
public final class BackgroundHelper {

    private BackgroundHelper() {}

    public static boolean isIgnoring(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
    }

    public static boolean areNotificationsEnabled(Context c) {
        try {
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm == null || nm.areNotificationsEnabled();
        } catch (Exception e) {
            return true;
        }
    }

    public static boolean isMiui() {
        String s = (Build.BRAND + " " + Build.MANUFACTURER + " " + Build.DISPLAY)
                .toLowerCase(Locale.US);
        return s.contains("xiaomi") || s.contains("redmi") || s.contains("poco")
                || s.contains("miui") || s.contains("hyperos");
    }

    public static void showDialog(final Activity a) {
        boolean batteryOk = isIgnoring(a);
        boolean notifyOk = areNotificationsEnabled(a);
        boolean miui = isMiui();
        boolean silent = MainActivity.isSilentMode(a);

        String alarmStatus = MainActivity.notificationsEnabled(a)
                ? "не потрібні (режим «Сповіщати»)"
                : "не використовуються (режим «Без сповіщень»)";
        SharedPreferences sp = a.getSharedPreferences(
                MainActivity.PREFS, Context.MODE_PRIVATE);
        int interval = sp.getInt(MainActivity.KEY_MENU_INTERVAL, 60);

        String status = "Батарея: " + (batteryOk ? "без обмежень" : "НЕ без обмежень — прошивка може призупинити додаток") + "\n"
                + "Автозапуск: " + (miui ? "MIUI/HyperOS — перевірте вручну" : "не потрібен") + "\n"
                + "Сповіщення: " + (notifyOk ? "увімкнені" : "ВИМКНЕНІ — сповіщення не прийдуть") + "\n"
                + "Інтервал перевірок: " + interval + " с\n"
                + "Точні будильники: " + alarmStatus + "\n\n"
                + "Для точного часу перевірок дозвольте роботу без обмежень батареї "
                + "і (на MIUI/HyperOS) автозапуск.\n"
                + (silent
                    ? "Режим «Без сповіщень»: додаток мовчить, фонова перевірка вимкнена. Зміни видно, тільки відкривши застосунок."
                    : "Режим «Сповіщати»: постійне сповіщення втримує процес, перевірки — за обраним інтервалом.")
                + " Механізм працює локально, без надсилання даних на сторонні сервери.";

        final List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        labels.add("Батарея…");
        actions.add(() -> openBatterySettings(a));
        if (miui) {
            labels.add("Автозапуск…");
            actions.add(() -> openAutoStartSettings(a));
        }
        labels.add("Сповіщення…");
        actions.add(() -> openNotificationSettings(a));

        new AlertDialog.Builder(a)
                .setTitle("Фон і сповіщення")
                .setMessage(status)
                .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setNegativeButton("Закрити", null)
                .show();
    }

    /** Одноразова підказка: якщо батарея обмежує додаток — ведемо користувача до налаштувань. */
    public static void maybeAskBattery(final Activity a) {
        if (isIgnoring(a)) return;
        SharedPreferences p = a.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        if (p.getBoolean("battery_prompt_v1", false)) return;
        p.edit().putBoolean("battery_prompt_v1", true).apply();

        boolean silent = MainActivity.isSilentMode(a);
        String message = "Щоб сповіщення про відключення приходили вчасно, дозвольте Svitlo "
                + "працювати без обмежень батареї.\n\n"
                + "1. Натисніть «Відкрити налаштування» й виберіть «Без обмежень» "
                + "(на деяких пристроях — «Дозволити»).\n"
                + (isMiui()
                    ? "2. На MIUI/HyperOS додатково відкрийте «Автозапуск…» і увімкніть Svitlo.\n"
                    : "2. Перевірте, що сповіщення для Svitlo увімкнені.\n")
                + (silent
                    ? "3. Зараз режим «Без сповіщень» — фонова перевірка вимкнена.\n"
                    : "3. Не видаляйте додаток зі списку останніх — постійне сповіщення "
                      + "допомагає утримувати перевірки вчасно.\n")
                + "\nЯкщо зараз незручно, пізніше відкрийте «Фон і батарея» у меню додатку.";

        new AlertDialog.Builder(a)
                .setTitle("Дозвіл для фонової роботи")
                .setMessage(message)
                .setPositiveButton("Відкрити налаштування", (d, which) -> openBatterySettings(a))
                .setNeutralButton("Докладніше", (d, which) -> showDialog(a))
                .setNegativeButton("Пізніше", null)
                .show();
    }

    private static void openBatterySettings(Activity a) {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Exception ignored) {
            try {
                a.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored2) {
                openAppDetails(a);
            }
        }
    }

    private static void openExactAlarmSettings(Activity a) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Exception ignored) {
            openAppDetails(a);
        }
    }

    private static void openNotificationSettings(Activity a) {
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, a.getPackageName());
            a.startActivity(i);
        } catch (Exception ignored) {
            openAppDetails(a);
        }
    }

    private static void openAutoStartSettings(Activity a) {
        String[][] components = {
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartDetailManagementActivity"},
                {"com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"},
        };
        for (String[] c : components) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(c[0], c[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                a.startActivity(i);
                return;
            } catch (Exception ignored) {}
        }
        openAppDetails(a);
    }

    private static void openAppDetails(Activity a) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Exception ignored) {}
    }
}
