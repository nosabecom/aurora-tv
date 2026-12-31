package com.nosabecom.auroratv.bridge;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight, thread-safe MQTT 3.1.1 TCP client with LWT, monotonic keepalive PINGREQ/PINGRESP,
 * active socket probing ({@link #pingNow()}), multi-topic subscribe, QoS 0/1 incoming PUBLISH
 * handling (with PUBACK), and graceful offline/reload disconnect.
 */
final class MqttClient {

    static final int DEFAULT_KEEP_ALIVE_SECONDS = 60;
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 4_000;
    static final long MIN_BACKOFF_MS = 2_000L;
    static final long MAX_BACKOFF_MS = 30_000L;
    private static final long PROBE_TIMEOUT_MS = 5_000L;

    interface Listener {
        void onConnected();

        void onMessage(String topic, String payload);

        default void onMessage(String topic, String payload, boolean retain) {
            onMessage(topic, payload);
        }

        /** The broker refused an optional topic; the connection carries on without it. */
        default void onOptionalSubscriptionRejected(String topic) {
        }

        void onDisconnected(Throwable cause);
    }

    static final class Options {
        final String host;
        final int port;
        final String clientId;
        final String username;
        final String password;
        final String willTopic;
        final String willPayload;
        final int keepAliveSeconds;
        final int connectTimeoutMs;
        /** Every topic to subscribe to: the required ones first, then the optional ones. */
        final List<String> subscribeTopics;
        /** How many leading entries of {@link #subscribeTopics} the broker must accept. */
        final int requiredTopicCount;

        Options(
                String host,
                int port,
                String clientId,
                String username,
                String password,
                String willTopic,
                String willPayload,
                int keepAliveSeconds,
                int connectTimeoutMs,
                String subscribeTopic) {
            this(
                    host,
                    port,
                    clientId,
                    username,
                    password,
                    willTopic,
                    willPayload,
                    keepAliveSeconds,
                    connectTimeoutMs,
                    (subscribeTopic == null || subscribeTopic.isEmpty())
                            ? Collections.emptyList()
                            : Collections.singletonList(subscribeTopic));
        }

        Options(
                String host,
                int port,
                String clientId,
                String username,
                String password,
                String willTopic,
                String willPayload,
                int keepAliveSeconds,
                int connectTimeoutMs,
                List<String> requiredTopics) {
            this(
                    host,
                    port,
                    clientId,
                    username,
                    password,
                    willTopic,
                    willPayload,
                    keepAliveSeconds,
                    connectTimeoutMs,
                    requiredTopics,
                    Collections.emptyList());
        }

        Options(
                String host,
                int port,
                String clientId,
                String username,
                String password,
                String willTopic,
                String willPayload,
                int keepAliveSeconds,
                int connectTimeoutMs,
                List<String> requiredTopics,
                List<String> optionalTopics) {
            this.host = host;
            this.port = port;
            this.clientId = clientId;
            this.username = username;
            this.password = password;
            this.willTopic = willTopic;
            this.willPayload = willPayload;
            this.keepAliveSeconds = keepAliveSeconds;
            this.connectTimeoutMs = connectTimeoutMs;
            List<String> topics = new ArrayList<>();
            addCleanTopics(topics, requiredTopics);
            this.requiredTopicCount = topics.size();
            addCleanTopics(topics, optionalTopics);
            this.subscribeTopics = Collections.unmodifiableList(topics);
        }

        private static void addCleanTopics(List<String> target, List<String> source) {
            if (source == null) {
                return;
            }
            for (String t : source) {
                if (t != null && !t.trim().isEmpty()) {
                    target.add(t.trim());
                }
            }
        }
    }

    private final Options options;
    private final Listener listener;
    private final Object writeLock = new Object();
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger nextPacketId = new AtomicInteger(1);
    private final AtomicLong awaitingPingSinceNanos = new AtomicLong(0L);

    private volatile Socket socket;
    private volatile OutputStream outputStream;
    private volatile ScheduledExecutorService keepAliveExecutor;
    private volatile ScheduledFuture<?> keepAliveFuture;

    MqttClient(Options options, Listener listener) {
        this.options = options;
        this.listener = listener;
    }

    boolean isConnected() {
        return connected.get() && !closed.get();
    }

    /**
     * Connects, authenticates, subscribes, notifies {@link Listener#onConnected()}, and blocks
     * reading incoming packets until the connection drops or a disconnect method is called.
     */
    void connectAndRun() throws IOException {
        if (closed.get()) {
            return;
        }
        Socket s = new Socket();
        this.socket = s;
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);
        s.connect(new InetSocketAddress(options.host, options.port), options.connectTimeoutMs);
        int readTimeoutMs = Math.max(20_000, options.keepAliveSeconds * 1_500);
        s.setSoTimeout(readTimeoutMs);

        InputStream in = new BufferedInputStream(s.getInputStream());
        OutputStream out = new BufferedOutputStream(s.getOutputStream());
        this.outputStream = out;

        byte[] willBytes = options.willPayload == null
                ? new byte[0]
                : options.willPayload.getBytes(StandardCharsets.UTF_8);

        byte[] connectPkt = MqttPacket.encodeConnect(
                options.clientId,
                options.keepAliveSeconds,
                true,
                options.username,
                options.password,
                options.willTopic,
                willBytes,
                0,
                true);
        writeRaw(connectPkt);

        MqttPacket.RawPacket connAckRaw = MqttPacket.readPacket(in);
        MqttPacket.ConnAck connAck = MqttPacket.decodeConnAck(connAckRaw);
        if (connAck.returnCode != MqttPacket.CONNACK_ACCEPTED) {
            closeSocketQuietly();
            throw new IOException("MQTT broker rejected CONNECT with code " + connAck.returnCode);
        }

        List<MqttPacket.PublishMessage> earlyPublishes = new ArrayList<>();
        if (!options.subscribeTopics.isEmpty()) {
            int subId = allocatePacketId();
            writeRaw(MqttPacket.encodeSubscribe(subId, options.subscribeTopics, 1));
            MqttPacket.SubAck subAck = null;
            // Brokers may deliver retained PUBLISH packets before SUBACK; buffer and dispatch after connect.
            for (int attempts = 0; attempts < 16 && subAck == null; attempts++) {
                MqttPacket.RawPacket pkt = MqttPacket.readPacket(in);
                if (pkt.type == MqttPacket.TYPE_SUBACK) {
                    subAck = MqttPacket.decodeSubAck(pkt);
                } else if (pkt.type == MqttPacket.TYPE_PUBLISH) {
                    MqttPacket.PublishMessage msg = MqttPacket.decodePublish(pkt);
                    if (msg.qos == 1) {
                        writeRaw(MqttPacket.encodePubAck(msg.packetId));
                    }
                    earlyPublishes.add(msg);
                } else {
                    closeSocketQuietly();
                    throw new IOException("Expected SUBACK, got packet type " + pkt.type);
                }
            }
            if (subAck == null) {
                closeSocketQuietly();
                throw new IOException("Did not receive SUBACK for packet ID " + subId);
            }
            if (subAck.packetId != subId) {
                closeSocketQuietly();
                throw new IOException("SUBACK packet ID mismatch: expected " + subId + ", got " + subAck.packetId);
            }
            if (subAck.returnCodes.length < options.subscribeTopics.size()) {
                closeSocketQuietly();
                throw new IOException("MQTT broker returned incomplete SUBACK");
            }
            for (int i = 0; i < options.subscribeTopics.size(); i++) {
                if (subAck.returnCodes[i] != MqttPacket.SUBACK_FAILURE) {
                    continue;
                }
                String topic = options.subscribeTopics.get(i);
                if (i < options.requiredTopicCount) {
                    closeSocketQuietly();
                    throw new IOException("MQTT broker rejected SUBSCRIBE to " + topic);
                }
                listener.onOptionalSubscriptionRejected(topic);
            }
        }

        if (closed.get()) {
            closeSocketQuietly();
            return;
        }

        connected.set(true);
        startKeepAlive();
        listener.onConnected();

        Throwable failure = null;
        try {
            for (MqttPacket.PublishMessage msg : earlyPublishes) {
                if (closed.get()) {
                    break;
                }
                listener.onMessage(msg.topic, msg.payloadAsUtf8(), msg.retain);
            }

            while (!closed.get()) {
                MqttPacket.RawPacket pkt = MqttPacket.readPacket(in);
                switch (pkt.type) {
                    case MqttPacket.TYPE_PUBLISH: {
                        MqttPacket.PublishMessage msg = MqttPacket.decodePublish(pkt);
                        if (msg.qos == 1) {
                            writeRaw(MqttPacket.encodePubAck(msg.packetId));
                        }
                        listener.onMessage(msg.topic, msg.payloadAsUtf8(), msg.retain);
                        break;
                    }
                    case MqttPacket.TYPE_PINGRESP:
                        awaitingPingSinceNanos.set(0L);
                        break;
                    case MqttPacket.TYPE_SUBACK:
                    case MqttPacket.TYPE_PUBACK:
                        break;
                    default:
                        break;
                }
            }
            // A disconnect sets closed and writes its last packets under writeLock. Wait for it here,
            // or the finally block could close the socket before they are sent.
            synchronized (writeLock) {
                closed.get();
            }
        } catch (IOException e) {
            if (!closed.get()) {
                failure = e;
            }
        } finally {
            connected.set(false);
            stopKeepAlive();
            closeSocketQuietly();
            listener.onDisconnected(failure);
        }
    }

    void publish(String topic, String payload, boolean retain) throws IOException {
        if (!isConnected()) {
            throw new IOException("MQTT client is not connected");
        }
        writeRaw(MqttPacket.encodePublish(topic, payload, retain));
    }

    /**
     * Actively probes the current TCP connection with a PINGREQ and closes the socket quickly
     * if no PINGRESP arrives within {@link #PROBE_TIMEOUT_MS}. Used after sleep/wake or network
     * interface changes to detect half-open sockets immediately instead of waiting for keepalive.
     */
    void pingNow() {
        ScheduledExecutorService exec = keepAliveExecutor;
        if (!isConnected() || exec == null || exec.isShutdown()) {
            return;
        }
        try {
            exec.execute(() -> {
                if (!isConnected()) {
                    return;
                }
                long sentNanos = System.nanoTime();
                // Non-zero sentinel so awaitingPingSinceNanos == 0 always means "not awaiting".
                long stamp = sentNanos == 0L ? 1L : sentNanos;
                awaitingPingSinceNanos.compareAndSet(0L, stamp);
                try {
                    writeRaw(MqttPacket.encodePingReq());
                } catch (IOException e) {
                    closeSocketQuietly();
                    return;
                }
                ScheduledExecutorService currentExec = keepAliveExecutor;
                if (currentExec != null && !currentExec.isShutdown()) {
                    try {
                        currentExec.schedule(() -> {
                            long waiting = awaitingPingSinceNanos.get();
                            if (waiting != 0L && elapsedMsSince(waiting) >= PROBE_TIMEOUT_MS) {
                                closeSocketQuietly();
                            }
                        }, PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    } catch (RuntimeException ignored) {
                    }
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * Publishes the offline availability payload and sends MQTT DISCONNECT. Used for explicit stops
     * and for reloads that move to another broker or topic prefix.
     */
    void disconnectGracefully() {
        disconnect(true);
    }

    /**
     * Disconnects ahead of a reconnect with new settings. If those settings point at another broker
     * or availability topic, nothing would ever correct the retained {@code online} left behind here,
     * so it is replaced with the offline payload first.
     */
    void disconnectForReload(String nextHost, int nextPort, String nextWillTopic) {
        boolean sameDestination = options.host.equals(nextHost)
                && options.port == nextPort
                && Objects.equals(options.willTopic, nextWillTopic);
        if (sameDestination) {
            disconnectForReload();
        } else {
            disconnectGracefully();
        }
    }

    /**
     * Sends MQTT DISCONNECT without publishing an offline availability payload, so config reloads
     * can seamlessly reconnect without flashing offline. Only for reconnects to the same destination.
     */
    void disconnectForReload() {
        disconnect(false);
    }

    private void disconnect(boolean publishOffline) {
        synchronized (writeLock) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            boolean wasConnected = connected.getAndSet(false);
            stopKeepAlive();
            if (wasConnected) {
                try {
                    if (publishOffline && options.willTopic != null && !options.willTopic.isEmpty()
                            && options.willPayload != null) {
                        writeRaw(MqttPacket.encodePublish(options.willTopic, options.willPayload, true));
                    }
                    writeRaw(MqttPacket.encodeDisconnect());
                } catch (IOException ignored) {
                    // Socket may already be closing; LWT on the broker covers ungraceful loss.
                }
            }
            closeSocketQuietly();
        }
    }

    void forceClose() {
        closed.set(true);
        connected.set(false);
        stopKeepAlive();
        closeSocketQuietly();
    }

    private void startKeepAlive() {
        if (options.keepAliveSeconds <= 0) {
            return;
        }
        // Ping every ~1/3 of keepalive (20s for 60s keepalive -> multiple chances before 90s broker LWT).
        long intervalSeconds = Math.max(5L, options.keepAliveSeconds / 3L);
        long pingTimeoutMs = Math.min(15_000L, Math.max(5_000L, options.keepAliveSeconds * 250L));
        keepAliveExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "aurora-mqtt-ping");
            t.setDaemon(true);
            return t;
        });
        keepAliveFuture = keepAliveExecutor.scheduleWithFixedDelay(() -> {
            if (!isConnected()) {
                return;
            }
            long waitingSince = awaitingPingSinceNanos.get();
            if (waitingSince != 0L && elapsedMsSince(waitingSince) >= pingTimeoutMs) {
                closeSocketQuietly();
                return;
            }
            try {
                long nowNanos = System.nanoTime();
                long stamp = nowNanos == 0L ? 1L : nowNanos;
                awaitingPingSinceNanos.compareAndSet(0L, stamp);
                writeRaw(MqttPacket.encodePingReq());
            } catch (IOException e) {
                closeSocketQuietly();
            }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    }

    private void stopKeepAlive() {
        ScheduledFuture<?> future = keepAliveFuture;
        keepAliveFuture = null;
        if (future != null) {
            future.cancel(true);
        }
        ScheduledExecutorService exec = keepAliveExecutor;
        keepAliveExecutor = null;
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    private void writeRaw(byte[] packet) throws IOException {
        synchronized (writeLock) {
            OutputStream out = outputStream;
            if (out == null) {
                throw new IOException("MQTT output stream closed");
            }
            MqttPacket.writePacket(out, packet);
        }
    }

    private void closeSocketQuietly() {
        Socket s = socket;
        socket = null;
        outputStream = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private int allocatePacketId() {
        int id = nextPacketId.getAndIncrement();
        if (id > 65535) {
            nextPacketId.compareAndSet(id + 1, 2);
            return 1;
        }
        return id;
    }

    private static long elapsedMsSince(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    static long nextBackoffMs(long currentBackoffMs) {
        if (currentBackoffMs <= 0L) {
            return MIN_BACKOFF_MS;
        }
        return Math.min(MAX_BACKOFF_MS, currentBackoffMs * 2L);
    }
}
