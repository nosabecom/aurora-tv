package com.gathin.tvhome;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * ADB-only lock management receiver, protected in the manifest by WRITE_SECURE_SETTINGS so ordinary
 * apps and remote actions cannot invoke it. Lets the owner provision a PIN, lock remotely, or recover
 * if a PIN is forgotten while ADB is temporarily enabled:
 *
 *   adb shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver \
 *       -a com.gathin.tvhome.action.SET_PIN --es pin 1234 --ez lock true --ez lock_on_boot true
 *   adb shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver \
 *       -a com.gathin.tvhome.action.LOCK
 *   adb shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver \
 *       -a com.gathin.tvhome.action.UNLOCK
 *   adb shell am broadcast -n com.nosabecom.auroratv/com.gathin.tvhome.LockControlReceiver \
 *       -a com.gathin.tvhome.action.CLEAR_PIN
 */
public final class LockControlReceiver extends BroadcastReceiver {
    static final String ACTION_SET_PIN = "com.gathin.tvhome.action.SET_PIN";
    static final String ACTION_LOCK = "com.gathin.tvhome.action.LOCK";
    static final String ACTION_UNLOCK = "com.gathin.tvhome.action.UNLOCK";
    static final String ACTION_CLEAR_PIN = "com.gathin.tvhome.action.CLEAR_PIN";
    static final String EXTRA_PIN = "pin";
    static final String EXTRA_LOCK = "lock";
    static final String EXTRA_LOCK_ON_BOOT = "lock_on_boot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (ACTION_SET_PIN.equals(action)) {
            String pin = intent.getStringExtra(EXTRA_PIN);
            if (!TvLock.setPin(context, pin)) return;
            if (intent.hasExtra(EXTRA_LOCK_ON_BOOT)) {
                TvLock.setLockOnBoot(context, intent.getBooleanExtra(EXTRA_LOCK_ON_BOOT, false));
            }
            if (intent.getBooleanExtra(EXTRA_LOCK, false)) {
                TvLock.lock(context);
                showLockScreen(context);
            }
        } else if (ACTION_LOCK.equals(action)) {
            if (TvLock.lock(context)) showLockScreen(context);
        } else if (ACTION_UNLOCK.equals(action)) {
            TvLock.unlock(context);
            PinLockActivity.dismissIfUnlocked();
        } else if (ACTION_CLEAR_PIN.equals(action)) {
            TvLock.clearPin(context);
            PinLockActivity.dismissIfUnlocked();
        }
    }

    private static void showLockScreen(Context ctx) {
        try {
            ctx.startActivity(PinLockActivity.lockIntent(ctx));
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
    }
}
