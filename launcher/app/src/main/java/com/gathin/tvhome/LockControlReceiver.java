package com.gathin.tvhome;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * ADB-only lock management receiver, protected in the manifest by WRITE_SECURE_SETTINGS so ordinary
 * apps and remote actions cannot invoke it. Lets the owner provision a PIN, configure inactivity
 * auto-lock and screensaver defaults, lock remotely, or recover if a PIN is forgotten while ADB is
 * temporarily enabled:
 *
 *   adb shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver \
 *       -a com.gathin.tvhome.action.SET_PIN --es pin 1234 --ez lock true --ez lock_on_boot true \
 *       --ei auto_lock_minutes 60 --ez lock_screensaver true
 *   adb shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver \
 *       -a com.gathin.tvhome.action.CONFIGURE --ei auto_lock_minutes 60 --ez lock_screensaver true \
 *       --ei screensaver_minutes 5 --es screensaver_style wallpaper
 *   adb shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver \
 *       -a com.gathin.tvhome.action.LOCK
 *   adb shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver \
 *       -a com.gathin.tvhome.action.UNLOCK
 *   adb shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver \
 *       -a com.gathin.tvhome.action.CLEAR_PIN
 */
public final class LockControlReceiver extends BroadcastReceiver {
    static final String ACTION_SET_PIN = "com.gathin.tvhome.action.SET_PIN";
    static final String ACTION_CONFIGURE = "com.gathin.tvhome.action.CONFIGURE";
    static final String ACTION_LOCK = "com.gathin.tvhome.action.LOCK";
    static final String ACTION_UNLOCK = "com.gathin.tvhome.action.UNLOCK";
    static final String ACTION_CLEAR_PIN = "com.gathin.tvhome.action.CLEAR_PIN";
    static final String EXTRA_PIN = "pin";
    static final String EXTRA_LOCK = "lock";
    static final String EXTRA_LOCK_ON_BOOT = "lock_on_boot";
    static final String EXTRA_AUTO_LOCK_MINUTES = "auto_lock_minutes";
    static final String EXTRA_LOCK_SCREENSAVER = "lock_screensaver";
    static final String EXTRA_SCREENSAVER_MINUTES = "screensaver_minutes";
    static final String EXTRA_SCREENSAVER_STYLE = "screensaver_style";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (ACTION_SET_PIN.equals(action)) {
            String pin = intent.getStringExtra(EXTRA_PIN);
            if (!TvLock.setPin(context, pin)) return;
            applyOptions(context, intent);
            if (intent.getBooleanExtra(EXTRA_LOCK, false)) {
                HomeKeyService.endStockHomeVisit();
                TvLock.lock(context);
                showLockScreen(context);
            }
        } else if (ACTION_CONFIGURE.equals(action)) {
            applyOptions(context, intent);
        } else if (ACTION_LOCK.equals(action)) {
            HomeKeyService.endStockHomeVisit();
            if (TvLock.lock(context)) showLockScreen(context);
        } else if (ACTION_UNLOCK.equals(action)) {
            TvLock.unlock(context);
            PinLockActivity.dismissIfUnlocked();
        } else if (ACTION_CLEAR_PIN.equals(action)) {
            TvLock.clearPin(context);
            PinLockActivity.dismissIfUnlocked();
        }
    }

    private static void applyOptions(Context context, Intent intent) {
        if (intent.hasExtra(EXTRA_LOCK_ON_BOOT)) {
            TvLock.setLockOnBoot(context, intent.getBooleanExtra(EXTRA_LOCK_ON_BOOT, false));
        }
        if (intent.hasExtra(EXTRA_AUTO_LOCK_MINUTES)) {
            TvLock.setAutoLockMinutes(context, intent.getIntExtra(EXTRA_AUTO_LOCK_MINUTES, 0));
        }
        if (intent.hasExtra(EXTRA_LOCK_SCREENSAVER)) {
            TvLock.setLockScreensaverEnabled(context, intent.getBooleanExtra(EXTRA_LOCK_SCREENSAVER, true));
        }
        boolean launcherChanged = false;
        SharedPreferences choices = context.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = choices.edit();
        if (intent.hasExtra(EXTRA_SCREENSAVER_MINUTES)) {
            int mins = Math.max(0, Math.min(1440, intent.getIntExtra(EXTRA_SCREENSAVER_MINUTES, 0)));
            editor.putInt(Config.IDLE_CLOCK_MINUTES_KEY, mins);
            launcherChanged = true;
        }
        if (intent.hasExtra(EXTRA_SCREENSAVER_STYLE)) {
            String style = intent.getStringExtra(EXTRA_SCREENSAVER_STYLE);
            if (Config.CLOCK_STYLE_WALLPAPER.equals(style)
                    || Config.CLOCK_STYLE_GLOW.equals(style)
                    || Config.CLOCK_STYLE_BLACK.equals(style)) {
                editor.putString(Config.CLOCK_STYLE_KEY, style);
            } else {
                editor.remove(Config.CLOCK_STYLE_KEY);
            }
            launcherChanged = true;
        }
        if (launcherChanged) {
            editor.putLong(Config.SETTINGS_REVISION_KEY,
                    choices.getLong(Config.SETTINGS_REVISION_KEY, 0) + 1);
            editor.commit();
        }
    }

    private static void showLockScreen(Context ctx) {
        try {
            ctx.startActivity(PinLockActivity.lockIntent(ctx));
        } catch (ActivityNotFoundException | SecurityException e) {
            LockLog.failed("opening the lock screen over ADB", e);
        }
    }
}
