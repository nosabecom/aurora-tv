package com.nosabecom.auroratv.bridge;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight, thread-safe MQTT 3.1.1 TCP client with LWT, keepalive PINGREQ/PINGRESP,
 * QoS 0/1 incoming PUBLISH handling (with PUBACK), and graceful offline disconnect.
 */
final class MqttClient {

    static final int DEFAULT_KEEP_ALIVE_SECONDS = 45;
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    static final long MIN_BACKOFF_MS = 2_000L;
    static final long MAX_BACKOFF_MS = 30_000L;

    interface Listener {
        void onConnected();

        void onMessage(String topic, String payload);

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
        final String subscribeTopic;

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
            this.host = host;
            this.port = port;
            this.clientId = clientId;
            this.username = username;
            this.password = password;
            this.willTopic = willTopic;
            this.willPayload = willPayload;
            this.keepAliveSeconds = keepAliveSeconds;
            this.connectTimeoutMs = connectTimeoutMs;
            this.subscribeTopic = subscribeTopic;
        }
    }

    private final Options options;
    private final Listener listener;
    private final Object writeLock = new Object();
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger nextPacketId = new AtomicInteger(1);
    private final AtomicLong awaitingPingSinceMs = new AtomicLong(0L);

    private volatile Socket socket;
    private volatile OutputStream outputStream;
    private ScheduledExecutorService keepAliveExecutor;
    private ScheduledFuture<?> keepAliveFuture;

    MqttClient(Options options, Listener listener) {
        this.options = options;
        this.listener = listener;
    }

    boolean isConnected() {
        return connected.get() && !closed.get();
    }

    /**
     * Connects, authenticates, subscribes, notifies {@link Listener#onConnected()}, and blocks
     * reading incoming packets until the connection drops or {@link #disconnectGracefully()} is called.
     */
    void connectAndRun() throws IOException {
        if (closed.get()) {
            return;
        }
        Socket s = new Socket();
        this.socket = s;
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress(options.host, options.port), options.connectTimeoutMs);
        int readTimeoutMs = Math.max(15_000, options.keepAliveSeconds * 1_500);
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
            throw new IOException("MQTT broker rejected CONNECT with code " + connAck.returnCode);
        }

        if (options.subscribeTopic != null && !options.subscribeTopic.isEmpty()) {
            int subId = allocatePacketId();
            writeRaw(MqttPacket.encodeSubscribe(subId, options.subscribeTopic, 1));
            MqttPacket.RawPacket subAckRaw = MqttPacket.readPacket(in);
            MqttPacket.SubAck subAck = MqttPacket.decodeSubAck(subAckRaw);
            if (subAck.packetId != subId) {
                throw new IOException("SUBACK packet ID mismatch: expected " + subId + ", got " + subAck.packetId);
            }
            if (subAck.returnCodes.length == 0 || subAck.returnCodes[0] == MqttPacket.SUBACK_FAILURE) {
                throw new IOException("MQTT broker rejected SUBSCRIBE to " + options.subscribeTopic);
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
            while (!closed.get()) {
                MqttPacket.RawPacket pkt = MqttPacket.readPacket(in);
                switch (pkt.type) {
                    case MqttPacket.TYPE_PUBLISH: {
                        MqttPacket.PublishMessage msg = MqttPacket.decodePublish(pkt);
                        if (msg.qos == 1) {
                            writeRaw(MqttPacket.encodePubAck(msg.packetId));
                        }
                        listener.onMessage(msg.topic, msg.payloadAsUtf8());
                        break;
                    }
                    case MqttPacket.TYPE_PINGRESP:
                        awaitingPingSinceMs.set(0L);
                        break;
                    case MqttPacket.TYPE_SUBACK:
                    case MqttPacket.TYPE_PUBACK:
                        break;
                    default:
                        break;
                }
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

    void disconnectGracefully() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        boolean wasConnected = connected.getAndSet(false);
        stopKeepAlive();
        if (wasConnected) {
            try {
                if (options.willTopic != null && !options.willTopic.isEmpty() && options.willPayload != null) {
                    writeRaw(MqttPacket.encodePublish(options.willTopic, options.willPayload, true));
                }
                writeRaw(MqttPacket.encodeDisconnect());
            } catch (IOException ignored) {
                // Socket may already be closing; LWT on the broker covers ungraceful loss.
            }
        }
        closeSocketQuietly();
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
        // Ping comfortably inside the keepalive window (e.g., every 30s for 45s keepalive).
        long intervalSeconds = Math.max(5L, (options.keepAliveSeconds * 2L) / 3L);
        long pingTimeoutMs = Math.max(10_000L, options.keepAliveSeconds * 500L);
        keepAliveExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "aurora-mqtt-ping");
            t.setDaemon(true);
            return t;
        });
        keepAliveFuture = keepAliveExecutor.scheduleWithFixedDelay(() -> {
            if (!isConnected()) {
                return;
            }
            long waitingSince = awaitingPingSinceMs.get();
            long now = System.currentTimeMillis();
            if (waitingSince > 0L && (now - waitingSince) >= pingTimeoutMs) {
                closeSocketQuietly();
                return;
            }
            try {
                awaitingPingSinceMs.compareAndSet(0L, now);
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

    static long nextBackoffMs(long currentBackoffMs) {
        if (currentBackoffMs <= 0L) {
            return MIN_BACKOFF_MS;
        }
        return Math.min(MAX_BACKOFF_MS, currentBackoffMs * 2L);
    }
}
