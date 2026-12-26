package my.svitlo.energy;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Відновлюємо вибраний режим перевірок після перезавантаження / оновлення APK. */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        if (MainActivity.shouldSkipBackground(app)) return;
        MainActivity.applyBackgroundMode(app);
    }
}
