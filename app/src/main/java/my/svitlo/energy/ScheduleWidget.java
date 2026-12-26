package my.svitlo.energy;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** Прозорий віджет: кільце та відлік до наступної зміни для обраної черги. */
public class ScheduleWidget extends AppWidgetProvider {

    static final String KEY_WIDGET_QUEUE = "widget_queue";
    static final String KEY_WIDGET_QUEUE_NAME = "widget_queue_name";
    private static final String ACTION_TICK = "my.svitlo.energy.WIDGET_TICK";
    /** Ті самі назви, що й у NotifyWorker. */
    private static final String GRID_PREFS = "mk_energy";
    private static final String GRID_KEY = "grid-v1";

    private static final String KEY_FETCH_AT = "widget_fetch_at";
    private static final long STALE_MS = 30L * 60L * 1000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (ACTION_TICK.equals(intent.getAction())) {
            updateAll(context);
            refreshIfStale(context);
        }
    }

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        updateAll(context);
        refreshIfStale(context);
    }

    @Override
    public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager,
                                          int id, Bundle options) {
        updateAll(context);
    }

    @Override
    public void onDisabled(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(tick(context));
    }

    /*
     * Без WorkManager: кожне його завдання вмикає/вимикає службовий приймач,
     * система знову кличе onUpdate — віджет оновлював би себе по колу й блимав.
     */
    private void refreshIfStale(Context context) {
        SharedPreferences sp = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (now - sp.getLong(KEY_FETCH_AT, 0L) < STALE_MS) return;
        sp.edit().putLong(KEY_FETCH_AT, now).apply();
        final PendingResult pending = goAsync();
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try { NotifyWorker.performCheck(app); }
            catch (Throwable ignored) {}
            finally { if (pending != null) pending.finish(); }
        }).start();
    }

    /** Перший вибір черги: графіка у фоні ще може не бути. */
    static void fetchIfMissing(Context context) {
        final Context app = context.getApplicationContext();
        if (app.getSharedPreferences(GRID_PREFS, Context.MODE_PRIVATE).contains(GRID_KEY)) return;
        new Thread(() -> {
            try { NotifyWorker.performCheck(app); } catch (Throwable ignored) {}
        }).start();
    }

    static void updateAll(Context c) {
        AppWidgetManager manager = AppWidgetManager.getInstance(c);
        int[] ids = manager.getAppWidgetIds(new ComponentName(c, ScheduleWidget.class));
        if (ids == null || ids.length == 0) return;

        SharedPreferences sp = c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        String queue = sp.getString(KEY_WIDGET_QUEUE, "");
        String name = sp.getString(KEY_WIDGET_QUEUE_NAME, "");

        long now = System.currentTimeMillis();
        long nextMinute = now - now % 60000L + 60000L + 200L;
        Period p = queue.isEmpty() ? null : period(c, queue, now);

        String time = "—";
        String label;
        float left = 0f;
        if (p == null) {
            label = queue.isEmpty() ? "Оберіть чергу" : name + " · немає графіка";
        } else {
            label = name + " · " + p.label;
            if (!p.open) {
                long remain = Math.max(0L, p.end - now);
                long minutes = (remain + 59999L) / 60000L;
                time = String.format(Locale.US, "%d:%02d", minutes / 60, minutes % 60);
                left = Math.min(1f, remain / (float) Math.max(1L, p.end - p.start));
            }
        }

        // Усе малюється однією картинкою, тому віджет плавно тягнеться в обидва боки.
        RemoteViews views = new RemoteViews(c.getPackageName(), R.layout.widget_schedule);
        views.setImageViewBitmap(R.id.widgetRing,
                draw(left, time, label, p == null ? 0xFFFFFFFF : p.color));
        views.setContentDescription(R.id.widgetRing, label + " " + time);
        views.setOnClickPendingIntent(R.id.widgetRoot, PendingIntent.getActivity(c, 4201,
                new Intent(c, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        manager.updateAppWidget(ids, views);
        schedule(c, nextMinute);
    }

    private static class Period {
        long start;
        long end;
        boolean open;
        String label;
        int color;
    }

    private static int kind(Object type) {
        if (type == null || type == JSONObject.NULL || "ENABLE".equals(type)) return 0;
        return "OFF".equals(type) || "SURE_OFF".equals(type) ? 1 : 2;
    }

    /** Поточний відрізок одного «кольору», з продовженням на наступну добу. */
    private static Period period(Context c, String queue, long now) {
        try {
            String raw = c.getSharedPreferences(GRID_PREFS, Context.MODE_PRIVATE)
                    .getString(GRID_KEY, null);
            if (raw == null) return null;
            JSONObject grid = new JSONObject(raw);

            TimeZone kyiv = TimeZone.getTimeZone("Europe/Kiev");
            SimpleDateFormat f = new SimpleDateFormat("dd.MM.yyyy", Locale.US);
            f.setTimeZone(kyiv);
            Calendar cal = Calendar.getInstance(kyiv, Locale.US);
            cal.setTimeInMillis(now);
            int slot = cal.get(Calendar.HOUR_OF_DAY) * 2 + cal.get(Calendar.MINUTE) / 30;
            cal.set(Calendar.HOUR_OF_DAY, 0);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            long midnight = cal.getTimeInMillis();

            List<Object> all = new ArrayList<>();
            for (int day = 0; day < 2; day++) {
                JSONObject byQueue = grid.optJSONObject(f.format(cal.getTime()));
                JSONArray arr = byQueue == null ? null : byQueue.optJSONArray(queue);
                if (arr == null) break;
                for (int i = 0; i < arr.length(); i++) all.add(arr.opt(i));
                cal.add(Calendar.DAY_OF_MONTH, 1);
            }
            if (slot >= all.size()) return null;

            int k = kind(all.get(slot));
            int from = slot;
            int to = slot;
            while (from > 0 && kind(all.get(from - 1)) == k) from--;
            while (to + 1 < all.size() && kind(all.get(to + 1)) == k) to++;

            Period p = new Period();
            p.start = midnight + from * 30L * 60000L;
            p.end = midnight + (to + 1) * 30L * 60000L;
            p.open = to == all.size() - 1;
            p.label = k == 0 ? "є світло" : (k == 1 ? "без світла" : "можливе відкл.");
            p.color = k == 0 ? 0xFF5EE0AE : (k == 1 ? 0xFFFF8A8E : 0xFFFFC53D);
            return p;
        } catch (Exception e) {
            return null;
        }
    }

    /** Кільце, відлік і підпис на прозорому тлі. */
    private static Bitmap draw(float left, String time, String label, int color) {
        int size = 360;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        RectF oval = new RectF(28, 28, size - 28, size - 28);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(22f);
        paint.setColor(0x40FFFFFF);
        canvas.drawOval(oval, paint);

        if (left > 0f) {
            paint.setColor(0xFFFFC53D);
            Paint glow = new Paint(paint);
            glow.setAlpha(150);
            glow.setMaskFilter(new BlurMaskFilter(16f, BlurMaskFilter.Blur.NORMAL));
            canvas.drawArc(oval, -90f, 360f * left, false, glow);
            canvas.drawArc(oval, -90f, 360f * left, false, paint);
        }

        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        text.setShadowLayer(8f, 0f, 2f, 0xCC000000);
        text.setColor(0xFFFFFFFF);
        fit(text, time, 92f, 260f);
        canvas.drawText(time, size / 2f, 188f, text);
        text.setColor(color);
        fit(text, label, 36f, 264f);
        canvas.drawText(label, size / 2f, 246f, text);
        return bmp;
    }

    private static void fit(Paint paint, String value, float size, float maxWidth) {
        paint.setTextSize(size);
        float width = paint.measureText(value);
        if (width > maxWidth) paint.setTextSize(size * maxWidth / width);
    }

    private static PendingIntent tick(Context c) {
        return PendingIntent.getBroadcast(c, 4202,
                new Intent(c, ScheduleWidget.class).setAction(ACTION_TICK),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** RTC без пробудження: поки екран спить, батарея не витрачається. */
    private static void schedule(Context c, long at) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExact(AlarmManager.RTC, at, tick(c));
            } else {
                am.set(AlarmManager.RTC, at, tick(c));
            }
        } catch (SecurityException e) {
            am.set(AlarmManager.RTC, at, tick(c));
        }
    }
}
