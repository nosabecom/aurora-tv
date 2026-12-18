package com.nosabecom.auroratv.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Receives live lock state broadcasts from Aurora TV and forwards them to {@link BridgeService}.
 * Protected by the signature-level permission {@code com.nosabecom.auroratv.permission.LOCK_CONTROL}.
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

        BridgeService instance = BridgeService.getActiveInstance();
        if (instance != null) {
            instance.handleLockStateChanged(locked, hasPin);
            return;
        }

        if (BridgeConfig.load(context).isActive()) {
            BridgeService.startWithLockState(context, locked, hasPin);
        }
    }
}
