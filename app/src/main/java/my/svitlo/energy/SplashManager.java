package my.svitlo.energy;

import android.app.Activity;
import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Animation;
import android.view.animation.LinearInterpolator;
import android.view.animation.RotateAnimation;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

/** Заставка: фон «аура», обертовий вініл і прогрес знизу. */
public class SplashManager {

    private Context context;
    private View splashLayout;
    private ProgressBar progressBar;
    private TextView progressText;
    private boolean isInitialized = false;

    public SplashManager(Context context) {
        this.context = context;
    }

    public void init(Activity activity) {
        View splashView = LayoutInflater.from(context).inflate(
                R.layout.activity_splash, null);

        activity.addContentView(splashView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        splashLayout = splashView.findViewById(R.id.splashMain);
        progressBar = splashView.findViewById(R.id.splashProgress);
        progressText = splashView.findViewById(R.id.progressText);

        startLogoAnimation(splashView);
        isInitialized = true;
    }

    private void startLogoAnimation(View splashView) {
        ImageView splashLogo = splashView.findViewById(R.id.splashLogo);
        if (splashLogo != null) {
            RotateAnimation rotate = new RotateAnimation(
                    0f, 360f,
                    Animation.RELATIVE_TO_SELF, 0.5f,
                    Animation.RELATIVE_TO_SELF, 0.5f
            );
            rotate.setDuration(2000);
            rotate.setRepeatCount(Animation.INFINITE);
            rotate.setInterpolator(new LinearInterpolator());
            splashLogo.startAnimation(rotate);
        }
    }

    /** Заставка в кольорах теми, обраної в меню (а не лише системної). */
    public void applyTheme(boolean dark) {
        if (splashLayout == null) return;
        splashLayout.setBackgroundResource(dark ? R.drawable.aura_dark : R.drawable.aura_light);
        if (progressText != null) progressText.setTextColor(dark ? 0xFFEEF2F7 : 0xFF111827);
    }

    public void setProgress(int progress) {
        if (progressBar != null) {
            progressBar.setProgress(progress);
        }
        if (progressText != null) {
            if (progress < 40) {
                progressText.setText("Підключаємось до сервісів " + progress + "%");
            } else if (progress < 80) {
                progressText.setText("Шукаємо графіки " + progress + "%");
            } else {
                progressText.setText("Результати " + progress + "%");
            }
        }
    }

    public void onPageLoaded() {
        if (splashLayout == null || splashLayout.getVisibility() != View.VISIBLE) return;
        splashLayout.animate()
                .alpha(0f)
                .setDuration(800)
                .setStartDelay(2000)
                .withEndAction(() -> {
                    if (splashLayout != null) {
                        splashLayout.setVisibility(View.GONE);
                    }
                });
    }

    public void show() {
        if (splashLayout != null) {
            splashLayout.setVisibility(View.VISIBLE);
            splashLayout.setAlpha(1f);
        }
    }

    public void hide() {
        if (splashLayout != null) {
            splashLayout.setVisibility(View.GONE);
        }
    }

    public boolean isInitialized() {
        return isInitialized;
    }
}
