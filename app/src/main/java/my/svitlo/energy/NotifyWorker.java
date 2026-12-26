package my.svitlo.energy;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

public class NotifyWorker extends Worker {

    private static final String API = "https://off.energy.mk.ua";
    private static final String PREFS = "mk_energy";
    private static final String KEY_STATE = "grid-v1";
    private static final String KEY_HEADSUP_SEEN = "headsup_seen_v1";
    private static final long HEADSUP_LEAD_MS = 30L * 60L * 1000L;
    private static final int HEADSUP_NOTIFY_ID = 1003;
    private static final String CHANNEL = "mk_energy_changes";
    private static final int NOTIFY_ID = 1001;

    /** Сітка слотів міняється рідко — кешуємо її на 6 годин. */
    private static String tsCacheRaw;
    private static long tsCacheAt;
    private static String qCacheRaw;
    private static long qCacheAt;
    private static final int REQ_OPEN_APP = 4101;

    public NotifyWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        return performCheck(getApplicationContext()) ? Result.success() : Result.retry();
    }

    /** Викликається WorkManager, KeepAliveService та CheckAlarmReceiver — логіка єдина. */
    public static boolean performCheck(Context c) {
        if (MainActivity.shouldSkipBackground(c)) return true;
        boolean ok = false;
        try {
            long t = System.currentTimeMillis();
            String schedRaw = httpGet(API + "/api/v2/schedule/active?_=" + t);
            String tsRaw = httpGet(API + "/api/schedule/time-series?_=" + (t + 1));
            String qRaw = httpGet(API + "/api/outage-queue/by-type/3?_=" + (t + 2));

            JSONArray schedules = new JSONArray(schedRaw);
            JSONArray ts = new JSONArray(tsRaw);
            JSONArray queues = new JSONArray(qRaw);
            if (ts.length() == 0) throw new Exception("Empty time-series");

            JSONObject next = buildState(schedules, ts, queues);

            SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String prevRaw = sp.getString(KEY_STATE, null);

            if (prevRaw == null) {
                sp.edit().putString(KEY_STATE, next.toString()).apply();
                ok = true;
            } else {
                JSONObject prev = new JSONObject(prevRaw);
                Map<String, String> qNames = queueNames(queues);
                List<String> events = diff(prev, next, ts, qNames, selectedQueues(c));

                boolean enabled = MainActivity.notificationsEnabled(c);
                if (enabled && !events.isEmpty()) {
                    StringBuilder msg = new StringBuilder();
                    int limit = Math.min(10, events.size());
                    for (int i = 0; i < limit; i++) {
                        if (i > 0) msg.append('\n');
                        msg.append(events.get(i));
                    }
                    if (events.size() > limit) {
                        msg.append("\nі ще ").append(events.size() - limit);
                    }
                    showNotification(c, "Графік відключень: зміни", msg.toString());
                }

                sp.edit().putString(KEY_STATE, next.toString()).apply();
                ok = true;
            }
        } catch (Exception e) {
            ok = false;
        }

        // Офіційні події перевіряємо навіть якщо basic-графік тимчасово недоступний.
        try { ScheduleWidget.updateAll(c); } catch (Throwable ignored) {}
        try { OfficialMonitor.check(c); } catch (Throwable ignored) {}
        // Нагадування за 30 хв — окремий тумблер, але спільний мастер-вимикач сповіщень.
        try { checkHeadsUp(c); } catch (Throwable ignored) {}
        return ok;
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "mk-energy-apk/1.0");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    /** Лише черги збережених адрес — про інші сповіщення не потрібні. */
    private static Set<String> selectedQueues(Context c) {
        Set<String> set = new LinkedHashSet<>();
        try {
            String raw = c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                    .getString(MainActivity.KEY_SELECTED_QUEUES, "[]");
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                String q = String.valueOf(arr.opt(i));
                if (!q.isEmpty() && !"null".equals(q)) set.add(q);
            }
        } catch (Exception ignored) {}
        return set;
    }

    private static Map<String, String> queueNames(JSONArray queues) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < queues.length(); i++) {
            JSONObject q = queues.optJSONObject(i);
            if (q == null) continue;
            map.put(String.valueOf(q.optInt("id")), String.valueOf(q.optString("name")));
        }
        return map;
    }

    /** Дата в київському поясі, як на сторінці. */
    private static String kyivDate(String iso) {
        try {
            String s = iso;
            int dot = s.indexOf('.');
            if (dot > 0) {
                int z = s.indexOf('Z', dot);
                s = s.substring(0, dot + 4) + (z >= 0 ? "Z" : "");
            }
            SimpleDateFormat in = new SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
            in.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = in.parse(s);

            SimpleDateFormat out = new SimpleDateFormat("dd.MM.yyyy", Locale.US);
            out.setTimeZone(TimeZone.getTimeZone("Europe/Kyiv"));
            return out.format(d);
        } catch (Exception e) {
            return iso != null && iso.length() >= 10 ? iso.substring(0, 10) : String.valueOf(iso);
        }
    }

    private static JSONObject buildState(JSONArray schedules, JSONArray ts, JSONArray queues)
            throws Exception {
        Map<String, Integer> tsIndex = new HashMap<>();
        for (int i = 0; i < ts.length(); i++) {
            JSONObject slot = ts.optJSONObject(i);
            if (slot != null) tsIndex.put(String.valueOf(slot.optInt("id")), i);
        }

        LinkedHashSet<String> dates = new LinkedHashSet<>();
        for (int i = 0; i < schedules.length(); i++) {
            JSONObject item = schedules.optJSONObject(i);
            if (item != null && !item.isNull("from")) dates.add(kyivDate(item.optString("from")));
        }

        JSONObject state = new JSONObject();
        for (String date : dates) {
            JSONObject byQueue = new JSONObject();
            for (int q = 0; q < queues.length(); q++) {
                JSONObject queue = queues.optJSONObject(q);
                if (queue == null) continue;
                JSONArray arr = new JSONArray();
                // null = слот ще не заданий рядком графика (не явний ENABLE).
                for (int s = 0; s < ts.length(); s++) arr.put(JSONObject.NULL);
                byQueue.put(String.valueOf(queue.optInt("id")), arr);
            }
            state.put(date, byQueue);
        }

        for (int i = 0; i < schedules.length(); i++) {
            JSONObject item = schedules.optJSONObject(i);
            if (item == null) continue;
            String date = kyivDate(item.optString("from"));
            JSONObject byQueue = state.optJSONObject(date);
            if (byQueue == null) continue;

            JSONArray series = item.optJSONArray("series");
            if (series == null) continue;
            for (int r = 0; r < series.length(); r++) {
                JSONObject row = series.optJSONObject(r);
                if (row == null) continue;
                String qid = String.valueOf(row.optInt("outage_queue_id"));
                Integer slot = tsIndex.get(String.valueOf(row.optInt("time_series_id")));
                JSONArray arr = byQueue.optJSONArray(qid);
                if (slot == null || arr == null) continue;
                String type = row.optString("type", "ENABLE");
                Object cur = arr.opt(slot);
                boolean empty = cur == null || cur == JSONObject.NULL;
                // Як і на офсайті: SURE_OFF не перезаписується, а POSSIBLE_OUTAGE
                // не замінює вже визначений статус (наприклад, OFF чи PROBABLY_OFF).
                if (empty || (!"SURE_OFF".equals(String.valueOf(cur)) && !"POSSIBLE_OUTAGE".equals(type))) {
                    arr.put(slot, type);
                }
            }
        }
        return state;
    }

    private static List<String> diff(JSONObject prev, JSONObject next, JSONArray ts,
                                     Map<String, String> qNames, Set<String> selected) {
        List<String> events = new ArrayList<>();
        if (selected == null || selected.isEmpty()) return events;
        Iterator<String> dateIt = next.keys();

        while (dateIt.hasNext()) {
            String date = dateIt.next();
            JSONObject nextQ = next.optJSONObject(date);
            JSONObject prevQ = prev.optJSONObject(date);
            if (nextQ == null) continue;

            if (prevQ == null) {
                boolean hasData = false;
                Iterator<String> qit = nextQ.keys();
                while (qit.hasNext() && !hasData) {
                    String qid = qit.next();
                    if (!selected.contains(qid)) continue;
                    JSONArray arr = nextQ.optJSONArray(qid);
                    if (arr == null) continue;
                    for (int i = 0; i < arr.length(); i++) {
                        if (!"ENABLE".equals(arr.optString(i))) { hasData = true; break; }
                    }
                }
                if (hasData) events.add(date + " — Новий графік опубліковано");
                continue;
            }

            Iterator<String> qIt = nextQ.keys();
            while (qIt.hasNext()) {
                String qid = qIt.next();
                if (!selected.contains(qid)) continue;
                JSONArray arr = nextQ.optJSONArray(qid);
                JSONArray old = prevQ.optJSONArray(qid);
                if (arr == null) continue;

                for (int i = 0; i < arr.length(); i++) {
                    String from = old != null && i < old.length()
                            ? old.optString(i, "ENABLE") : "ENABLE";
                    String to = arr.optString(i, "ENABLE");
                    if (from.equals(to)) continue;

                    int j = i;
                    while (j + 1 < arr.length()) {
                        String f2 = old != null && j + 1 < old.length()
                                ? old.optString(j + 1, "ENABLE") : "ENABLE";
                        String t2 = arr.optString(j + 1, "ENABLE");
                        if (!f2.equals(from) || !t2.equals(to)) break;
                        j++;
                    }

                    events.add(date + " · черга " + (qNames.get(qid) != null ? qNames.get(qid) : qid)
                            + " · " + range(ts, i, j)
                            + ": " + shortStatus(from) + " → " + shortStatus(to));
                    i = j;
                }
            }
        }
        return events;
    }

    private static String range(JSONArray ts, int a, int b) {
        JSONObject s = ts.optJSONObject(a);
        JSONObject e = ts.optJSONObject(b);
        return hhmm(s == null ? "" : s.optString("start")) +
                "–" + hhmm(e == null ? "" : e.optString("end"));
    }

    private static String hhmm(String value) {
        return value != null && value.length() >= 5 ? value.substring(0, 5) : String.valueOf(value);
    }

    private static String shortStatus(String type) {
        if ("POSSIBLE_OUTAGE".equals(type)) return "можливе відключення";
        if ("PROBABLY_OFF".equals(type)) return "заживлення/знеструмлення";
        if ("OFF".equals(type) || "SURE_OFF".equals(type)) return "відключення";
        return "світло";
    }

    /**
     * Нагадування за 30 хв до відключення: тільки для збережених черг, тільки
     * коли увімкнені загальні сповіщення й окремий тумблер у меню.
     * Ключ «черга + початок слота» гарантує одне нагадування на відключення.
     */
    public static synchronized void checkHeadsUp(Context c) {
        if (MainActivity.shouldSkipBackground(c)) return;
        if (!MainActivity.notificationsEnabled(c)) return;
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!sp.getBoolean(MainActivity.KEY_HEADSUP, false)) return;
        Set<String> selected = selectedQueues(c);
        if (selected.isEmpty()) return;

        try {
            long t = System.currentTimeMillis();
            JSONArray schedules = new JSONArray(httpGet(API + "/api/v2/schedule/active?_=" + t));
            if (tsCacheRaw == null || t - tsCacheAt > 6L * 3600L * 1000L) {
                tsCacheRaw = httpGet(API + "/api/schedule/time-series?_=" + (t + 1));
                tsCacheAt = t;
            }
            if (qCacheRaw == null || t - qCacheAt > 6L * 3600L * 1000L) {
                qCacheRaw = httpGet(API + "/api/outage-queue/by-type/3?_=" + (t + 2));
                qCacheAt = t;
            }
            JSONArray ts = new JSONArray(tsCacheRaw);
            Map<String, String> slotTime = new HashMap<>();
            for (int i = 0; i < ts.length(); i++) {
                JSONObject slot = ts.optJSONObject(i);
                if (slot == null) continue;
                slotTime.put(String.valueOf(slot.optInt("id")), hhmm(slot.optString("start")));
            }
            Map<String, String> names = queueNames(new JSONArray(qCacheRaw));

            JSONArray seenArr = new JSONArray(sp.getString(KEY_HEADSUP_SEEN, "[]"));
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < seenArr.length(); i++) {
                String k = seenArr.optString(i, "");
                if (!k.isEmpty()) seen.add(k);
            }

            long now = t;
            long until = t + HEADSUP_LEAD_MS;
            List<String> lines = new ArrayList<>();
            List<String> fresh = new ArrayList<>();
            for (int i = 0; i < schedules.length(); i++) {
                JSONObject item = schedules.optJSONObject(i);
                if (item == null) continue;
                String date = kyivDate(item.optString("from"));
                JSONArray series = item.optJSONArray("series");
                if (series == null) continue;
                for (int r = 0; r < series.length(); r++) {
                    JSONObject row = series.optJSONObject(r);
                    if (row == null) continue;
                    String type = row.optString("type", "ENABLE");
                    // Нагадуємо лише про реальні відключення, не про «можливе».
                    if (!"OFF".equals(type) && !"SURE_OFF".equals(type)) continue;
                    String qid = String.valueOf(row.optInt("outage_queue_id"));
                    if (!selected.contains(qid)) continue;
                    String time = slotTime.get(String.valueOf(row.optInt("time_series_id")));
                    if (time == null) continue;
                    long startAt = kyivMillis(date, time);
                    if (startAt <= now || startAt > until) continue;

                    String key = date + "|" + qid + "|" + time;
                    if (!seen.add(key)) continue;
                    fresh.add(key);
                    String q = names.get(qid);
                    lines.add("черга " + (q == null ? qid : q) + " · " +
                            shortStatus(type) + " о " + time + " (Київ)");
                }
            }

            if (!lines.isEmpty()) {
                StringBuilder msg = new StringBuilder();
                for (int i = 0; i < lines.size(); i++) {
                    if (i > 0) msg.append('\n');
                    msg.append(lines.get(i));
                }
                showNotification(c, "Нагадування: відключення за 30 хв",
                        msg.toString(), HEADSUP_NOTIFY_ID);
            }
            if (!fresh.isEmpty()) {
                JSONArray out = new JSONArray();
                long keepFrom = t - 7L * 24L * 60L * 60L * 1000L;
                for (String k : seen) {
                    String[] parts = k.split("\\|");
                    if (parts.length > 0 && kyivDayMillis(parts[0]) >= keepFrom) out.put(k);
                }
                sp.edit().putString(KEY_HEADSUP_SEEN, out.toString()).apply();
            }
        } catch (Exception ignored) {}
    }

    private static long kyivMillis(String dateLabel, String time) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("Europe/Kyiv"));
            Date d = f.parse(dateLabel + " " + time);
            return d == null ? 0 : d.getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    private static long kyivDayMillis(String dateLabel) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("dd.MM.yyyy", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("Europe/Kyiv"));
            Date d = f.parse(dateLabel);
            return d == null ? 0 : d.getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    public static void showNotification(Context c, String title, String message) {
        showNotification(c, title, message, NOTIFY_ID);
    }

    /** Нагадування за 30 хв має власний ID, щоб не затирати «Зміни графіка». */
    public static void showNotification(Context c, String title, String message, int id) {
        NotificationManager nm =
                (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "Зміни графіка", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Сповіщення про зміни графіка відключень");
            nm.createNotificationChannel(ch);
        }

        Intent intent = new Intent(c, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(c, REQ_OPEN_APP, intent, flags);

        String first = message.split("\n")[0];
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setContentTitle(title)
                .setContentText(first)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH);

        nm.notify(id, b.build());
    }
}
