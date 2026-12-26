package my.svitlo.energy;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import android.app.Dialog;
import android.app.NotificationManager;
import android.app.UiModeManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {

    static final String PREFS = "mk_energy";
    static final String KEY_NOTIFICATIONS = "notifications_enabled";
    static final String KEY_BG_MODE = "background_mode";
    static final String KEY_OFFICIAL_ADDRESSES = "official_addresses";
    /** Черги ГПВ, що відповідають збереженим адресам, — для фільтра сповіщень. */
    static final String KEY_SELECTED_QUEUES = "selected_queues";
    static final String KEY_MENU_THEME = "menu_theme";
    static final String KEY_MENU_INTERVAL = "menu_interval";
    /** Нагадування за 30 хв до відключення для збережених черг. */
    static final String KEY_HEADSUP = "headsup_30m_enabled";
    static final String KEY_EXITED = "exited";
    /** Після «Вихід» жоден фоновий шлях не має перезапустити процес. */
    static volatile boolean exiting = false;
    static final String MODE_ANCHOR = "anchor";
    static final String MODE_SILENT = "silent";
    /** Дія з постійного сповіщення: відкрити меню. */
    public static final String ACTION_SHOW_MENU = "my.svitlo.energy.SHOW_MENU";
    private static final int REQ_POST_NOTIFICATIONS = 77;

    private static final int ACT_CHECK = 1;
    private static final int ACT_TEST = 2;
    private static final int ACT_BATTERY = 3;
    private static final int ACT_ANCHOR = 4;
    private static final int ACT_SILENT = 5;
    private static final int ACT_THEME_MENU = 6;
    private static final int ACT_INTERVAL_MENU = 7;
    private static final int ACT_EXIT = 8;
    private static final int ACT_HEADSUP = 9;
    private static final int ACT_BACK = -1;
    private static final int ACT_THEME_BASE = 20;
    private static final int ACT_INTERVAL_BASE = 40;

    private static final String[] THEME_VALUES = {"system", "light", "dark"};
    private static final String[] THEME_LABELS = {"Системна", "Світла", "Темна"};
    private static final int[] INTERVAL_VALUES = {30, 60, 120, 300, 600, 900, 1800, 3600};
    private static final String[] INTERVAL_LABELS = {
            "30 с", "1 хв", "2 хв", "5 хв", "10 хв", "15 хв", "30 хв", "60 хв"
    };

    private WebView web;
    private Dialog menuDialog;
    private WebView menuWebView;
    private PopupWindow popupMenu;
    private SplashManager splashManager;
    private boolean permissionRequestPending;
    private MenuState lastMenuState;
    private boolean submenuOpen;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // Заставка поверх WebView, поки сторінка завантажується.
        splashManager = new SplashManager(this);
        splashManager.init(this);

        web = findViewById(R.id.webview);
        setupSystemBars();
        WebSettings st = web.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setDatabaseEnabled(true);
        st.setAllowFileAccess(true);
        st.setAllowContentAccess(true);
        st.setUseWideViewPort(true);
        st.setLoadWithOverviewMode(true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return openExternalLink(request.getUrl().toString());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return openExternalLink(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (splashManager != null) splashManager.onPageLoaded();
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (splashManager != null) splashManager.setProgress(newProgress);
            }
        });
        web.addJavascriptInterface(new JsBridge(), "MkEnergyBridge");
        web.loadUrl("file:///android_asset/index.html");

        // Якщо сторінка не викличе onPageFinished — усе одно не блокуємо UI.
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (splashManager != null) splashManager.onPageLoaded();
        }, 6000L);

        // Повторне відкриття після «Вихід» знову вмикає фонові перевірки.
        exiting = false;
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_EXITED, false).apply();

        // Старі два перемикачі зливаємо в один режим сповіщень.
        migrateLegacyNotifyPrefs();

        // Без POST_NOTIFICATIONS іконка у шторці не з'явиться.
        // Дозвіл потрібен тільки в режимі «Сповіщати».
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (notificationsEnabled(this) &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                                != PackageManager.PERMISSION_GRANTED) {
                    askNotificationPermission();
                }
            } catch (Exception e) {
                Log.e("Svitlo", "POST_NOTIFICATIONS check failed", e);
            }
        }

        applyBackgroundMode(this);
        scheduleChecks();

        // Одноразово підказуємо, якщо батарея може затримувати сповіщення.
        // Повний довідник завжди доступний у меню «Фон і батарея».
        if (!BackgroundHelper.isIgnoring(this)) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    BackgroundHelper.maybeAskBattery(this);
                }
            }, 1500L);
        }

        // Холодний старт з кнопки «Меню» у сповіщенні.
        if (ACTION_SHOW_MENU.equals(getIntent().getAction())) {
            showMenuFromNotification(500L);
        }
    }

    private void showMenuFromNotification(long delay) {
        try {
            web.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) showPopupMenu();
            }, delay);
        } catch (Exception ignored) {}
    }

    /** Без системного заголовка сторінка сама відступає від статус-бару й клавіатури. */
    private void setupSystemBars() {
        View root = (View) web.getParent();
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets in = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout()
                    | WindowInsetsCompat.Type.ime());
            v.setPadding(in.left, in.top, in.right, in.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        applySystemBarColors();
    }

    /** Статус-бар і навігація в кольорі поточної теми сторінки. */
    private void applySystemBarColors() {
        if (web == null) return;
        boolean dark = menuDark();
        if (splashManager != null) splashManager.applyTheme(dark);
        int color = dark ? 0xFF090A18 : 0xFFE9ECFB;
        ((View) web.getParent()).setBackgroundColor(color);
        web.setBackgroundColor(color);
        Window w = getWindow();
        w.setStatusBarColor(color);
        if (Build.VERSION.SDK_INT >= 26) w.setNavigationBarColor(color);
        WindowInsetsControllerCompat c =
                WindowCompat.getInsetsController(w, w.getDecorView());
        c.setAppearanceLightStatusBars(!dark);
        c.setAppearanceLightNavigationBars(!dark);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applySystemBarColors();
        notifyThemeChanged();
    }

    /** singleTask: уведомление возвращает в тот же экземпляр активности. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        dismissPopup();
        notifyThemeChanged();
        if (intent != null && ACTION_SHOW_MENU.equals(intent.getAction())) {
            showMenuFromNotification(200L);
        }
    }

    @Override
    protected void onDestroy() {
        dismissPopup();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applySystemBarColors();
        notifyThemeChanged();
        dismissPopup();
    }

    /** Зовнішні посилання відкриваємо системним браузером, а не WebView чи TikTok-застосунком. */
    private boolean openExternalLink(String url) {
        if (url == null) return false;
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false;
        try {
            Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            // Беремо браузер за замовчуванням: generic-URL не перехоплює TikTok.
            Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"));
            probe.addCategory(Intent.CATEGORY_BROWSABLE);
            ResolveInfo browser = getPackageManager()
                    .resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY);
            if (browser != null && browser.activityInfo != null
                    && browser.activityInfo.name != null
                    && browser.activityInfo.name.indexOf("ResolverActivity") < 0) {
                view.setPackage(browser.activityInfo.packageName);
            }
            view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(view);
        } catch (Exception ignored) {}
        return true;
    }

    /** Сторінка в режимі «Системна» має слідувати за темою ОС у реальному часі. */
    private void notifyThemeChanged() {
        if (web == null) return;
        try {
            web.evaluateJavascript(
                    "if (window.MkEnergyTheme) window.MkEnergyTheme.refresh();", null);
        } catch (Exception ignored) {}
        if (menuWebView != null) {
            try {
                menuWebView.evaluateJavascript(
                        "window.__svitloRefresh&&window.__svitloRefresh()", null);
            } catch (Exception ignored) {}
        }
    }

    /** Системна темна тема з урахуванням явного налаштування Android 11+. */
    static boolean isSystemDark(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                UiModeManager um = (UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE);
                if (um != null) {
                    int mode = um.getNightMode();
                    if (mode == UiModeManager.MODE_NIGHT_YES) return true;
                    if (mode == UiModeManager.MODE_NIGHT_NO) return false;
                }
            }
        } catch (Exception ignored) {}
        int ui = c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return ui == Configuration.UI_MODE_NIGHT_YES;
    }

    /** Єдиний вимикач: увімкнено тільки в режимі «Сповіщати». */
    static boolean notificationsEnabled(Context c) {
        return MODE_ANCHOR.equals(backgroundMode(c));
    }

    /** Міграція зі старої пари «сповіщення + режим фону». */
    private void migrateLegacyNotifyPrefs() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!sp.contains(KEY_NOTIFICATIONS)) return;
            boolean wasOn = sp.getBoolean(KEY_NOTIFICATIONS, false);
            sp.edit()
                    .putString(KEY_BG_MODE, wasOn ? MODE_ANCHOR : MODE_SILENT)
                    .remove(KEY_NOTIFICATIONS)
                    .apply();
        } catch (Exception ignored) {}
    }

    static String backgroundMode(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String mode = sp.getString(KEY_BG_MODE, MODE_ANCHOR);
        return MODE_SILENT.equals(mode) ? MODE_SILENT : MODE_ANCHOR;
    }

    static boolean isSilentMode(Context c) {
        return MODE_SILENT.equals(backgroundMode(c));
    }

    /** «Сповіщати» = сервіс із баром і перевірками; «Без сповіщень» = тиша. */
    static void applyBackgroundMode(Context c) {
        if (shouldSkipBackground(c)) return;
        // Точні будильники більше не використовуються: перевірки веде сервіс.
        CheckAlarmReceiver.cancel(c);
        if (notificationsEnabled(c)) {
            KeepAliveService.start(c);
            scheduleBackgroundWork(c);
        } else {
            KeepAliveService.stop(c);
            cancelBackgroundWork(c);
        }
    }

    static void setBackgroundMode(Context c, String mode) {
        String value = MODE_SILENT.equals(mode) ? MODE_SILENT : MODE_ANCHOR;
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_BG_MODE, value).apply();
        applyBackgroundMode(c);
    }

    private void setNotificationsEnabled(boolean enabled) {
        setBackgroundMode(this, enabled ? MODE_ANCHOR : MODE_SILENT);
        if (enabled) askNotificationPermission();
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && !permissionRequestPending &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permissionRequestPending = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQ_POST_NOTIFICATIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_POST_NOTIFICATIONS) return;
        permissionRequestPending = false;
        boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        Log.i("Svitlo", "POST_NOTIFICATIONS granted=" + granted);
        // Дозвіл міг прийти вже після старту сервісу — перепублікуємо якір.
        applyBackgroundMode(this);
    }

    /** Один тестовий шлях для кнопки 🔔 і для пункту меню. */
    private void showTestNotification() {
        runOnUiThread(() -> {
            askNotificationPermission();
            NotifyWorker.showNotification(this,
                    "Тест сповіщення",
                    "Якщо ви це бачите — сповіщення працюють.");
        });
    }

    private void runCheckNow() {
        Constraints net = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
        OneTimeWorkRequest check = new OneTimeWorkRequest.Builder(NotifyWorker.class)
                .setConstraints(net)
                .build();
        WorkManager.getInstance(this).enqueueUniqueWork(
                "mk_energy_check_now", ExistingWorkPolicy.REPLACE, check);
    }

    /** Резервний опрос WorkManager — тільки в режимі «Сповіщати». */
    private static void scheduleBackgroundWork(Context c) {
        try {
            Constraints net = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();
            PeriodicWorkRequest periodic = new PeriodicWorkRequest.Builder(
                    NotifyWorker.class, 15, TimeUnit.MINUTES)
                    .setConstraints(net)
                    .build();
            WorkManager.getInstance(c).enqueueUniquePeriodicWork(
                    "mk_energy_periodic", ExistingPeriodicWorkPolicy.UPDATE, periodic);
        } catch (Throwable ignored) {}
    }

    /** У режимі «Без сповіщень» не залишаємо жодного фонового опитування. */
    private static void cancelBackgroundWork(Context c) {
        try { WorkManager.getInstance(c).cancelUniqueWork("mk_energy_periodic"); }
        catch (Throwable ignored) {}
    }

    private void scheduleChecks() {
        if (notificationsEnabled(this)) scheduleBackgroundWork(this);
    }

    /* ---------------- popup-меню з іконками ---------------- */

    private static class MenuState {
        String theme = "system";
        int interval = 60;
        boolean dark;
        boolean headsup;
    }

    private static class MenuRow {
        final String label;
        final int icon;
        final int action;
        final boolean active;

        MenuRow(String label, int icon, int action, boolean active) {
            this.label = label;
            this.icon = icon;
            this.action = action;
            this.active = active;
        }
    }

    private void js(String code) {
        if (web == null) return;
        try { web.evaluateJavascript(code, null); } catch (Exception ignored) {}
    }

    private MenuState readMenuState() {
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        MenuState s = new MenuState();
        s.theme = sp.getString(KEY_MENU_THEME, "system");
        s.interval = sp.getInt(KEY_MENU_INTERVAL, 60);
        s.headsup = sp.getBoolean(KEY_HEADSUP, false);
        s.dark = isSystemDark(this);
        return s;
    }

    /** Фактична тема меню: враховує «Системна» і нічний режим ОС. */
    private boolean menuDark() {
        MenuState s = readMenuState();
        if ("dark".equals(s.theme)) return true;
        if ("light".equals(s.theme)) return false;
        return isSystemDark(this);
    }

    /** evaluateJavascript повертає рядок JSON, тому спочатку дістаємо власне значення. */
    private MenuState parseMenuState(String value) {
        MenuState s = readMenuState();
        try {
            String json = value == null ? "{}" : value;
            Object parsed = new JSONTokener(json).nextValue();
            if (parsed instanceof String) json = (String) parsed;
            JSONObject o = new JSONObject(json);
            String theme = o.optString("theme", null);
            if (theme != null && !theme.isEmpty()) s.theme = theme;
            s.interval = o.optInt("interval", s.interval);
            s.dark = o.optBoolean("dark", s.dark);
        } catch (Exception ignored) {}
        return s;
    }

    private void showPopupMenu() {
        if (isFinishing() || isDestroyed()) return;
        if (menuDialog != null && menuDialog.isShowing()) {
            dismissPopup();
            return;
        }
        openMenuDialog();
    }

    /** Меню як окремий діалог з WebView. */
    private void openMenuDialog() {
        try {
            Dialog d = new Dialog(this);
            d.requestWindowFeature(Window.FEATURE_NO_TITLE);
            WebView wv = new WebView(this);
            setupMenuWebView(wv);
            d.setContentView(wv);
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(
                        menuDark() ? 0xFF090A18 : 0xFFE9ECFB));
                // Меню займає весь екран, а не маленький діалог по центру.
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT);
                w.setGravity(Gravity.FILL);
            }
            d.setOnDismissListener(dialog -> {
                menuDialog = null;
                menuWebView = null;
            });
            menuDialog = d;
            menuWebView = wv;
            d.show();
            wv.loadUrl("file:///android_asset/menu.html");
        } catch (Exception e) {
            Log.e("Svitlo", "openMenuDialog failed", e);
            openMainMenu(readMenuState());
        }
    }

    private void setupMenuWebView(WebView wv) {
        WebSettings st = wv.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setAllowFileAccess(true);
        st.setLoadWithOverviewMode(true);
        st.setUseWideViewPort(true);
        wv.setBackgroundColor(menuDark() ? 0xFF090A18 : 0xFFE9ECFB);
        wv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        wv.setWebViewClient(new WebViewClient());
        wv.addJavascriptInterface(new MenuBridge(), "SvitloMenuBridge");
    }

    private void openMainMenu(MenuState s) {
        submenuOpen = false;
        String mode = backgroundMode(this);
        List<MenuRow> rows = new ArrayList<>();
        rows.add(new MenuRow("Перевірити зараз", R.drawable.ic_menu_refresh, ACT_CHECK, false));
        rows.add(new MenuRow("Тест сповіщення", R.drawable.ic_menu_bell, ACT_TEST, false));
        rows.add(new MenuRow("Фон і батарея", R.drawable.ic_menu_battery, ACT_BATTERY, false));
        rows.add(new MenuRow("Сповіщати", R.drawable.ic_menu_anchor, ACT_ANCHOR,
                MODE_ANCHOR.equals(mode)));
        rows.add(new MenuRow("Без сповіщень", R.drawable.ic_menu_silent, ACT_SILENT,
                MODE_SILENT.equals(mode)));
        rows.add(new MenuRow("Нагадування за 30 хв", R.drawable.ic_menu_bell,
                ACT_HEADSUP, s.headsup));
        rows.add(new MenuRow("Тема", R.drawable.ic_menu_theme, ACT_THEME_MENU, false));
        rows.add(new MenuRow("Інтервал оновлення", R.drawable.ic_menu_interval,
                ACT_INTERVAL_MENU, false));
        rows.add(new MenuRow("Вихід", R.drawable.ic_menu_exit, ACT_EXIT, false));
        showMenu(s, rows);
    }

    private void openThemeMenu(MenuState s) {
        List<MenuRow> rows = new ArrayList<>();
        rows.add(new MenuRow("Назад", R.drawable.ic_menu_back, ACT_BACK, false));
        for (int i = 0; i < THEME_VALUES.length; i++) {
            rows.add(new MenuRow(THEME_LABELS[i], 0, ACT_THEME_BASE + i,
                    THEME_VALUES[i].equals(s.theme)));
        }
        showMenu(s, rows);
        submenuOpen = true;
    }

    private void openIntervalMenu(MenuState s) {
        List<MenuRow> rows = new ArrayList<>();
        rows.add(new MenuRow("Назад", R.drawable.ic_menu_back, ACT_BACK, false));
        for (int i = 0; i < INTERVAL_VALUES.length; i++) {
            rows.add(new MenuRow(INTERVAL_LABELS[i], 0, ACT_INTERVAL_BASE + i,
                    INTERVAL_VALUES[i] == s.interval));
        }
        showMenu(s, rows);
        submenuOpen = true;
    }

    private void showMenu(final MenuState s, List<MenuRow> rows) {
        if (isFinishing() || isDestroyed()) return;
        dismissPopup();
        lastMenuState = s;

        View popupView = LayoutInflater.from(this).inflate(R.layout.popup_menu, null);
        LinearLayout container = popupView.findViewById(R.id.popupContainer);

        for (MenuRow row : rows) {
            View item = LayoutInflater.from(this).inflate(R.layout.popup_item, container, false);
            ImageView icon = item.findViewById(R.id.itemIcon);
            TextView title = item.findViewById(R.id.itemTitle);
            if (row.icon == 0) {
                icon.setVisibility(View.GONE);
            } else {
                icon.setVisibility(View.VISIBLE);
                icon.setImageResource(row.icon);
                icon.setColorFilter(s.dark ? 0xFFFFFFFF : 0xFF52606D);
            }
            title.setText(row.active ? row.label + "  ✓" : row.label);
            title.setTextColor(s.dark ? 0xFFFFFFFF : 0xFF1E2430);
            if (row.active) title.setTypeface(null, Typeface.BOLD);

            item.setOnClickListener(v -> {
                dismissPopup();
                handleMenuAction(row.action, s);
            });
            container.addView(item);
        }

        int bg = s.dark ? R.drawable.popup_bg_dark : R.drawable.popup_bg_light;
        popupView.setBackgroundResource(bg);
        popupMenu = new PopupWindow(popupView,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                true);
        popupMenu.setBackgroundDrawable(getDrawable(bg));
        popupMenu.setOutsideTouchable(true);
        popupMenu.setFocusable(true);
        popupMenu.setElevation(12f);

        popupView.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        // Раніше якір був на плаваючій кнопці: на вузьких екранах popup
        // зміщувався вліво і зникав за межею. Тепер завжди правий верх екрана.
        int margin = dp(8);
        int maxHeight = getResources().getDisplayMetrics().heightPixels - margin * 2;
        if (popupView.getMeasuredHeight() > maxHeight) {
            ViewGroup.LayoutParams lp = popupView.getLayoutParams();
            if (lp == null) {
                lp = new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, maxHeight);
            } else {
                lp.height = maxHeight;
            }
            popupView.setLayoutParams(lp);
        }
        popupMenu.showAtLocation(web, Gravity.TOP | Gravity.END, margin, margin);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void dismissPopup() {
        try {
            if (popupMenu != null && popupMenu.isShowing()) popupMenu.dismiss();
        } catch (Exception ignored) {}
        popupMenu = null;
        if (menuDialog != null) {
            try { menuDialog.dismiss(); } catch (Exception ignored) {}
        }
        menuDialog = null;
        menuWebView = null;
        submenuOpen = false;
    }

    private void handleMenuAction(int action, MenuState s) {
        if (action == ACT_CHECK) {
            runCheckNow();
            Toast.makeText(this, "Перевірка запущена", Toast.LENGTH_SHORT).show();
        } else if (action == ACT_TEST) {
            showTestNotification();
        } else if (action == ACT_BATTERY) {
            BackgroundHelper.showDialog(this);
        } else if (action == ACT_ANCHOR) {
            setBackgroundMode(this, MODE_ANCHOR);
            askNotificationPermission();
            Toast.makeText(this, "Сповіщати: перевірки у фоні за обраним інтервалом",
                    Toast.LENGTH_SHORT).show();
        } else if (action == ACT_SILENT) {
            setBackgroundMode(this, MODE_SILENT);
            Toast.makeText(this, "Без сповіщень: додаток мовчить, зміни — тільки в застосунку",
                    Toast.LENGTH_SHORT).show();
        } else if (action == ACT_HEADSUP) {
            SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean on = !sp.getBoolean(KEY_HEADSUP, false);
            sp.edit().putBoolean(KEY_HEADSUP, on).apply();
            Toast.makeText(this, on
                            ? "Нагадування за 30 хв: увімкнено для збережених черг"
                            : "Нагадування за 30 хв: вимкнено",
                    Toast.LENGTH_SHORT).show();
        } else if (action == ACT_THEME_MENU) {
            openThemeMenu(s);
        } else if (action == ACT_INTERVAL_MENU) {
            openIntervalMenu(s);
        } else if (action == ACT_BACK) {
            openMainMenu(s);
        } else if (action == ACT_EXIT) {
            confirmExit();
        } else if (action >= ACT_THEME_BASE && action < ACT_THEME_BASE + THEME_VALUES.length) {
            int i = action - ACT_THEME_BASE;
            String v = THEME_VALUES[i];
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_MENU_THEME, v).apply();
            js("window.MkEnergyMenu&&window.MkEnergyMenu.setTheme('" + v + "')");
            Toast.makeText(this, "Тема: " + THEME_LABELS[i], Toast.LENGTH_SHORT).show();
        } else if (action >= ACT_INTERVAL_BASE && action < ACT_INTERVAL_BASE + INTERVAL_VALUES.length) {
            int i = action - ACT_INTERVAL_BASE;
            int v = INTERVAL_VALUES[i];
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putInt(KEY_MENU_INTERVAL, v).apply();
            if (notificationsEnabled(this)) KeepAliveService.start(this);
            js("window.MkEnergyMenu&&window.MkEnergyMenu.setInterval(" + v + ")");
            Toast.makeText(this, "Інтервал: " + INTERVAL_LABELS[i], Toast.LENGTH_SHORT).show();
        }
    }

    /** Явне завершення з підтвердженням. */
    private void confirmExit() {
        new AlertDialog.Builder(this)
                .setTitle("Завершити застосунок?")
                .setMessage("Фонову перевірку, будильники та сповіщення буде зупинено.")
                .setPositiveButton("Завершити", (d, w) -> exitApp(this))
                .setNegativeButton("Скасувати", null)
                .show();
    }

    /** Будь-який фоновий шлях має це перевіряти, інакше сервіс оживе сам. */
    static boolean shouldSkipBackground(Context c) {
        if (exiting) return true;
        try {
            return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(KEY_EXITED, false);
        } catch (Exception e) {
            return false;
        }
    }

    /** Повне закриття: сервіс, foreground-сповіщення, будильник, WorkManager, процес. */
    static void exitApp(Context c) {
        if (c == null) return;
        exiting = true;
        final Context app = c.getApplicationContext();
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_EXITED, true).apply();
        } catch (Exception ignored) {}
        try { KeepAliveService.stop(app); } catch (Exception ignored) {}
        try { CheckAlarmReceiver.cancel(app); } catch (Exception ignored) {}
        try { WorkManager.getInstance(app).cancelAllWork(); } catch (Exception ignored) {}
        try {
            NotificationManager nm =
                    (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancelAll();
        } catch (Exception ignored) {}
        if (c instanceof Activity) {
            try { ((Activity) c).finishAffinity(); } catch (Exception ignored) {}
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { android.os.Process.killProcess(android.os.Process.myPid()); }
            catch (Throwable ignored) {}
            try { System.exit(0); } catch (Throwable ignored) {}
        }, 300L);
    }

    /** Місток для меню-діалога. */
    public class MenuBridge {
        @JavascriptInterface
        public String getState() {
            MenuState s = readMenuState();
            JSONObject o = new JSONObject();
            try {
                o.put("theme", s.theme);
                o.put("interval", s.interval);
                o.put("mode", backgroundMode(MainActivity.this));
                o.put("headsup", s.headsup);
                o.put("dark", menuDark());
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface
        public void action(String name) {
            if (name == null) return;
            runOnUiThread(() -> {
                MenuState s = readMenuState();
                boolean close = true;
                if (name.startsWith("theme:")) {
                    String v = name.substring(6);
                    for (int i = 0; i < THEME_VALUES.length; i++) {
                        if (THEME_VALUES[i].equals(v)) {
                            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                                    .putString(KEY_MENU_THEME, v).apply();
                            js("window.MkEnergyMenu&&window.MkEnergyMenu.setTheme('" + v + "')");
                            Toast.makeText(MainActivity.this, "Тема: " + THEME_LABELS[i],
                                    Toast.LENGTH_SHORT).show();
                            break;
                        }
                    }
                    close = false;
                } else if (name.startsWith("interval:")) {
                    try {
                        int v = Integer.parseInt(name.substring(9));
                        for (int x : INTERVAL_VALUES) {
                            if (x == v) {
                                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                                        .putInt(KEY_MENU_INTERVAL, v).apply();
                                if (notificationsEnabled(MainActivity.this)) {
                                    KeepAliveService.start(MainActivity.this);
                                }
                                js("window.MkEnergyMenu&&window.MkEnergyMenu.setInterval(" + v + ")");
                                Toast.makeText(MainActivity.this, "Інтервал: " + v + " с",
                                        Toast.LENGTH_SHORT).show();
                                break;
                            }
                        }
                    } catch (Exception ignored) {}
                    close = false;
                } else if ("headsup".equals(name)) {
                    handleMenuAction(ACT_HEADSUP, s);
                    close = false;
                } else if ("anchor".equals(name) || "silent".equals(name)) {
                    handleMenuAction("anchor".equals(name) ? ACT_ANCHOR : ACT_SILENT, s);
                    close = false;
                } else if ("check".equals(name)) {
                    handleMenuAction(ACT_CHECK, s);
                } else if ("test".equals(name)) {
                    handleMenuAction(ACT_TEST, s);
                } else if ("battery".equals(name)) {
                    handleMenuAction(ACT_BATTERY, s);
                } else if ("exit".equals(name)) {
                    handleMenuAction(ACT_EXIT, s);
                }

                if (close) {
                    dismissPopup();
                } else if (menuWebView != null) {
                    try {
                        menuWebView.evaluateJavascript(
                                "window.__svitloRefresh&&window.__svitloRefresh()", null);
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void close() {
            runOnUiThread(() -> dismissPopup());
        }
    }

    /** Місток для кнопки 🔔, системної теми та офіційних відключень у HTML. */
    public class JsBridge {
        /** HTML повідомляє нативний код про збережені адреси для фонових перевірок. */
        @JavascriptInterface
        public void setAddresses(String addressesJson) {
            try {
                JSONArray arr = new JSONArray(addressesJson);
                JSONArray clean = new JSONArray();
                Set<String> queueSet = new LinkedHashSet<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject a = arr.optJSONObject(i);
                    if (a == null) continue;
                    // черга враховується і без адреси (обрана дотиком на головному екрані)
                    String qid = a.optString("queueId", "");
                    if (!qid.isEmpty() && !"undefined".equals(qid) && !"null".equals(qid)) {
                        queueSet.add(qid);
                    }
                    String id = a.optString("domId", "");
                    if (id.isEmpty() || "undefined".equals(id) || "null".equals(id)) continue;
                    JSONObject row = new JSONObject();
                    row.put("domId", id);
                    row.put("label", a.optString("label", ""));
                    clean.put(row);

                }
                JSONArray queues = new JSONArray();
                for (String qid : queueSet) queues.put(qid);
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(KEY_OFFICIAL_ADDRESSES, clean.toString())
                        .putString(KEY_SELECTED_QUEUES, queues.toString())
                        .apply();
            } catch (Exception ignored) {}
        }

        /** Черга, яку показує віджет робочого столу. */
        @JavascriptInterface
        public void setWidgetQueue(String id, String name) {
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(ScheduleWidget.KEY_WIDGET_QUEUE, id == null ? "" : id)
                    .putString(ScheduleWidget.KEY_WIDGET_QUEUE_NAME, name == null ? "" : name)
                    .apply();
            ScheduleWidget.updateAll(MainActivity.this);
            ScheduleWidget.fetchIfMissing(MainActivity.this);
        }

        /** Дзеркало стану меню (тема + інтервал) для нативного popup. */
        @JavascriptInterface
        public void syncMenuState(String json) {
            try {
                JSONObject o = new JSONObject(json);
                String theme = o.optString("theme", "system");
                if (!"system".equals(theme) && !"light".equals(theme) && !"dark".equals(theme)) {
                    theme = "system";
                }
                int interval = o.optInt("interval", 60);
                boolean found = false;
                for (int v : INTERVAL_VALUES) { if (v == interval) { found = true; break; } }
                if (!found) interval = 60;
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(KEY_MENU_THEME, theme)
                        .putInt(KEY_MENU_INTERVAL, interval)
                        .apply();
                runOnUiThread(() -> applySystemBarColors());
            } catch (Exception ignored) {}
        }

        /** Коли сторінка вже показала офіційні події — позначаємо їх як побачені. */
        @JavascriptInterface
        public void reportOfficial(String resultJson) {
            OfficialMonitor.markSeen(MainActivity.this, resultJson);
        }

        @JavascriptInterface
        public void fetchOfficial(String idsJson, String selectedDate) {
            try {
                JSONArray arr = new JSONArray(idsJson);
                final List<String> ids = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) ids.add(String.valueOf(arr.get(i)));
                OfficialOutages.fetch(ids, selectedDate, json -> runOnUiThread(() -> {
                    if (web == null) return;
                    try {
                        web.evaluateJavascript(
                                "if (window.MkEnergyOfficial && window.MkEnergyOfficial.cb) " +
                                        "window.MkEnergyOfficial.cb(" + json + ");", null);
                    } catch (Exception ignored) {}
                }));
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public boolean isSystemDark() {
            return MainActivity.isSystemDark(MainActivity.this);
        }

        @JavascriptInterface
        public boolean isNotificationsEnabled() {
            return notificationsEnabled(MainActivity.this);
        }

        @JavascriptInterface
        public void setNotifications(boolean enabled) {
            setNotificationsEnabled(enabled);
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    enabled ? "Сповіщення увімкнено" : "Сповіщення вимкнено",
                    Toast.LENGTH_SHORT).show());
        }

        /** Відкрити те саме меню зі сторінки (запасний шлях). */
        @JavascriptInterface
        public void showMenu() {
            runOnUiThread(() -> showPopupMenu());
        }

        @JavascriptInterface
        public void checkNow() {
            runCheckNow();
        }

        @JavascriptInterface
        public void testNotification() {
            showTestNotification();
        }

        @JavascriptInterface
        public void exit() {
            runOnUiThread(() -> confirmExit());
        }
    }

    @Override
    public void onBackPressed() {
        if (menuDialog != null && menuDialog.isShowing()) {
            dismissPopup();
            return;
        }
        if (popupMenu != null && popupMenu.isShowing()) {
            if (submenuOpen && lastMenuState != null) openMainMenu(lastMenuState);
            else dismissPopup();
            return;
        }
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }
}
