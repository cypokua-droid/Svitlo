package my.svitlo.energy;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Фонові сповіщення по офіційних подіях обленерго (аварії, плани, ГПВ),
 * яких може не бути в графіку off.energy.mk.ua.
 */
final class OfficialMonitor {

    private static final String KEY_STATE = "official-state-v1";
    private static final String KEY_SEEN = "official-seen-v1";
    private static final String CHANNEL = "mk_energy_official";
    private static final int NOTIFY_ID = 1003;
    private static final int REQ_OPEN_APP = 4103;
    private static final long ALERT_LEAD_MS = 60L * 60L * 1000L;
    private static final long RECENT_MS = 30L * 60L * 1000L;

    private OfficialMonitor() {}

    /** Викликається NotifyWorker у всіх режимах фонових перевірок. */
    static void check(Context c) {
        if (!MainActivity.notificationsEnabled(c)) return;

        List<String> ids = new ArrayList<>();
        Map<String, String> labels = readAddresses(c, ids);
        if (ids.isEmpty()) return;

        JSONObject result = OfficialOutages.fetchSync(ids, "");
        long now = System.currentTimeMillis();
        JSONObject current = flatten(result, labels);
        if (current.length() == 0) return;

        SharedPreferences sp = c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        JSONObject seen = parseObject(sp.getString(KEY_SEEN, "{}"));
        List<String> alerts = new ArrayList<>();
        boolean hasAvariya = false;

        Iterator<String> it = current.keys();
        while (it.hasNext()) {
            String key = it.next();
            JSONObject ev = current.optJSONObject(key);
            if (ev == null) continue;
            long start = ev.optLong("start", 0);
            long finish = ev.optLong("finish", 0);
            if (finish < now - RECENT_MS || start > now + ALERT_LEAD_MS) continue;
            if (seen.has(key)) continue;

            alerts.add(formatEvent(ev, now));
            if ("AVARIYA".equals(ev.optString("type", ""))) hasAvariya = true;
            try { seen.put(key, start); } catch (Exception ignored) {}
        }

        pruneSeen(seen, now);
        sp.edit()
                .putString(KEY_STATE, current.toString())
                .putString(KEY_SEEN, seen.toString())
                .apply();

        if (!alerts.isEmpty()) show(c, alerts, hasAvariya);
    }

    /** Сторінка вже показала ці події — не дублюємо сповіщенням. */
    static void markSeen(Context c, String resultJson) {
        if (resultJson == null) return;
        try {
            JSONObject result = new JSONObject(resultJson);
            List<String> ids = new ArrayList<>();
            Map<String, String> labels = readAddresses(c, ids);
            JSONObject current = flatten(result, labels);
            SharedPreferences sp =
                    c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
            JSONObject seen = parseObject(sp.getString(KEY_SEEN, "{}"));
            long now = System.currentTimeMillis();

            Iterator<String> it = current.keys();
            while (it.hasNext()) {
                String key = it.next();
                JSONObject ev = current.optJSONObject(key);
                if (ev == null) continue;
                long start = ev.optLong("start", 0);
                long finish = ev.optLong("finish", 0);
                // Не позначаємо далекі майбутні події — про них ще треба нагадати.
                if (finish < now - RECENT_MS || start > now + ALERT_LEAD_MS) continue;
                seen.put(key, start);
            }
            pruneSeen(seen, now);
            sp.edit()
                    .putString(KEY_STATE, current.toString())
                    .putString(KEY_SEEN, seen.toString())
                    .apply();
        } catch (Throwable ignored) {}
    }

    private static Map<String, String> readAddresses(Context c, List<String> ids) {
        Map<String, String> labels = new HashMap<>();
        try {
            SharedPreferences sp =
                    c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString(MainActivity.KEY_OFFICIAL_ADDRESSES, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (a == null) continue;
                String id = a.optString("domId", "");
                if (id.isEmpty() || "undefined".equals(id) || "null".equals(id)) continue;
                if (!labels.containsKey(id)) {
                    labels.put(id, a.optString("label", id));
                    ids.add(id);
                }
            }
        } catch (Throwable ignored) {}
        return labels;
    }

    private static JSONObject flatten(JSONObject result, Map<String, String> labels) {
        JSONObject current = new JSONObject();
        if (result == null) return current;
        JSONObject data = result.optJSONObject("data");
        if (data == null) return current;

        Iterator<String> houses = data.keys();
        while (houses.hasNext()) {
            String houseId = houses.next();
            JSONArray rows = data.optJSONArray(houseId);
            if (rows == null) continue;
            String label = labels.containsKey(houseId) ? labels.get(houseId) : houseId;

            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r == null) continue;
                String eventId = String.valueOf(r.opt("id"));
                if (eventId.isEmpty() || "null".equals(eventId)) {
                    eventId = r.optString("type", "")
                            + "|" + r.optString("start", "")
                            + "|" + r.optString("finish", "");
                }
                JSONObject ev = new JSONObject();
                try {
                    ev.put("type", r.optString("type", ""));
                    ev.put("start", OfficialOutages.parseTime(r.optString("start", "")));
                    ev.put("finish", OfficialOutages.parseTime(r.optString("finish", "")));
                    ev.put("reason", r.optString("reason", ""));
                    ev.put("label", label);
                    current.put(houseId + ":" + eventId, ev);
                } catch (Exception ignored) {}
            }
        }
        return current;
    }

    private static String formatEvent(JSONObject ev, long now) {
        String label = ev.optString("label", "");
        String type = typeName(ev.optString("type", ""));
        long start = ev.optLong("start", 0);
        long finish = ev.optLong("finish", 0);
        String reason = ev.optString("reason", "");

        TimeZone kyiv = TimeZone.getTimeZone("Europe/Kyiv");
        SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.US);
        hm.setTimeZone(kyiv);
        SimpleDateFormat dd = new SimpleDateFormat("dd.MM", Locale.US);
        dd.setTimeZone(kyiv);

        String date = "";
        try {
            SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            day.setTimeZone(kyiv);
            if (!day.format(new Date(start)).equals(day.format(new Date(now)))) {
                date = dd.format(new Date(start)) + " ";
            }
        } catch (Exception ignored) {}

        String text = label + ": " + type + " " + date + hm.format(new Date(start))
                + "–" + hm.format(new Date(finish));
        if (!reason.isEmpty()) text += " · " + reason;
        return text;
    }

    private static String typeName(String type) {
        if ("AVARIYA".equals(type)) return "аварія";
        if ("PLAN".equals(type)) return "планове відключення";
        if ("GAO".equals(type)) return "ГПВ";
        return type.isEmpty() ? "відключення" : type;
    }

    private static JSONObject parseObject(String raw) {
        try { return new JSONObject(raw); }
        catch (Exception e) { return new JSONObject(); }
    }

    /** Чистимо список уже показаних подій старших за 2 доби. */
    private static void pruneSeen(JSONObject seen, long now) {
        long cutoff = now - 48L * 60L * 60L * 1000L;
        Iterator<String> it = seen.keys();
        while (it.hasNext()) {
            String key = it.next();
            long start = seen.optLong(key, 0);
            if (start > 0 && start < cutoff) it.remove();
        }
    }

    private static void show(Context c, List<String> alerts, boolean hasAvariya) {
        NotificationManager nm =
                (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "Офіційні відключення", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Аварії та плани з сайту обленерго для збережених адрес");
            nm.createNotificationChannel(ch);
        }

        StringBuilder msg = new StringBuilder();
        int limit = Math.min(5, alerts.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) msg.append('\n');
            msg.append(alerts.get(i));
        }
        if (alerts.size() > limit) msg.append("\nі ще ").append(alerts.size() - limit);

        Intent intent = new Intent(c, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(c, REQ_OPEN_APP, intent, flags);

        NotificationCompat.Builder b = new NotificationCompat.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setContentTitle(hasAvariya ? "Офіційно: аварія" : "Офіційно: відключення")
                .setContentText(alerts.get(0))
                .setStyle(new NotificationCompat.BigTextStyle().bigText(msg.toString()))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH);
        nm.notify(NOTIFY_ID, b.build());
    }
}
