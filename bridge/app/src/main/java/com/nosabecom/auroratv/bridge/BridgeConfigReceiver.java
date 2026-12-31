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
        boolean hasHostExtra = intent.hasExtra(BridgeConfig.KEY_BROKER_HOSTS)
                || intent.hasExtra(BridgeConfig.KEY_BROKER_HOST);
        BridgeConfig updated;
        if (hasHostExtra) {
            String host = intent.hasExtra(BridgeConfig.KEY_BROKER_HOSTS)
                    ? intent.getStringExtra(BridgeConfig.KEY_BROKER_HOSTS)
                    : intent.getStringExtra(BridgeConfig.KEY_BROKER_HOST);
            int port = intent.hasExtra(BridgeConfig.KEY_BROKER_PORT)
                    ? intent.getIntExtra(BridgeConfig.KEY_BROKER_PORT, BridgeConfig.DEFAULT_PORT)
                    : BridgeConfig.DEFAULT_PORT;
            String username = intent.hasExtra(BridgeConfig.KEY_USERNAME)
                    ? intent.getStringExtra(BridgeConfig.KEY_USERNAME)
                    : "";
            String password = intent.hasExtra(BridgeConfig.KEY_PASSWORD)
                    ? intent.getStringExtra(BridgeConfig.KEY_PASSWORD)
                    : "";
            String prefix = intent.hasExtra(BridgeConfig.KEY_TOPIC_PREFIX)
                    ? intent.getStringExtra(BridgeConfig.KEY_TOPIC_PREFIX)
                    : BridgeConfig.DEFAULT_TOPIC_PREFIX;
            boolean enabled = !intent.hasExtra(BridgeConfig.KEY_ENABLED)
                    || intent.getBooleanExtra(BridgeConfig.KEY_ENABLED, true);
            updated = new BridgeConfig(host, port, username, password, prefix, enabled);
        } else {
            int port = intent.hasExtra(BridgeConfig.KEY_BROKER_PORT)
                    ? intent.getIntExtra(BridgeConfig.KEY_BROKER_PORT, existing.brokerPort)
                    : existing.brokerPort;
            String username = intent.hasExtra(BridgeConfig.KEY_USERNAME)
                    ? intent.getStringExtra(BridgeConfig.KEY_USERNAME)
                    : existing.username;
            String password = intent.hasExtra(BridgeConfig.KEY_PASSWORD)
                    ? intent.getStringExtra(BridgeConfig.KEY_PASSWORD)
                    : existing.password;
            String prefix = intent.hasExtra(BridgeConfig.KEY_TOPIC_PREFIX)
                    ? intent.getStringExtra(BridgeConfig.KEY_TOPIC_PREFIX)
                    : existing.topicPrefix;
            boolean enabled = intent.hasExtra(BridgeConfig.KEY_ENABLED)
                    ? intent.getBooleanExtra(BridgeConfig.KEY_ENABLED, existing.enabled)
                    : existing.enabled;
            updated = new BridgeConfig(existing.brokerHost, port, username, password, prefix, enabled);
        }

        BridgeConfig.save(context, updated);
        Log.i(TAG, "Updated bridge configuration: " + updated.summary());

        if (updated.isActive()) {
            BridgeWatchdogJobService.ensureScheduled(context);
            BridgeService.startOrReload(context);
        } else {
            BridgeService.requestStop(context);
        }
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
