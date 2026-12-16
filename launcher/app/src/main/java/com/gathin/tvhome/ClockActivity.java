package com.gathin.tvhome;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import java.lang.ref.WeakReference;

/**
 * The clock screensaver shown by Home itself after home_idle_clock_minutes without input, or over
 * {@link PinLockActivity} while the TV is locked. Some TVs' own screens (CVTE's live TV) do not keep
 * the screen on, so the system screensaver would cut into programmes; this one only starts from Home
 * or the lock screen. Any non-volume/power key dismisses it back to Home or the PIN lock screen.
 */
public class ClockActivity extends Activity {

    private static volatile boolean foreground;
    private static WeakReference<ClockActivity> active = new WeakReference<>(null);

    private ClockScene scene;

    static boolean isForeground() {
        return foreground;
    }

    static void dismissIfRunning() {
        ClockActivity current = active.get();
        if (current != null && !current.isFinishing()) {
            current.runOnUiThread(current::finish);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.dream_clock);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE);
        scene = new ClockScene(getWindow().getDecorView());
        scene.useHomeWallpaper(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        active = new WeakReference<>(this);
        scene.start();
    }

    @Override
    protected void onPause() {
        foreground = false;
        if (active.get() == this) active = new WeakReference<>(null);
        scene.stop();
        super.onPause();
        finish();   // never left behind in the back stack
    }

    @Override
    protected void onDestroy() {
        foreground = false;
        if (active.get() == this) active = new WeakReference<>(null);
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        // Always let volume and power keys reach the TV normally.
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE || code == KeyEvent.KEYCODE_POWER
                || code == KeyEvent.KEYCODE_SLEEP || code == KeyEvent.KEYCODE_WAKEUP) {
            return super.dispatchKeyEvent(event);
        }
        // The key that wakes the clock should not also act on Home or the PIN dial, so it is consumed here.
        if (event.getAction() == KeyEvent.ACTION_UP) {
            if (!TvLock.isLocked(this)) TvLock.recordActivity();
            finish();
        }
        return true;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (!TvLock.isLocked(this)) TvLock.recordActivity();
        finish();
        return true;
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
    }
}
