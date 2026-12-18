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
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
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
}
