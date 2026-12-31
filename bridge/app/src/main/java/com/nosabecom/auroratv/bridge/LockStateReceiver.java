package com.nosabecom.auroratv.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Receives live lock state broadcasts and periodic self-heal heartbeats from Aurora TV and
 * forwards them to {@link BridgeService}. Protected by the signature-level permission
 * {@code com.nosabecom.auroratv.permission.LOCK_CONTROL}.
 *
 * Because Aurora TV targets this manifest receiver explicitly with
 * {@link Intent#FLAG_INCLUDE_STOPPED_PACKAGES}, receiving a broadcast also resurrects the bridge
 * and re-arms its persisted {@link BridgeWatchdogJobService} after an LMKD kill or Force Stop.
 */
public final class LockStateReceiver extends BroadcastReceiver {

    private static final String TAG = "AuroraBridgeStateRx";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !LockIpc.ACTION_LOCK_STATE_CHANGED.equals(intent.getAction())) {
            return;
        }
        if (!intent.hasExtra(LockIpc.EXTRA_LOCKED)) {
            Log.w(TAG, "Ignoring LOCK_STATE_CHANGED without 'locked' extra");
            return;
        }
        boolean locked = intent.getBooleanExtra(LockIpc.EXTRA_LOCKED, false);
        boolean hasPin = intent.getBooleanExtra(LockIpc.EXTRA_HAS_PIN, false);

        BridgeConfig config = BridgeConfig.load(context);
        if (config.isActive()) {
            BridgeWatchdogJobService.ensureScheduled(context);
        }

        BridgeService instance = BridgeService.getActiveInstance();
        if (instance != null) {
            instance.handleLockStateChanged(locked, hasPin);
            if (config.isActive()) {
                instance.ensureConnectedSoon();
            }
            return;
        }

        if (config.isActive()) {
            Log.i(TAG, "Resurrecting BridgeService from Aurora TV lock state broadcast");
            BridgeService.startWithLockState(context, locked, hasPin);
        }
    }
}
