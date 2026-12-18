package com.nosabecom.auroratv.bridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * IPC contract with Aurora TV (com.nosabecom.auroratv).
 */
final class LockIpc {

    private static final String TAG = "AuroraBridgeIpc";

    static final String AURORA_PACKAGE = "com.nosabecom.auroratv";
    static final String AURORA_RECEIVER_CLASS = "com.gathin.tvhome.LockBridgeReceiver";

    static final String PERMISSION_LOCK_CONTROL = "com.nosabecom.auroratv.permission.LOCK_CONTROL";

    static final String ACTION_BRIDGE_LOCK = "com.gathin.tvhome.action.BRIDGE_LOCK";
    static final String ACTION_BRIDGE_UNLOCK = "com.gathin.tvhome.action.BRIDGE_UNLOCK";
    static final String ACTION_BRIDGE_QUERY_STATE = "com.gathin.tvhome.action.BRIDGE_QUERY_STATE";

    static final String ACTION_LOCK_STATE_CHANGED = "com.gathin.tvhome.action.LOCK_STATE_CHANGED";
    static final String EXTRA_LOCKED = "locked";
    static final String EXTRA_HAS_PIN = "has_pin";

    private LockIpc() {
    }

    static void sendLock(Context context) {
        sendToAurora(context, ACTION_BRIDGE_LOCK);
    }

    static void sendUnlock(Context context) {
        sendToAurora(context, ACTION_BRIDGE_UNLOCK);
    }

    static void sendQueryState(Context context) {
        sendToAurora(context, ACTION_BRIDGE_QUERY_STATE);
    }

    private static void sendToAurora(Context context, String action) {
        Intent intent = new Intent(action);
        intent.setComponent(new ComponentName(AURORA_PACKAGE, AURORA_RECEIVER_CLASS));
        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        try {
            context.sendBroadcast(intent, PERMISSION_LOCK_CONTROL);
            Log.i(TAG, "Sent " + action + " to " + AURORA_PACKAGE);
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to send " + action + " to " + AURORA_PACKAGE, e);
        }
    }
}
