package com.nosabecom.auroratv.bridge;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Foreground service maintaining a persistent outbound MQTT 3.1.1 connection to the broker
 * and bridging lock commands and state with Aurora TV via signature-protected broadcasts.
 */
public final class BridgeService extends Service {

    private static final String TAG = "AuroraBridgeService";

    private static final String CHANNEL_ID = "aurora_tv_bridge";
    private static final int NOTIFICATION_ID = 4101;

    static final String ACTION_START_OR_RELOAD = "com.nosabecom.auroratv.bridge.internal.START_OR_RELOAD";
    static final String ACTION_STOP_SERVICE = "com.nosabecom.auroratv.bridge.internal.STOP";
    static final String ACTION_STATUS_REFRESH = "com.nosabecom.auroratv.bridge.internal.STATUS";
    static final String ACTION_STATE_UPDATE = "com.nosabecom.auroratv.bridge.internal.STATE_UPDATE";

    private static volatile BridgeService activeInstance;

    private final Object reconnectLock = new Object();
    private final Object stateLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean networkWakePending = new AtomicBoolean(false);
    private final AtomicBoolean reloadRequested = new AtomicBoolean(false);

    private ExecutorService ioExecutor;
    private Thread workerThread;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver dynamicLockStateReceiver;
    private boolean dynamicReceiverRegistered;

    private volatile BridgeConfig activeConfig;
    private volatile MqttClient activeClient;
    private volatile String connectionStatus = "stopped";

    private boolean hasKnownState;
    private boolean lastLocked;
    private boolean lastHasPin;
    private boolean publishedStateOnCurrentConnection;
    private boolean lastPublishedLocked;

    static BridgeService getActiveInstance() {
        return activeInstance;
    }

    static void startOrReload(Context context) {
        Intent intent = new Intent(context, BridgeService.class);
        intent.setAction(ACTION_START_OR_RELOAD);
        startServiceCompat(context, intent);
    }

    static void requestStatusRefresh(Context context) {
        Intent intent = new Intent(context, BridgeService.class);
        intent.setAction(ACTION_STATUS_REFRESH);
        startServiceCompat(context, intent);
    }

    static void requestStop(Context context) {
        BridgeService instance = activeInstance;
        if (instance != null) {
            instance.initiateGracefulStop();
            return;
        }
        context.stopService(new Intent(context, BridgeService.class));
    }

    static void startWithLockState(Context context, boolean locked, boolean hasPin) {
        Intent intent = new Intent(context, BridgeService.class);
        intent.setAction(ACTION_STATE_UPDATE);
        intent.putExtra(LockIpc.EXTRA_LOCKED, locked);
        intent.putExtra(LockIpc.EXTRA_HAS_PIN, hasPin);
        startServiceCompat(context, intent);
    }

    private static void startServiceCompat(Context context, Intent intent) {
        try {
            context.startForegroundService(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not start foreground service for " + intent.getAction(), e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "aurora-bridge-io");
            t.setDaemon(true);
            return t;
        });
        ensureNotificationChannel();
        registerDynamicLockStateReceiver();
        registerNetworkCallback();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START_OR_RELOAD;
        BridgeConfig config = BridgeConfig.load(this);

        if (ACTION_STOP_SERVICE.equals(action)) {
            startForegroundWithText(getString(R.string.notification_disconnected));
            initiateGracefulStop();
            return START_NOT_STICKY;
        }

        if (!config.isActive()) {
            Log.i(TAG, "Bridge disabled or unconfigured (" + config.summary() + "); stopping service");
            startForegroundWithText(getString(R.string.notification_disconnected));
            initiateGracefulStop();
            return START_NOT_STICKY;
        }

        activeConfig = config;
        startForegroundWithText(statusNotificationText());

        if (ACTION_STATE_UPDATE.equals(action) && intent != null && intent.hasExtra(LockIpc.EXTRA_LOCKED)) {
            handleLockStateChanged(
                    intent.getBooleanExtra(LockIpc.EXTRA_LOCKED, false),
                    intent.getBooleanExtra(LockIpc.EXTRA_HAS_PIN, false));
        }

        if (ACTION_STATUS_REFRESH.equals(action)) {
            logStatus();
        }

        if (running.compareAndSet(false, true)) {
            startWorkerLoop();
        } else if (ACTION_START_OR_RELOAD.equals(action)) {
            reloadRequested.set(true);
            MqttClient client = activeClient;
            if (client != null) {
                ioExecutor.execute(client::disconnectGracefully);
            }
            wakeWorker();
        } else if (ACTION_STATUS_REFRESH.equals(action)) {
            wakeWorker();
        }

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running.set(false);
        activeInstance = null;
        connectionStatus = "stopped";
        unregisterNetworkCallback();
        unregisterDynamicLockStateReceiver();

        MqttClient client = activeClient;
        activeClient = null;
        if (client != null) {
            if (ioExecutor != null && !ioExecutor.isShutdown()) {
                ioExecutor.execute(client::disconnectGracefully);
            } else {
                client.forceClose();
            }
        }
        wakeWorker();
        if (workerThread != null) {
            workerThread.interrupt();
            workerThread = null;
        }
        if (ioExecutor != null) {
            ioExecutor.shutdown();
            ioExecutor = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    void handleLockStateChanged(boolean locked, boolean hasPin) {
        boolean shouldPublish;
        synchronized (stateLock) {
            hasKnownState = true;
            lastLocked = locked;
            lastHasPin = hasPin;
            shouldPublish = !publishedStateOnCurrentConnection || lastPublishedLocked != locked;
        }
        Log.i(TAG, "Lock state update: locked=" + locked + " has_pin=" + hasPin
                + (shouldPublish ? " (publishing)" : " (duplicate skipped)"));
        if (shouldPublish) {
            publishCurrentStateAsync(false);
        }
    }

    void logStatus() {
        BridgeConfig cfg = activeConfig != null ? activeConfig : BridgeConfig.load(this);
        String stateText;
        synchronized (stateLock) {
            stateText = hasKnownState
                    ? (BridgeConfig.statePayload(lastLocked) + " (has_pin=" + lastHasPin + ")")
                    : "unknown";
        }
        Log.i(TAG, "Status: " + connectionStatus + " | lock=" + stateText + " | " + cfg.summary());
        updateNotification(statusNotificationText());
    }

    private void initiateGracefulStop() {
        running.set(false);
        connectionStatus = "stopping";
        MqttClient client = activeClient;
        activeClient = null;
        wakeWorker();
        if (client != null && ioExecutor != null && !ioExecutor.isShutdown()) {
            ioExecutor.execute(() -> {
                client.disconnectGracefully();
                stopSelf();
            });
        } else {
            stopSelf();
        }
    }

    private void startWorkerLoop() {
        workerThread = new Thread(this::runReconnectLoop, "aurora-bridge-mqtt");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    private void runReconnectLoop() {
        long backoffMs = MqttClient.MIN_BACKOFF_MS;
        while (running.get()) {
            BridgeConfig cfg = BridgeConfig.load(this);
            activeConfig = cfg;
            if (!cfg.isActive()) {
                Log.i(TAG, "Bridge no longer active; exiting reconnect loop");
                break;
            }

            reloadRequested.set(false);
            networkWakePending.set(false);
            connectionStatus = "connecting";
            updateNotification(getString(R.string.notification_connecting));

            MqttClient.Options opts = new MqttClient.Options(
                    cfg.brokerHost,
                    cfg.brokerPort,
                    BridgeConfig.DEFAULT_CLIENT_ID,
                    cfg.username,
                    cfg.password,
                    cfg.availabilityTopic(),
                    BridgeConfig.AVAILABILITY_OFFLINE,
                    MqttClient.DEFAULT_KEEP_ALIVE_SECONDS,
                    MqttClient.DEFAULT_CONNECT_TIMEOUT_MS,
                    cfg.commandTopic());

            MqttClient client = new MqttClient(opts, new MqttClient.Listener() {
                @Override
                public void onConnected() {
                    connectionStatus = "connected";
                    Log.i(TAG, "Connected to MQTT broker " + cfg.brokerHost + ":" + cfg.brokerPort);
                    updateNotification(getString(R.string.notification_connected));
                    onMqttConnected(cfg);
                }

                @Override
                public void onMessage(String topic, String payload) {
                    onMqttMessage(cfg, topic, payload);
                }

                @Override
                public void onDisconnected(Throwable cause) {
                    if (cause != null) {
                        Log.w(TAG, "Disconnected from MQTT broker: " + cause.getMessage());
                    } else {
                        Log.i(TAG, "Disconnected from MQTT broker");
                    }
                    if (running.get()) {
                        connectionStatus = "disconnected";
                        updateNotification(getString(R.string.notification_disconnected));
                    }
                }
            });

            activeClient = client;
            boolean connectedAtLeastOnce = false;
            try {
                client.connectAndRun();
                connectedAtLeastOnce = true;
            } catch (IOException e) {
                Log.w(TAG, "MQTT connection failed (" + cfg.brokerHost + ":" + cfg.brokerPort + "): " + e.getMessage());
            } catch (RuntimeException e) {
                Log.e(TAG, "Unexpected MQTT loop error", e);
            } finally {
                if (activeClient == client) {
                    activeClient = null;
                }
            }

            if (!running.get()) {
                break;
            }

            if (connectedAtLeastOnce || reloadRequested.get() || networkWakePending.get()) {
                backoffMs = MqttClient.MIN_BACKOFF_MS;
            }

            if (reloadRequested.get()) {
                continue;
            }

            connectionStatus = "disconnected";
            updateNotification(getString(R.string.notification_disconnected));
            Log.i(TAG, "Reconnecting to MQTT broker in " + (backoffMs / 1000L) + "s");

            synchronized (reconnectLock) {
                if (running.get() && !reloadRequested.get() && !networkWakePending.get()) {
                    try {
                        reconnectLock.wait(backoffMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            backoffMs = networkWakePending.get()
                    ? MqttClient.MIN_BACKOFF_MS
                    : MqttClient.nextBackoffMs(backoffMs);
        }
        stopSelf();
    }

    private void onMqttConnected(BridgeConfig cfg) {
        synchronized (stateLock) {
            publishedStateOnCurrentConnection = false;
        }
        ioExecutor.execute(() -> {
            MqttClient client = activeClient;
            if (client == null || !client.isConnected()) {
                return;
            }
            try {
                client.publish(BridgeConfig.DISCOVERY_TOPIC, cfg.buildDiscoveryJson(), true);
                client.publish(cfg.availabilityTopic(), BridgeConfig.AVAILABILITY_ONLINE, true);
                publishKnownStateIfPresent(client, cfg, true);
                LockIpc.sendQueryState(this);
            } catch (IOException e) {
                Log.w(TAG, "Failed to publish initial MQTT state: " + e.getMessage());
                client.forceClose();
            }
        });
    }

    private void onMqttMessage(BridgeConfig cfg, String topic, String payload) {
        if (!cfg.commandTopic().equals(topic)) {
            return;
        }
        BridgeConfig.Command cmd = BridgeConfig.parseCommand(payload);
        if (cmd == null) {
            Log.w(TAG, "Ignoring unrecognized command on " + topic + ": " + payload);
            return;
        }
        if (cmd == BridgeConfig.Command.LOCK) {
            LockIpc.sendLock(this);
        } else {
            LockIpc.sendUnlock(this);
        }
    }

    private void publishCurrentStateAsync(boolean force) {
        ExecutorService exec = ioExecutor;
        if (exec == null || exec.isShutdown()) {
            return;
        }
        exec.execute(() -> {
            MqttClient client = activeClient;
            BridgeConfig cfg = activeConfig;
            if (client == null || cfg == null || !client.isConnected()) {
                return;
            }
            try {
                publishKnownStateIfPresent(client, cfg, force);
            } catch (IOException e) {
                Log.w(TAG, "Failed to publish lock state: " + e.getMessage());
            }
        });
    }

    private void publishKnownStateIfPresent(MqttClient client, BridgeConfig cfg, boolean force) throws IOException {
        boolean locked;
        synchronized (stateLock) {
            if (!hasKnownState) {
                return;
            }
            if (!force && publishedStateOnCurrentConnection && lastPublishedLocked == lastLocked) {
                return;
            }
            locked = lastLocked;
            publishedStateOnCurrentConnection = true;
            lastPublishedLocked = locked;
        }
        client.publish(cfg.stateTopic(), BridgeConfig.statePayload(locked), true);
    }

    private void wakeWorker() {
        synchronized (reconnectLock) {
            reconnectLock.notifyAll();
        }
    }

    private void registerDynamicLockStateReceiver() {
        if (dynamicReceiverRegistered) {
            return;
        }
        dynamicLockStateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || !LockIpc.ACTION_LOCK_STATE_CHANGED.equals(intent.getAction())) {
                    return;
                }
                if (!intent.hasExtra(LockIpc.EXTRA_LOCKED)) {
                    return;
                }
                handleLockStateChanged(
                        intent.getBooleanExtra(LockIpc.EXTRA_LOCKED, false),
                        intent.getBooleanExtra(LockIpc.EXTRA_HAS_PIN, false));
            }
        };
        IntentFilter filter = new IntentFilter(LockIpc.ACTION_LOCK_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                    dynamicLockStateReceiver,
                    filter,
                    LockIpc.PERMISSION_LOCK_CONTROL,
                    null,
                    Context.RECEIVER_EXPORTED);
        } else {
            registerReceiverPreTiramisu(dynamicLockStateReceiver, filter);
        }
        dynamicReceiverRegistered = true;
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerReceiverPreTiramisu(BroadcastReceiver receiver, IntentFilter filter) {
        registerReceiver(receiver, filter, LockIpc.PERMISSION_LOCK_CONTROL, null);
    }

    private void unregisterDynamicLockStateReceiver() {
        if (dynamicReceiverRegistered && dynamicLockStateReceiver != null) {
            try {
                unregisterReceiver(dynamicLockStateReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            dynamicReceiverRegistered = false;
            dynamicLockStateReceiver = null;
        }
    }

    private void registerNetworkCallback() {
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivityManager == null) {
            return;
        }
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                if (running.get() && (activeClient == null || !activeClient.isConnected())) {
                    Log.i(TAG, "Network available; triggering immediate MQTT reconnect");
                    networkWakePending.set(true);
                    wakeWorker();
                }
            }
        };
        try {
            connectivityManager.registerNetworkCallback(new NetworkRequest.Builder().build(), networkCallback);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to register network callback", e);
            networkCallback = null;
        }
    }

    private void unregisterNetworkCallback() {
        if (connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (IllegalArgumentException ignored) {
            }
            networkCallback = null;
        }
    }

    private void ensureNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notification_channel_description));
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void startForegroundWithText(String text) {
        Notification notification = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification(String text) {
        if (activeInstance != this || !running.get()) {
            return;
        }
        try {
            startForegroundWithText(text);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to update foreground notification", e);
        }
    }

    private String statusNotificationText() {
        if ("connected".equals(connectionStatus)) {
            return getString(R.string.notification_connected);
        }
        if ("connecting".equals(connectionStatus)) {
            return getString(R.string.notification_connecting);
        }
        return getString(R.string.notification_disconnected);
    }
}
