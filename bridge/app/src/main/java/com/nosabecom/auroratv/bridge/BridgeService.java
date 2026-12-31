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
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Resilient foreground service maintaining a persistent outbound MQTT 3.1.1 connection
 * with explicitly configured multi-host failover (e.g., static LAN IP / DHCP reservation
 * and Tailscale IP / MagicDNS), VPN-aware network monitoring, wake/doze probing,
 * Home Assistant birth republishing, and JobScheduler watchdog.
 */
public final class BridgeService extends Service {

    private static final String TAG = "AuroraBridgeService";

    private static final String CHANNEL_ID = "aurora_tv_bridge";
    private static final int NOTIFICATION_ID = 4101;
    private static final long INITIAL_STATE_RETRY_DELAY_MS = 5_000L;

    enum IncomingAction {
        NONE,
        HA_BIRTH,
        LOCK,
        UNLOCK
    }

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

    private ScheduledExecutorService ioExecutor;
    private Thread workerThread;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver dynamicLockStateReceiver;
    private boolean dynamicReceiverRegistered;
    private BroadcastReceiver powerWakeReceiver;
    private boolean powerReceiverRegistered;

    private volatile BridgeConfig activeConfig;
    private volatile MqttClient activeClient;
    private volatile String activeHost = "";
    private volatile String lastWorkingHost = "";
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
        BridgeWatchdogJobService.cancelAll(context);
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
            Log.w(TAG, "Could not start foreground service for " + intent.getAction() + "; scheduling watchdog kick", e);
            BridgeWatchdogJobService.scheduleImmediateKick(context);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        ioExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "aurora-bridge-io");
            t.setDaemon(true);
            return t;
        });
        ensureNotificationChannel();
        registerDynamicLockStateReceiver();
        registerPowerWakeReceiver();
        registerNetworkCallback();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START_OR_RELOAD;
        BridgeConfig config = BridgeConfig.load(this);

        if (ACTION_STOP_SERVICE.equals(action)) {
            BridgeWatchdogJobService.cancelAll(this);
            startForegroundWithText(getString(R.string.notification_disconnected));
            initiateGracefulStop();
            return START_NOT_STICKY;
        }

        if (!config.isActive()) {
            Log.i(TAG, "Bridge disabled or unconfigured (" + config.summary() + "); stopping service");
            BridgeWatchdogJobService.cancelAll(this);
            startForegroundWithText(getString(R.string.notification_disconnected));
            initiateGracefulStop();
            return START_NOT_STICKY;
        }

        activeConfig = config;
        BridgeWatchdogJobService.ensureScheduled(this);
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
            lastWorkingHost = "";
            MqttClient client = activeClient;
            if (client != null && ioExecutor != null && !ioExecutor.isShutdown()) {
                // The primary host is what the worker tries first after a reload.
                ioExecutor.execute(() -> client.disconnectForReload(
                        config.primaryBrokerHost(), config.brokerPort, config.availabilityTopic()));
            }
            wakeWorker();
        } else if (ACTION_STATUS_REFRESH.equals(action)) {
            MqttClient client = activeClient;
            if (client != null && client.isConnected()) {
                client.pingNow();
            } else {
                networkWakePending.set(true);
                wakeWorker();
            }
        }

        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (BridgeConfig.load(this).isActive()) {
            BridgeWatchdogJobService.ensureScheduled(this);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running.set(false);
        activeInstance = null;
        connectionStatus = "stopped";
        activeHost = "";
        unregisterNetworkCallback();
        unregisterPowerWakeReceiver();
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

    void ensureConnectedSoon() {
        if (!running.get()) {
            return;
        }
        MqttClient client = activeClient;
        if (client == null || !client.isConnected()) {
            Log.i(TAG, "Heartbeat from Aurora TV while disconnected; triggering immediate reconnect");
            networkWakePending.set(true);
            wakeWorker();
        }
    }

    void onWatchdogTick() {
        if (!running.get()) {
            return;
        }
        MqttClient client = activeClient;
        if (client != null && client.isConnected()) {
            client.pingNow();
            boolean stateKnown;
            synchronized (stateLock) {
                stateKnown = hasKnownState;
            }
            if (!stateKnown) {
                LockIpc.sendQueryState(this);
            }
        } else {
            Log.i(TAG, "Watchdog tick: disconnected; triggering immediate reconnect");
            networkWakePending.set(true);
            wakeWorker();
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
        String activeText = activeHost.isEmpty() ? "<none>" : activeHost;
        Log.i(TAG, "Status: " + connectionStatus
                + " | active_host=" + activeText
                + " | lock=" + stateText
                + " | " + cfg.summary());
        updateNotification(statusNotificationText());
    }

    private void initiateGracefulStop() {
        running.set(false);
        connectionStatus = "stopping";
        activeHost = "";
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

            List<String> candidates = new ArrayList<>(cfg.candidateHosts(lastWorkingHost));
            boolean roundConnected = false;

            for (String host : candidates) {
                if (!running.get() || reloadRequested.get()) {
                    break;
                }
                if (attemptHostConnection(cfg, host)) {
                    roundConnected = true;
                    break;
                }
            }

            if (!running.get()) {
                break;
            }

            if (roundConnected || reloadRequested.get() || networkWakePending.get()) {
                backoffMs = MqttClient.MIN_BACKOFF_MS;
            }

            if (reloadRequested.get()) {
                continue;
            }

            if (!roundConnected) {
                // Re-evaluate configured priority order (e.g. primary LAN first) on next round.
                lastWorkingHost = "";
            }

            activeHost = "";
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

    private boolean attemptHostConnection(BridgeConfig cfg, String host) {
        activeHost = host;
        connectionStatus = "connecting";
        updateNotification(getString(R.string.notification_connecting_host, host));

        AtomicBoolean connectedThisAttempt = new AtomicBoolean(false);
        MqttClient.Options opts = new MqttClient.Options(
                host,
                cfg.brokerPort,
                BridgeConfig.DEFAULT_CLIENT_ID,
                cfg.username,
                cfg.password,
                cfg.availabilityTopic(),
                BridgeConfig.AVAILABILITY_OFFLINE,
                MqttClient.DEFAULT_KEEP_ALIVE_SECONDS,
                MqttClient.DEFAULT_CONNECT_TIMEOUT_MS,
                Collections.singletonList(cfg.commandTopic()),
                Collections.singletonList(BridgeConfig.HA_STATUS_TOPIC));

        MqttClient client = new MqttClient(opts, new MqttClient.Listener() {
            @Override
            public void onConnected() {
                connectedThisAttempt.set(true);
                activeHost = host;
                lastWorkingHost = host;
                connectionStatus = "connected";
                Log.i(TAG, "Connected to MQTT broker " + host + ":" + cfg.brokerPort);
                updateNotification(getString(R.string.notification_connected_host, host));
                onMqttConnected(cfg);
            }

            @Override
            public void onMessage(String topic, String payload) {
                onMqttMessage(cfg, topic, payload, false);
            }

            @Override
            public void onMessage(String topic, String payload, boolean retain) {
                onMqttMessage(cfg, topic, payload, retain);
            }

            @Override
            public void onOptionalSubscriptionRejected(String topic) {
                Log.w(TAG, "MQTT broker rejected optional subscription to " + topic
                        + "; lock control still works, but Home Assistant restarts will not trigger a republish");
            }

            @Override
            public void onDisconnected(Throwable cause) {
                if (cause != null) {
                    Log.w(TAG, "Disconnected from MQTT broker (" + host + "): " + cause.getMessage());
                } else {
                    Log.i(TAG, "Disconnected from MQTT broker (" + host + ")");
                }
                if (running.get()) {
                    activeHost = "";
                    connectionStatus = "disconnected";
                    updateNotification(getString(R.string.notification_disconnected));
                }
            }
        });

        activeClient = client;
        try {
            client.connectAndRun();
        } catch (IOException e) {
            Log.w(TAG, "MQTT connection failed (" + host + ":" + cfg.brokerPort + "): " + e.getMessage());
        } catch (RuntimeException e) {
            Log.e(TAG, "Unexpected MQTT loop error (" + host + ")", e);
        } finally {
            if (activeClient == client) {
                activeClient = null;
            }
        }
        return connectedThisAttempt.get();
    }

    private void onMqttConnected(BridgeConfig cfg) {
        synchronized (stateLock) {
            publishedStateOnCurrentConnection = false;
        }
        publishBootstrapAndQueryState(cfg);
        ScheduledExecutorService exec = ioExecutor;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.schedule(() -> {
                    boolean known;
                    synchronized (stateLock) {
                        known = hasKnownState;
                    }
                    if (!known && running.get()) {
                        Log.i(TAG, "Lock state still unknown after connect; re-querying Aurora TV");
                        LockIpc.sendQueryState(this);
                    }
                }, INITIAL_STATE_RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void publishBootstrapAndQueryState(BridgeConfig cfg) {
        ScheduledExecutorService exec = ioExecutor;
        if (exec == null || exec.isShutdown()) {
            return;
        }
        exec.execute(() -> {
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

    static IncomingAction classifyIncomingMessage(
            BridgeConfig cfg, String topic, String payload, boolean retain) {
        if (BridgeConfig.HA_STATUS_TOPIC.equals(topic)) {
            if (!retain && BridgeConfig.isHaStatusOnline(payload)) {
                return IncomingAction.HA_BIRTH;
            }
            return IncomingAction.NONE;
        }
        if (!cfg.commandTopic().equals(topic)) {
            return IncomingAction.NONE;
        }
        if (retain) {
            Log.w(TAG, "Ignoring retained command on " + topic + ": " + payload);
            return IncomingAction.NONE;
        }
        BridgeConfig.Command cmd = BridgeConfig.parseCommand(payload);
        if (cmd == null) {
            Log.w(TAG, "Ignoring unrecognized command on " + topic + ": " + payload);
            return IncomingAction.NONE;
        }
        return cmd == BridgeConfig.Command.LOCK ? IncomingAction.LOCK : IncomingAction.UNLOCK;
    }

    private void onMqttMessage(BridgeConfig cfg, String topic, String payload, boolean retain) {
        IncomingAction action = classifyIncomingMessage(cfg, topic, payload, retain);
        switch (action) {
            case HA_BIRTH:
                Log.i(TAG, "Home Assistant birth message received; republishing discovery and lock state");
                publishBootstrapAndQueryState(cfg);
                break;
            case LOCK:
                LockIpc.sendLock(this);
                break;
            case UNLOCK:
                LockIpc.sendUnlock(this);
                break;
            case NONE:
            default:
                break;
        }
    }

    private void publishCurrentStateAsync(boolean force) {
        ScheduledExecutorService exec = ioExecutor;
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

    private void probeOrReconnect(String reason) {
        if (!running.get()) {
            return;
        }
        MqttClient client = activeClient;
        if (client != null && client.isConnected()) {
            Log.i(TAG, reason + "; probing active MQTT connection");
            client.pingNow();
        } else {
            Log.i(TAG, reason + "; triggering immediate MQTT reconnect");
            networkWakePending.set(true);
            wakeWorker();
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
            registerReceiverPreTiramisu(dynamicLockStateReceiver, filter, LockIpc.PERMISSION_LOCK_CONTROL);
        }
        dynamicReceiverRegistered = true;
    }

    private void registerPowerWakeReceiver() {
        if (powerReceiverRegistered) {
            return;
        }
        powerWakeReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) {
                    return;
                }
                String action = intent.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(action)
                        || Intent.ACTION_DREAMING_STOPPED.equals(action)
                        || PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED.equals(action)) {
                    probeOrReconnect("Power/wake event (" + action + ")");
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_DREAMING_STOPPED);
        filter.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(powerWakeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiverPreTiramisu(powerWakeReceiver, filter, null);
        }
        powerReceiverRegistered = true;
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerReceiverPreTiramisu(BroadcastReceiver receiver, IntentFilter filter, String permission) {
        if (permission != null) {
            registerReceiver(receiver, filter, permission, null);
        } else {
            registerReceiver(receiver, filter);
        }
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

    private void unregisterPowerWakeReceiver() {
        if (powerReceiverRegistered && powerWakeReceiver != null) {
            try {
                unregisterReceiver(powerWakeReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            powerReceiverRegistered = false;
            powerWakeReceiver = null;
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
                lastWorkingHost = "";
                if (running.get() && (activeClient == null || !activeClient.isConnected())) {
                    Log.i(TAG, "Network available; triggering immediate MQTT reconnect");
                    networkWakePending.set(true);
                    wakeWorker();
                }
            }

            @Override
            public void onLost(Network network) {
                probeOrReconnect("Network lost");
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                if (running.get() && (activeClient == null || !activeClient.isConnected())) {
                    networkWakePending.set(true);
                    wakeWorker();
                }
            }
        };
        try {
            // Remove NOT_VPN so both Wi-Fi/Ethernet and Tailscale VPN transitions trigger callbacks.
            NetworkRequest request = new NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            connectivityManager.registerNetworkCallback(request, networkCallback);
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
        String host = activeHost;
        if ("connected".equals(connectionStatus)) {
            return host.isEmpty()
                    ? getString(R.string.notification_connected)
                    : getString(R.string.notification_connected_host, host);
        }
        if ("connecting".equals(connectionStatus)) {
            return host.isEmpty()
                    ? getString(R.string.notification_connecting)
                    : getString(R.string.notification_connecting_host, host);
        }
        return getString(R.string.notification_disconnected);
    }
}
