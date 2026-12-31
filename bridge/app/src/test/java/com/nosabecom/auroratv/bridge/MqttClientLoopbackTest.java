package com.nosabecom.auroratv.bridge;

import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class MqttClientLoopbackTest {

    @Test
    public void endToEndConnectSubscribeLockCommandPubAckAndStatePublish() throws Exception {
        BridgeConfig cfg = new BridgeConfig("127.0.0.1", 1883, "testuser", "testpass", "aurora-tv", true);

        CountDownLatch connectedLatch = new CountDownLatch(1);
        CountDownLatch serverDone = new CountDownLatch(1);
        AtomicReference<String> receivedTopic = new AtomicReference<>();
        AtomicReference<String> receivedPayload = new AtomicReference<>();
        AtomicReference<Throwable> serverError = new AtomicReference<>();
        AtomicReference<MqttClient> clientRef = new AtomicReference<>();
        AtomicInteger pubAckPacketId = new AtomicInteger(-1);
        List<String> published = new ArrayList<>();
        AtomicReference<String> subscribedTopic = new AtomicReference<>();
        AtomicReference<Boolean> sawDisconnect = new AtomicReference<>(false);
        AtomicReference<String> lastOfflinePayload = new AtomicReference<>();

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5_000);
            int port = server.getLocalPort();

            Thread brokerThread = new Thread(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5_000);
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();

                    // 1. Expect CONNECT
                    MqttPacket.RawPacket connectPkt = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_CONNECT, connectPkt.type);
                    assertEquals(0xE6, connectPkt.body[7] & 0xFF); // clean + will + willRetain + user + pass
                    assertEquals(45, MqttPacket.readUint16(connectPkt.body, 8));
                    out.write(new byte[] {(byte) 0x20, 0x02, 0x00, 0x00}); // CONNACK accepted
                    out.flush();

                    // 2. Expect SUBSCRIBE
                    MqttPacket.RawPacket subPkt = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_SUBSCRIBE, subPkt.type);
                    int subId = MqttPacket.readUint16(subPkt.body, 0);
                    int topicLen = MqttPacket.readUint16(subPkt.body, 2);
                    subscribedTopic.set(new String(subPkt.body, 4, topicLen, StandardCharsets.UTF_8));
                    out.write(new byte[] {(byte) 0x90, 0x03, (byte) ((subId >> 8) & 0xFF), (byte) (subId & 0xFF), 0x01});
                    out.flush();

                    // 3. Expect discovery JSON + online availability
                    for (int i = 0; i < 2; i++) {
                        MqttPacket.PublishMessage pub = MqttPacket.decodePublish(MqttPacket.readPacket(in));
                        assertTrue(pub.retain);
                        published.add(pub.topic + "=" + pub.payloadAsUtf8());
                    }

                    // 4. Send QoS 1 LOCK command to client
                    byte[] lockCmd = MqttPacket.encodePublish(
                            cfg.commandTopic(),
                            "LOCK".getBytes(StandardCharsets.UTF_8),
                            1,
                            false,
                            99);
                    out.write(lockCmd);
                    out.flush();

                    // 5. Expect PUBACK(99) and outbound retained LOCKED state (order may vary across threads)
                    boolean gotPubAck = false;
                    boolean gotState = false;
                    while (!gotPubAck || !gotState) {
                        MqttPacket.RawPacket pkt = MqttPacket.readPacket(in);
                        if (pkt.type == MqttPacket.TYPE_PUBACK) {
                            pubAckPacketId.set(MqttPacket.readUint16(pkt.body, 0));
                            gotPubAck = true;
                        } else if (pkt.type == MqttPacket.TYPE_PUBLISH) {
                            MqttPacket.PublishMessage pub = MqttPacket.decodePublish(pkt);
                            assertTrue(pub.retain);
                            published.add(pub.topic + "=" + pub.payloadAsUtf8());
                            if (cfg.stateTopic().equals(pub.topic)) {
                                gotState = true;
                            }
                        }
                    }

                    // 6. Expect graceful offline publish + DISCONNECT
                    MqttPacket.PublishMessage offlinePub = MqttPacket.decodePublish(MqttPacket.readPacket(in));
                    assertEquals(cfg.availabilityTopic(), offlinePub.topic);
                    assertTrue(offlinePub.retain);
                    lastOfflinePayload.set(offlinePub.payloadAsUtf8());

                    MqttPacket.RawPacket disc = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_DISCONNECT, disc.type);
                    sawDisconnect.set(true);
                } catch (Throwable t) {
                    serverError.set(t);
                } finally {
                    serverDone.countDown();
                }
            }, "mock-mqtt-broker");
            brokerThread.start();

            MqttClient.Options opts = new MqttClient.Options(
                    "127.0.0.1",
                    port,
                    BridgeConfig.DEFAULT_CLIENT_ID,
                    cfg.username,
                    cfg.password,
                    cfg.availabilityTopic(),
                    BridgeConfig.AVAILABILITY_OFFLINE,
                    45,
                    3_000,
                    cfg.commandTopic());

            MqttClient client = new MqttClient(opts, new MqttClient.Listener() {
                @Override
                public void onConnected() {
                    try {
                        MqttClient c = clientRef.get();
                        c.publish(BridgeConfig.DISCOVERY_TOPIC, cfg.buildDiscoveryJson(), true);
                        c.publish(cfg.availabilityTopic(), BridgeConfig.AVAILABILITY_ONLINE, true);
                        connectedLatch.countDown();
                    } catch (IOException e) {
                        serverError.compareAndSet(null, e);
                    }
                }

                @Override
                public void onMessage(String topic, String payload) {
                    receivedTopic.set(topic);
                    receivedPayload.set(payload);
                    if (BridgeConfig.parseCommand(payload) == BridgeConfig.Command.LOCK) {
                        new Thread(() -> {
                            try {
                                clientRef.get().publish(cfg.stateTopic(), BridgeConfig.statePayload(true), true);
                                clientRef.get().disconnectGracefully();
                            } catch (IOException e) {
                                serverError.compareAndSet(null, e);
                            }
                        }, "test-publisher").start();
                    }
                }

                @Override
                public void onDisconnected(Throwable cause) {
                    // Graceful stop reports null cause.
                }
            });
            clientRef.set(client);

            Thread clientThread = new Thread(() -> {
                try {
                    client.connectAndRun();
                } catch (IOException e) {
                    serverError.compareAndSet(null, e);
                }
            }, "test-mqtt-client");
            clientThread.start();

            assertTrue("Client did not connect in time", connectedLatch.await(5, TimeUnit.SECONDS));
            assertTrue("Mock broker did not complete in time", serverDone.await(5, TimeUnit.SECONDS));
            clientThread.join(3_000);
            brokerThread.join(3_000);

            assertNull("Unexpected error: " + serverError.get(), serverError.get());
            assertEquals("aurora-tv/lock/set", subscribedTopic.get());
            assertEquals("aurora-tv/lock/set", receivedTopic.get());
            assertEquals("LOCK", receivedPayload.get());
            assertEquals(99, pubAckPacketId.get());
            assertTrue(published.get(0).startsWith("homeassistant/lock/aurora_tv/config="));
            assertEquals("aurora-tv/availability=online", published.get(1));
            assertEquals("aurora-tv/lock/state=LOCKED", published.get(2));
            assertEquals("offline", lastOfflinePayload.get());
            assertTrue(sawDisconnect.get());
        }
    }

    @Test
    public void multiTopicSubscribeEarlyRetainedPublishPingNowAndCleanReload() throws Exception {
        CountDownLatch connectedLatch = new CountDownLatch(1);
        CountDownLatch pingRespHandled = new CountDownLatch(1);
        CountDownLatch birthReceived = new CountDownLatch(1);
        CountDownLatch serverDone = new CountDownLatch(1);
        AtomicReference<Throwable> serverError = new AtomicReference<>();
        AtomicReference<MqttClient> clientRef = new AtomicReference<>();
        List<String> subscribedTopics = new CopyOnWriteArrayList<>();
        List<String> receivedEvents = new CopyOnWriteArrayList<>();
        AtomicReference<Boolean> sawDisconnectOnly = new AtomicReference<>(false);

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5_000);
            int port = server.getLocalPort();

            Thread brokerThread = new Thread(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5_000);
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();

                    // 1. CONNECT -> CONNACK
                    MqttPacket.RawPacket connectPkt = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_CONNECT, connectPkt.type);
                    out.write(new byte[] {(byte) 0x20, 0x02, 0x00, 0x00});
                    out.flush();

                    // 2. Multi-topic SUBSCRIBE
                    MqttPacket.RawPacket subPkt = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_SUBSCRIBE, subPkt.type);
                    int subId = MqttPacket.readUint16(subPkt.body, 0);
                    int offset = 2;
                    while (offset < subPkt.body.length) {
                        int len = MqttPacket.readUint16(subPkt.body, offset);
                        offset += 2;
                        subscribedTopics.add(new String(subPkt.body, offset, len, StandardCharsets.UTF_8));
                        offset += len + 1;
                    }

                    // Send an early retained PUBLISH before SUBACK (legal in MQTT 3.1.1)
                    out.write(MqttPacket.encodePublish(
                            BridgeConfig.HA_STATUS_TOPIC,
                            "online".getBytes(StandardCharsets.UTF_8),
                            0,
                            true,
                            0));
                    // Then send SUBACK with two QoS 1 grants
                    out.write(new byte[] {
                            (byte) 0x90, 0x04,
                            (byte) ((subId >> 8) & 0xFF), (byte) (subId & 0xFF),
                            0x01, 0x01
                    });
                    out.flush();

                    // 3. Wait for active PINGREQ triggered by pingNow() and reply PINGRESP
                    MqttPacket.RawPacket pingPkt = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_PINGREQ, pingPkt.type);
                    out.write(MqttPacket.encodePingResp());
                    out.flush();
                    pingRespHandled.countDown();

                    // 4. Send non-retained HA birth message
                    out.write(MqttPacket.encodePublish(
                            BridgeConfig.HA_STATUS_TOPIC,
                            "online".getBytes(StandardCharsets.UTF_8),
                            0,
                            false,
                            0));
                    out.flush();

                    // 5. Expect DISCONNECT directly (no offline availability publish on reload)
                    MqttPacket.RawPacket discPkt = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_DISCONNECT, discPkt.type);
                    sawDisconnectOnly.set(true);
                } catch (Throwable t) {
                    serverError.set(t);
                } finally {
                    serverDone.countDown();
                }
            }, "mock-mqtt-broker-resilience");
            brokerThread.start();

            MqttClient.Options opts = new MqttClient.Options(
                    "127.0.0.1",
                    port,
                    BridgeConfig.DEFAULT_CLIENT_ID,
                    "u",
                    "p",
                    "aurora-tv/availability",
                    "offline",
                    60,
                    3_000,
                    Arrays.asList("aurora-tv/lock/set", BridgeConfig.HA_STATUS_TOPIC));

            MqttClient client = new MqttClient(opts, new MqttClient.Listener() {
                @Override
                public void onConnected() {
                    connectedLatch.countDown();
                }

                @Override
                public void onMessage(String topic, String payload) {
                    onMessage(topic, payload, false);
                }

                @Override
                public void onMessage(String topic, String payload, boolean retain) {
                    receivedEvents.add(topic + ":" + payload + ":" + retain);
                    if (!retain && BridgeConfig.HA_STATUS_TOPIC.equals(topic)) {
                        birthReceived.countDown();
                    }
                }

                @Override
                public void onDisconnected(Throwable cause) {
                }
            });
            clientRef.set(client);

            Thread clientThread = new Thread(() -> {
                try {
                    client.connectAndRun();
                } catch (IOException e) {
                    serverError.compareAndSet(null, e);
                }
            }, "test-mqtt-client-resilience");
            clientThread.start();

            assertTrue("Client did not connect", connectedLatch.await(5, TimeUnit.SECONDS));
            client.pingNow();
            assertTrue("Broker did not observe PINGREQ", pingRespHandled.await(5, TimeUnit.SECONDS));
            assertTrue("Client did not receive live HA birth", birthReceived.await(5, TimeUnit.SECONDS));
            client.disconnectForReload();

            assertTrue("Mock broker did not finish", serverDone.await(5, TimeUnit.SECONDS));
            clientThread.join(3_000);
            brokerThread.join(3_000);

            assertNull("Unexpected error: " + serverError.get(), serverError.get());
            assertEquals(Arrays.asList("aurora-tv/lock/set", BridgeConfig.HA_STATUS_TOPIC), subscribedTopics);
            assertEquals(
                    Arrays.asList("homeassistant/status:online:true", "homeassistant/status:online:false"),
                    receivedEvents);
            assertTrue(sawDisconnectOnly.get());
        }
    }

    @Test
    public void retainedCommandsBeforeAndAfterSubAckAreRejectedWhileLiveCommandsRun() throws Exception {
        BridgeConfig cfg = new BridgeConfig("127.0.0.1", 1883, "u", "p", "aurora-tv", true);

        CountDownLatch liveUnlockProcessed = new CountDownLatch(1);
        CountDownLatch serverDone = new CountDownLatch(1);
        AtomicReference<Throwable> serverError = new AtomicReference<>();
        AtomicReference<MqttClient> clientRef = new AtomicReference<>();
        List<Integer> pubAcks = new CopyOnWriteArrayList<>();
        List<String> deliveredMessages = new CopyOnWriteArrayList<>();
        List<BridgeService.IncomingAction> executedActions = new CopyOnWriteArrayList<>();

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5_000);
            int port = server.getLocalPort();

            Thread brokerThread = new Thread(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5_000);
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();

                    // 1. CONNECT -> CONNACK
                    MqttPacket.RawPacket connectPkt = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_CONNECT, connectPkt.type);
                    out.write(new byte[] {(byte) 0x20, 0x02, 0x00, 0x00});
                    out.flush();

                    // 2. SUBSCRIBE
                    MqttPacket.RawPacket subPkt = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_SUBSCRIBE, subPkt.type);
                    int subId = MqttPacket.readUint16(subPkt.body, 0);

                    // 3. Pre-SUBACK retained commands (buffered into MqttClient.earlyPublishes)
                    out.write(MqttPacket.encodePublish(
                            cfg.commandTopic(),
                            "UNLOCK".getBytes(StandardCharsets.UTF_8),
                            1,
                            true,
                            11));
                    out.write(MqttPacket.encodePublish(
                            cfg.commandTopic(),
                            "LOCK".getBytes(StandardCharsets.UTF_8),
                            0,
                            true,
                            0));
                    out.write(new byte[] {
                            (byte) 0x90, 0x04,
                            (byte) ((subId >> 8) & 0xFF), (byte) (subId & 0xFF),
                            0x01, 0x01
                    });
                    out.flush();

                    // Client must still PUBACK QoS 1 pre-SUBACK retained publish
                    MqttPacket.RawPacket ack11 = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_PUBACK, ack11.type);
                    pubAcks.add(MqttPacket.readUint16(ack11.body, 0));

                    // 4. Post-SUBACK retained commands (normal read loop)
                    out.write(MqttPacket.encodePublish(
                            cfg.commandTopic(),
                            "UNLOCK".getBytes(StandardCharsets.UTF_8),
                            1,
                            true,
                            12));
                    out.write(MqttPacket.encodePublish(
                            cfg.commandTopic(),
                            "LOCK".getBytes(StandardCharsets.UTF_8),
                            0,
                            true,
                            0));
                    // 5. Post-SUBACK live (non-retained) commands
                    out.write(MqttPacket.encodePublish(
                            cfg.commandTopic(),
                            "LOCK".getBytes(StandardCharsets.UTF_8),
                            1,
                            false,
                            13));
                    out.write(MqttPacket.encodePublish(
                            cfg.commandTopic(),
                            "UNLOCK".getBytes(StandardCharsets.UTF_8),
                            0,
                            false,
                            0));
                    out.flush();

                    // Expect PUBACK(12) and PUBACK(13)
                    for (int i = 0; i < 2; i++) {
                        MqttPacket.RawPacket ack = MqttPacket.readPacket(in);
                        assertEquals(MqttPacket.TYPE_PUBACK, ack.type);
                        pubAcks.add(MqttPacket.readUint16(ack.body, 0));
                    }

                    // 6. Expect clean DISCONNECT on reload shutdown
                    MqttPacket.RawPacket disc = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_DISCONNECT, disc.type);
                } catch (Throwable t) {
                    serverError.set(t);
                } finally {
                    serverDone.countDown();
                }
            }, "mock-mqtt-broker-retained-cmd");
            brokerThread.start();

            MqttClient.Options opts = new MqttClient.Options(
                    "127.0.0.1",
                    port,
                    BridgeConfig.DEFAULT_CLIENT_ID,
                    cfg.username,
                    cfg.password,
                    cfg.availabilityTopic(),
                    BridgeConfig.AVAILABILITY_OFFLINE,
                    60,
                    3_000,
                    Arrays.asList(cfg.commandTopic(), BridgeConfig.HA_STATUS_TOPIC));

            MqttClient client = new MqttClient(opts, new MqttClient.Listener() {
                @Override
                public void onConnected() {
                }

                @Override
                public void onMessage(String topic, String payload) {
                    onMessage(topic, payload, false);
                }

                @Override
                public void onMessage(String topic, String payload, boolean retain) {
                    deliveredMessages.add(topic + ":" + payload + ":" + retain);
                    BridgeService.IncomingAction action =
                            BridgeService.classifyIncomingMessage(cfg, topic, payload, retain);
                    if (action != BridgeService.IncomingAction.NONE) {
                        executedActions.add(action);
                    }
                    if (!retain && "UNLOCK".equals(payload)) {
                        liveUnlockProcessed.countDown();
                    }
                }

                @Override
                public void onDisconnected(Throwable cause) {
                }
            });
            clientRef.set(client);

            Thread clientThread = new Thread(() -> {
                try {
                    client.connectAndRun();
                } catch (IOException e) {
                    serverError.compareAndSet(null, e);
                }
            }, "test-mqtt-client-retained-cmd");
            clientThread.start();

            assertTrue("Client did not process final live UNLOCK", liveUnlockProcessed.await(5, TimeUnit.SECONDS));
            client.disconnectForReload();
            assertTrue("Mock broker did not finish", serverDone.await(5, TimeUnit.SECONDS));
            clientThread.join(3_000);
            brokerThread.join(3_000);

            assertNull("Unexpected error: " + serverError.get(), serverError.get());
            assertEquals(Arrays.asList(11, 12, 13), pubAcks);
            assertEquals(
                    Arrays.asList(
                            "aurora-tv/lock/set:UNLOCK:true",
                            "aurora-tv/lock/set:LOCK:true",
                            "aurora-tv/lock/set:UNLOCK:true",
                            "aurora-tv/lock/set:LOCK:true",
                            "aurora-tv/lock/set:LOCK:false",
                            "aurora-tv/lock/set:UNLOCK:false"),
                    deliveredMessages);
            assertEquals(
                    Arrays.asList(BridgeService.IncomingAction.LOCK, BridgeService.IncomingAction.UNLOCK),
                    executedActions);
        }
    }

    private static final String AVAILABILITY_TOPIC = "aurora-tv/availability";

    @Test
    public void reloadToTheSameDestinationDoesNotPublishOffline() throws Exception {
        assertEquals(Collections.singletonList("DISCONNECT"),
                packetsSentOnReload("127.0.0.1", 0, AVAILABILITY_TOPIC));
    }

    @Test
    public void reloadToAnotherHostPortOrPrefixPublishesOfflineToTheOldTopic() throws Exception {
        List<String> offlineFirst = Arrays.asList(AVAILABILITY_TOPIC + "=offline retain=true", "DISCONNECT");
        assertEquals(offlineFirst, packetsSentOnReload("other.example.test", 0, AVAILABILITY_TOPIC));
        assertEquals(offlineFirst, packetsSentOnReload("127.0.0.1", 1, AVAILABILITY_TOPIC));
        assertEquals(offlineFirst, packetsSentOnReload("127.0.0.1", 0, "bedroom-tv/availability"));
    }

    /** Connects, reloads towards the given destination, and returns what the old broker was sent. */
    private static List<String> packetsSentOnReload(String nextHost, int portOffset, String nextWillTopic)
            throws Exception {
        List<String> sent = new CopyOnWriteArrayList<>();
        CountDownLatch connected = new CountDownLatch(1);
        runAgainstBroker(new int[] {0x01, 0x01}, connected, new CopyOnWriteArrayList<>(), in -> {
            MqttPacket.RawPacket pkt;
            do {
                pkt = MqttPacket.readPacket(in);
                if (pkt.type == MqttPacket.TYPE_PUBLISH) {
                    MqttPacket.PublishMessage msg = MqttPacket.decodePublish(pkt);
                    sent.add(msg.topic + "=" + msg.payloadAsUtf8() + " retain=" + msg.retain);
                }
            } while (pkt.type != MqttPacket.TYPE_DISCONNECT);
            sent.add("DISCONNECT");
        }, (client, port) -> {
            assertTrue("Client did not connect", connected.await(5, TimeUnit.SECONDS));
            client.disconnectForReload(nextHost, port + portOffset, nextWillTopic);
        });
        return sent;
    }

    @Test
    public void rejectedOptionalTopicKeepsTheConnection() throws Exception {
        CountDownLatch connected = new CountDownLatch(1);
        List<String> rejected = new CopyOnWriteArrayList<>();
        IOException failure = runAgainstBroker(new int[] {0x01, 0x80}, connected, rejected,
                in -> assertEquals(MqttPacket.TYPE_DISCONNECT, MqttPacket.readPacket(in).type),
                (client, port) -> {
                    assertTrue("Client did not connect", connected.await(5, TimeUnit.SECONDS));
                    assertTrue(client.isConnected());
                    client.disconnectForReload();
                });
        assertNull(failure);
        assertEquals(Collections.singletonList(BridgeConfig.HA_STATUS_TOPIC), rejected);
    }

    @Test
    public void rejectedCommandTopicStillFailsTheConnection() throws Exception {
        CountDownLatch connected = new CountDownLatch(1);
        List<String> rejected = new CopyOnWriteArrayList<>();
        IOException failure = runAgainstBroker(new int[] {0x80, 0x01}, connected, rejected,
                in -> { }, (client, port) -> { });
        assertNotNull(failure);
        assertTrue(failure.getMessage(), failure.getMessage().contains("aurora-tv/lock/set"));
        assertEquals(1L, connected.getCount());
        assertTrue(rejected.isEmpty());
    }

    @Test
    public void readerDoesNotCloseTheSocketWhileADisconnectIsStillWriting() throws Exception {
        // The reader is held in a callback until the disconnect has begun, then leaves its loop at once.
        // Repeated because the thread timing varies.
        for (int i = 0; i < 100; i++) {
            CountDownLatch connected = new CountDownLatch(1);
            CountDownLatch resumeReader = new CountDownLatch(1);
            runAgainstBroker(new int[] {0x01, 0x01}, connected, resumeReader, new CopyOnWriteArrayList<>(), in -> {
                assertEquals("offline", MqttPacket.decodePublish(MqttPacket.readPacket(in)).payloadAsUtf8());
                assertEquals(MqttPacket.TYPE_DISCONNECT, MqttPacket.readPacket(in).type);
            }, (client, port) -> {
                assertTrue("Client did not connect", connected.await(5, TimeUnit.SECONDS));
                Thread disconnector = new Thread(client::disconnectGracefully, "test-disconnector");
                disconnector.start();
                while (client.isConnected()) {
                    Thread.onSpinWait();
                }
                resumeReader.countDown();
                disconnector.join(3_000);
            });
        }
    }

    private interface BrokerStep {
        void run(InputStream in) throws Exception;
    }

    private interface ClientStep {
        void run(MqttClient client, int port) throws Exception;
    }

    private static IOException runAgainstBroker(
            int[] subAckCodes,
            CountDownLatch connected,
            List<String> rejectedTopics,
            BrokerStep afterSubAck,
            ClientStep clientStep) throws Exception {
        return runAgainstBroker(
                subAckCodes, connected, new CountDownLatch(0), rejectedTopics, afterSubAck, clientStep);
    }

    /**
     * Runs a client that requires the command topic and optionally wants the HA status topic against
     * a one-connection broker answering SUBSCRIBE with {@code subAckCodes}. The client's reader
     * thread waits for {@code resumeReader} once connected. Returns the exception that ended
     * {@code connectAndRun()}, or null.
     */
    private static IOException runAgainstBroker(
            int[] subAckCodes,
            CountDownLatch connected,
            CountDownLatch resumeReader,
            List<String> rejectedTopics,
            BrokerStep afterSubAck,
            ClientStep clientStep) throws Exception {
        AtomicReference<Throwable> brokerError = new AtomicReference<>();
        AtomicReference<IOException> clientFailure = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5_000);
            int port = server.getLocalPort();
            Thread broker = new Thread(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5_000);
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    assertEquals(MqttPacket.TYPE_CONNECT, MqttPacket.readPacket(in).type);
                    out.write(new byte[] {(byte) 0x20, 0x02, 0x00, 0x00});
                    out.flush();
                    MqttPacket.RawPacket sub = MqttPacket.readPacket(in);
                    assertEquals(MqttPacket.TYPE_SUBSCRIBE, sub.type);
                    out.write(new byte[] {
                            (byte) 0x90, 0x04, sub.body[0], sub.body[1],
                            (byte) subAckCodes[0], (byte) subAckCodes[1]
                    });
                    out.flush();
                    afterSubAck.run(in);
                } catch (Throwable t) {
                    brokerError.set(t);
                }
            }, "mock-mqtt-broker-step");
            broker.start();

            MqttClient client = new MqttClient(new MqttClient.Options(
                    "127.0.0.1",
                    port,
                    BridgeConfig.DEFAULT_CLIENT_ID,
                    "u",
                    "p",
                    AVAILABILITY_TOPIC,
                    BridgeConfig.AVAILABILITY_OFFLINE,
                    60,
                    3_000,
                    Collections.singletonList("aurora-tv/lock/set"),
                    Collections.singletonList(BridgeConfig.HA_STATUS_TOPIC)), new MqttClient.Listener() {
                @Override
                public void onConnected() {
                    connected.countDown();
                    try {
                        resumeReader.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }

                @Override
                public void onMessage(String topic, String payload) {
                }

                @Override
                public void onOptionalSubscriptionRejected(String topic) {
                    rejectedTopics.add(topic);
                }

                @Override
                public void onDisconnected(Throwable cause) {
                }
            });
            Thread runner = new Thread(() -> {
                try {
                    client.connectAndRun();
                } catch (IOException e) {
                    clientFailure.set(e);
                }
            }, "test-mqtt-client-step");
            runner.start();
            try {
                clientStep.run(client, port);
                broker.join(6_000);
                runner.join(3_000);
            } finally {
                client.forceClose();
            }
            assertFalse("Mock broker did not finish", broker.isAlive());
            assertFalse("Client did not finish", runner.isAlive());
            assertNull("Unexpected broker error: " + brokerError.get(), brokerError.get());
        }
        return clientFailure.get();
    }
}
