package com.nosabecom.auroratv.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Starts {@link BridgeService} and schedules the persisted watchdog on boot and package upgrade
 * when configured and enabled.
 */
public final class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "AuroraBridgeBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        BridgeConfig config = BridgeConfig.load(context);
        if (!config.isActive()) {
            Log.i(TAG, "Skipping auto-start on " + action + " (" + config.summary() + ")");
            BridgeWatchdogJobService.cancelAll(context);
            return;
        }
        Log.i(TAG, "Starting BridgeService and watchdog on " + action);
        BridgeWatchdogJobService.ensureScheduled(context);
        BridgeService.startOrReload(context);
    }
}
