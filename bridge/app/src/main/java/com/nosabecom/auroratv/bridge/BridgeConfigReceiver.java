package com.nosabecom.auroratv.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * ADB / privileged broadcast receiver to configure, inspect, or stop the MQTT bridge.
 * Protected by {@code android.permission.WRITE_SECURE_SETTINGS}.
 */
public final class BridgeConfigReceiver extends BroadcastReceiver {

    private static final String TAG = "AuroraBridgeConfig";

    static final String ACTION_CONFIGURE = "com.nosabecom.auroratv.bridge.action.CONFIGURE";
    static final String ACTION_STATUS = "com.nosabecom.auroratv.bridge.action.STATUS";
    static final String ACTION_STOP = "com.nosabecom.auroratv.bridge.action.STOP";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }
        String action = intent.getAction();
        if (ACTION_CONFIGURE.equals(action)) {
            handleConfigure(context, intent);
        } else if (ACTION_STATUS.equals(action)) {
            handleStatus(context);
        } else if (ACTION_STOP.equals(action)) {
            handleStop(context);
        }
    }

    private static void handleConfigure(Context context, Intent intent) {
        BridgeConfig existing = BridgeConfig.load(context);
        String hosts = stringExtra(intent, BridgeConfig.KEY_BROKER_HOSTS);
        if (hosts == null) {
            hosts = stringExtra(intent, BridgeConfig.KEY_BROKER_HOST);
        }
        Integer port = intent.hasExtra(BridgeConfig.KEY_BROKER_PORT)
                ? intent.getIntExtra(BridgeConfig.KEY_BROKER_PORT, existing.brokerPort)
                : null;
        Boolean enabled = intent.hasExtra(BridgeConfig.KEY_ENABLED)
                ? intent.getBooleanExtra(BridgeConfig.KEY_ENABLED, existing.enabled)
                : null;
        BridgeConfig updated = existing.withUpdates(
                hosts,
                port,
                stringExtra(intent, BridgeConfig.KEY_USERNAME),
                stringExtra(intent, BridgeConfig.KEY_PASSWORD),
                stringExtra(intent, BridgeConfig.KEY_TOPIC_PREFIX),
                enabled);

        BridgeConfig.save(context, updated);
        Log.i(TAG, "Updated bridge configuration: " + updated.summary());

        if (updated.isActive()) {
            BridgeWatchdogJobService.ensureScheduled(context);
            BridgeService.startOrReload(context);
        } else {
            BridgeService.requestStop(context);
        }
    }

    /** Null when the extra is omitted; an extra sent without a value ({@code --esn}) counts as empty. */
    private static String stringExtra(Intent intent, String key) {
        if (!intent.hasExtra(key)) {
            return null;
        }
        String value = intent.getStringExtra(key);
        return value == null ? "" : value;
    }

    private static void handleStatus(Context context) {
        BridgeConfig config = BridgeConfig.load(context);
        BridgeService instance = BridgeService.getActiveInstance();
        if (instance != null) {
            instance.logStatus();
            if (config.isActive()) {
                BridgeWatchdogJobService.ensureScheduled(context);
                BridgeService.requestStatusRefresh(context);
            }
        } else {
            Log.i(TAG, "Status: stopped | " + config.summary());
            if (config.isActive()) {
                Log.i(TAG, "Bridge is enabled but stopped; starting service");
                BridgeWatchdogJobService.ensureScheduled(context);
                BridgeService.startOrReload(context);
            }
        }
    }

    private static void handleStop(Context context) {
        BridgeConfig.setEnabled(context, false);
        Log.i(TAG, "Stopping bridge and setting enabled=false");
        BridgeService.requestStop(context);
    }
}
