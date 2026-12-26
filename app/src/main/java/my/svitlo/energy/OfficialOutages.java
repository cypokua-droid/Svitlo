package my.svitlo.energy;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Офіційні відключення з сайту обленерго для конкретних адрес.
 *
 * ID будинків в api/v1/outage збігаються з domId з off.energy.mk.ua,
 * тому збережені адреси використовуються напряму як house_id.
 * API віддає тільки POST і закритий CORS — тому запит іде з нативного коду.
 */
final class OfficialOutages {

    interface Callback {
        void done(String json);
    }

    private static final String ENDPOINT = "https://www.energy.mk.ua/outage/api/v1/outage";
    private static final ExecutorService POOL = Executors.newFixedThreadPool(8);

    private OfficialOutages() {}

    static void fetch(final List<String> houseIds, final String selectedDate, final Callback cb) {
        POOL.execute(() -> cb.done(fetchSync(houseIds, selectedDate).toString()));
    }

    /** Синхронний варіант для фонових перевірок; запити до адрес ідуть паралельно. */
    static JSONObject fetchSync(List<String> houseIds, String selectedDate) {
        long now = System.currentTimeMillis();
        final long[] day = dayBounds(selectedDate, now);
        final JSONObject result = new JSONObject();
        final JSONObject data = new JSONObject();
        final AtomicReference<String> error = new AtomicReference<>(null);
        List<Future<?>> futures = new ArrayList<>();

        for (final String id : houseIds) {
            futures.add(POOL.submit(() -> {
                JSONArray rows;
                try {
                    rows = fetchHouse(id, now, day[0], day[1]);
                } catch (Exception e) {
                    rows = new JSONArray();
                    String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
                    error.compareAndSet(null, msg);
                }
                try { data.put(id, rows); } catch (Exception ignored) {}
            }));
        }

        for (Future<?> f : futures) {
            try { f.get(45, TimeUnit.SECONDS); }
            catch (Exception e) { error.compareAndSet(null, "Timeout"); }
        }

        try {
            result.put("ts", now);
            result.put("data", data);
            result.put("error", error.get());
        } catch (Exception ignored) {}
        return result;
    }

    private static JSONArray fetchHouse(String houseId, long nowMs,
                                        long selectedStart, long selectedEnd) throws Exception {
        long soon = nowMs + 48L * 3600 * 1000;
        long fromMs = Math.min(selectedStart - 24L * 3600 * 1000, nowMs - 24L * 3600 * 1000);
        long toMs = Math.max(selectedEnd + 24L * 3600 * 1000, soon);
        // API не приймає інтервал більше 60 діб
        if (toMs - fromMs > 60L * 24L * 3600 * 1000) {
            fromMs = toMs - 60L * 24L * 3600 * 1000;
        }

        JSONObject body = new JSONObject();
        body.put("page", 1);
        body.put("perPage", 100);
        body.put("from", fromMs / 1000L);
        body.put("to", toMs / 1000L);
        body.put("house_id", Long.parseLong(houseId));

        HttpURLConnection c = (HttpURLConnection) new URL(ENDPOINT).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(12000);
        c.setReadTimeout(12000);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(payload.length);
        OutputStream os = c.getOutputStream();
        os.write(payload);
        os.flush();
        os.close();

        int code = c.getResponseCode();
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new InputStreamReader(
                code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream(),
                StandardCharsets.UTF_8));
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        c.disconnect();
        if (code != 200) throw new Exception("HTTP " + code);

        JSONObject resp = new JSONObject(sb.toString());
        JSONArray rows = resp.optJSONArray("data");
        JSONArray out = new JSONArray();
        if (rows == null) return out;

        List<JSONObject> found = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null) continue;
            long start = parseTime(r.optString("start_at", ""));
            long finish = parseTime(r.optString("finish_at", ""));
            // події вибраної дати АБО все, що діє зараз / почнеться протягом 48 год
            boolean onSelectedDay = start < selectedEnd && finish >= selectedStart;
            boolean inNearFuture = start <= soon && finish >= nowMs;
            if (!onSelectedDay && !inNearFuture) continue;
            JSONObject item = new JSONObject();
            item.put("id", r.opt("id"));
            item.put("type", r.optString("type", ""));
            item.put("start", r.optString("start_at", ""));
            item.put("finish", r.optString("finish_at", ""));
            item.put("reason", r.optString("reason", ""));
            item.put("_sort", start);
            found.add(item);
        }
        found.sort((a, b) -> Long.compare(a.optLong("_sort"), b.optLong("_sort")));
        for (JSONObject item : found) out.put(item);
        return out;
    }

    /** Початок і кінець київської доби для вкладки дати з HTML. */
    private static long[] dayBounds(String label, long nowMs) {
        TimeZone kyiv = TimeZone.getTimeZone("Europe/Kyiv");
        long start;
        try {
            java.text.SimpleDateFormat f =
                    new java.text.SimpleDateFormat("dd.MM.yyyy", Locale.US);
            f.setTimeZone(kyiv);
            f.setLenient(false);
            java.util.Date d = f.parse(label.substring(0, 10));
            Calendar c = Calendar.getInstance(kyiv);
            c.setTime(d);
            c.set(Calendar.HOUR_OF_DAY, 0);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            start = c.getTimeInMillis();
        } catch (Exception e) {
            Calendar c = Calendar.getInstance(kyiv);
            c.setTimeInMillis(nowMs);
            c.set(Calendar.HOUR_OF_DAY, 0);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            start = c.getTimeInMillis();
        }
        Calendar end = Calendar.getInstance(kyiv);
        end.setTimeInMillis(start);
        end.add(Calendar.DATE, 1);
        return new long[]{start, end.getTimeInMillis()};
    }

    static long parseTime(String s) {
        if (s == null || s.length() < 19) return 0;
        try {
            java.text.SimpleDateFormat f =
                    new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return f.parse(s.substring(0, 19)).getTime();
        } catch (Exception e) {
            return 0;
        }
    }
}
