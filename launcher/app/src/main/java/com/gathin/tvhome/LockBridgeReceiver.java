package com.gathin.tvhome;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

/**
 * Signature-permission-protected IPC receiver for the companion bridge app
 * ({@code <applicationId>.bridge}) signed with the same keystore.
 *
 * Allows the bridge to lock, unlock, and query Aurora TV's lock state without granting Aurora TV
 * {@code INTERNET} permission or any network access. Outbound state broadcasts target the bridge's
 * manifest receiver explicitly with {@link Intent#FLAG_INCLUDE_STOPPED_PACKAGES} so Aurora TV can
 * automatically resurrect the bridge even after an LMKD kill or a manual Force Stop.
 */
public final class LockBridgeReceiver extends BroadcastReceiver {
    static final String ACTION_BRIDGE_LOCK = "com.gathin.tvhome.action.BRIDGE_LOCK";
    static final String ACTION_BRIDGE_UNLOCK = "com.gathin.tvhome.action.BRIDGE_UNLOCK";
    static final String ACTION_BRIDGE_QUERY_STATE = "com.gathin.tvhome.action.BRIDGE_QUERY_STATE";
    static final String ACTION_LOCK_STATE_CHANGED = "com.gathin.tvhome.action.LOCK_STATE_CHANGED";
    static final String EXTRA_LOCKED = "locked";
    static final String EXTRA_HAS_PIN = "has_pin";

    enum Command {
        NONE,
        LOCK,
        UNLOCK,
        QUERY_STATE
    }

    static Command parseCommand(String action) {
        if (ACTION_BRIDGE_LOCK.equals(action)) return Command.LOCK;
        if (ACTION_BRIDGE_UNLOCK.equals(action)) return Command.UNLOCK;
        if (ACTION_BRIDGE_QUERY_STATE.equals(action)) return Command.QUERY_STATE;
        return Command.NONE;
    }

    static String bridgePackage(String appPackage) {
        if (appPackage == null || appPackage.isEmpty()) return "";
        return appPackage + ".bridge";
    }

    static String bridgeReceiverClass(String appPackage) {
        String pkg = bridgePackage(appPackage);
        if (pkg.isEmpty()) return "";
        return pkg + ".LockStateReceiver";
    }

    static String controlPermission(String appPackage) {
        if (appPackage == null || appPackage.isEmpty()) return "";
        return appPackage + ".permission.LOCK_CONTROL";
    }

    static boolean shouldBringHomeOnUnlock(boolean wasLocked) {
        return wasLocked;
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        switch (parseCommand(intent.getAction())) {
            case LOCK:
                HomeKeyService.endStockHomeVisit();
                if (TvLock.lock(context, false)) {
                    if (!HomeKeyService.requestLockScreenFromBridge()) {
                        showLockScreen(context);
                    }
                }
                broadcastState(context);
                break;
            case UNLOCK:
                boolean wasLocked = TvLock.isLocked(context);
                TvLock.unlock(context, false);
                PinLockActivity.dismissIfUnlocked();
                if (shouldBringHomeOnUnlock(wasLocked)) {
                    if (!HomeKeyService.requestHomeFromBridge()) {
                        bringHomeToFront(context);
                    }
                }
                broadcastState(context);
                break;
            case QUERY_STATE:
                broadcastState(context);
                break;
            case NONE:
            default:
                break;
        }
    }

    static void broadcastState(Context context) {
        if (context == null) return;
        try {
            String appPkg = context.getPackageName();
            if (appPkg == null || appPkg.isEmpty()) return;
            String targetPkg = bridgePackage(appPkg);
            String receiverCls = bridgeReceiverClass(appPkg);
            String permission = controlPermission(appPkg);
            Intent stateIntent = new Intent(ACTION_LOCK_STATE_CHANGED)
                    .setComponent(new ComponentName(targetPkg, receiverCls))
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    .putExtra(EXTRA_LOCKED, TvLock.isLocked(context))
                    .putExtra(EXTRA_HAS_PIN, TvLock.hasPin(context));
            context.sendBroadcast(stateIntent, permission);
        } catch (RuntimeException e) {
            LockLog.failed("sending the lock state to the bridge", e);
        }
    }

    private static void showLockScreen(Context ctx) {
        try {
            ctx.startActivity(PinLockActivity.lockIntent(ctx));
        } catch (ActivityNotFoundException | SecurityException e) {
            LockLog.failed("opening the lock screen for the bridge", e);
        }
    }

    private static void bringHomeToFront(Context ctx) {
        Intent home = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .setPackage(ctx.getPackageName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            ctx.startActivity(home);
        } catch (ActivityNotFoundException | SecurityException e) {
            LockLog.failed("opening Home after a bridge unlock", e);
        }
    }
}
