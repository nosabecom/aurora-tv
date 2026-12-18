package com.nosabecom.auroratv.bridge;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class MqttPacketTest {

    @Test
    public void remainingLengthRoundTripEdgeCases() throws IOException {
        int[] values = {
                0,
                1,
                127,
                128,
                129,
                16383,
                16384,
                2097151,
                2097152,
                268435455
        };
        for (int value : values) {
            byte[] encoded = MqttPacket.encodeRemainingLength(value);
            int decoded = MqttPacket.decodeRemainingLength(new ByteArrayInputStream(encoded));
            assertEquals("Round-trip failed for " + value, value, decoded);
            if (value <= 127) {
                assertEquals(1, encoded.length);
            } else if (value <= 16383) {
                assertEquals(2, encoded.length);
            } else if (value <= 2097151) {
                assertEquals(3, encoded.length);
            } else {
                assertEquals(4, encoded.length);
            }
        }
    }

    @Test(expected = IOException.class)
    public void remainingLengthRejectsFiveByteEncoding() throws IOException {
        byte[] bad = {(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x01};
        MqttPacket.decodeRemainingLength(new ByteArrayInputStream(bad));
    }

    @Test
    public void encodeConnectWithAuthAndLwt() throws IOException {
        byte[] raw = MqttPacket.encodeConnect(
                "aurora-tv-bridge",
                45,
                true,
                "bridge_user",
                "bridge_pass",
                "aurora-tv/availability",
                "offline".getBytes(StandardCharsets.UTF_8),
                0,
                true);

        MqttPacket.RawPacket pkt = MqttPacket.readPacket(new ByteArrayInputStream(raw));
        assertEquals(MqttPacket.TYPE_CONNECT, pkt.type);
        assertEquals(0, pkt.flags);

        byte[] body = pkt.body;
        // Protocol name "MQTT"
        assertEquals(4, MqttPacket.readUint16(body, 0));
        assertEquals("MQTT", new String(body, 2, 4, StandardCharsets.UTF_8));
        // Protocol level 4 (MQTT 3.1.1)
        assertEquals(0x04, body[6] & 0xFF);
        // Flags: cleanSession(0x02) | willFlag(0x04) | willRetain(0x20) | password(0x40) | username(0x80) = 0xE6
        assertEquals(0xE6, body[7] & 0xFF);
        // Keep alive
        assertEquals(45, MqttPacket.readUint16(body, 8));

        int offset = 10;
        String[] fields = new String[5];
        for (int i = 0; i < 5; i++) {
            int len = MqttPacket.readUint16(body, offset);
            offset += 2;
            fields[i] = new String(body, offset, len, StandardCharsets.UTF_8);
            offset += len;
        }
        assertEquals(body.length, offset);
        assertEquals("aurora-tv-bridge", fields[0]);
        assertEquals("aurora-tv/availability", fields[1]);
        assertEquals("offline", fields[2]);
        assertEquals("bridge_user", fields[3]);
        assertEquals("bridge_pass", fields[4]);
    }

    @Test
    public void encodeConnectDropsPasswordFlagWithoutUsername() throws IOException {
        byte[] raw = MqttPacket.encodeConnect(
                "aurora-tv-bridge",
                45,
                true,
                "",
                "secret",
                "aurora-tv/availability",
                "offline".getBytes(StandardCharsets.UTF_8),
                0,
                true);

        MqttPacket.RawPacket pkt = MqttPacket.readPacket(new ByteArrayInputStream(raw));
        // cleanSession(0x02) | willFlag(0x04) | willRetain(0x20) = 0x26
        assertEquals(0x26, pkt.body[7] & 0xFF);
    }

    @Test
    public void decodeConnAck() throws IOException {
        byte[] accepted = {(byte) 0x20, 0x02, 0x00, 0x00};
        MqttPacket.ConnAck ack = MqttPacket.decodeConnAck(MqttPacket.readPacket(new ByteArrayInputStream(accepted)));
        assertFalse(ack.sessionPresent);
        assertEquals(MqttPacket.CONNACK_ACCEPTED, ack.returnCode);

        byte[] rejected = {(byte) 0x20, 0x02, 0x01, 0x05};
        MqttPacket.ConnAck bad = MqttPacket.decodeConnAck(MqttPacket.readPacket(new ByteArrayInputStream(rejected)));
        assertTrue(bad.sessionPresent);
        assertEquals(0x05, bad.returnCode);
    }

    @Test
    public void subscribeAndSubAckRoundTrip() throws IOException {
        byte[] sub = MqttPacket.encodeSubscribe(7, "aurora-tv/lock/set", 1);
        MqttPacket.RawPacket pkt = MqttPacket.readPacket(new ByteArrayInputStream(sub));
        assertEquals(MqttPacket.TYPE_SUBSCRIBE, pkt.type);
        assertEquals(0x02, pkt.flags); // Reserved flags must be 0b0010.
        assertEquals(7, MqttPacket.readUint16(pkt.body, 0));
        int topicLen = MqttPacket.readUint16(pkt.body, 2);
        assertEquals("aurora-tv/lock/set", new String(pkt.body, 4, topicLen, StandardCharsets.UTF_8));
        assertEquals(1, pkt.body[4 + topicLen] & 0xFF);

        byte[] subAckRaw = {(byte) 0x90, 0x03, 0x00, 0x07, 0x01};
        MqttPacket.SubAck ack = MqttPacket.decodeSubAck(MqttPacket.readPacket(new ByteArrayInputStream(subAckRaw)));
        assertEquals(7, ack.packetId);
        assertArrayEquals(new int[] {1}, ack.returnCodes);
    }

    @Test
    public void publishQos0LargePayloadUsesMultiByteRemainingLength() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            sb.append('x');
        }
        String payload = sb.toString();
        byte[] raw = MqttPacket.encodePublish("homeassistant/lock/aurora_tv/config", payload, true);
        // Header byte + at least 2 remaining-length bytes for > 127 bytes.
        assertTrue((raw[1] & 0x80) != 0);

        MqttPacket.PublishMessage msg = MqttPacket.decodePublish(MqttPacket.readPacket(new ByteArrayInputStream(raw)));
        assertEquals("homeassistant/lock/aurora_tv/config", msg.topic);
        assertEquals(payload, msg.payloadAsUtf8());
        assertEquals(0, msg.qos);
        assertTrue(msg.retain);
        assertFalse(msg.dup);
        assertEquals(0, msg.packetId);
    }

    @Test
    public void publishQos1AndPubAck() throws IOException {
        byte[] raw = MqttPacket.encodePublish(
                "aurora-tv/lock/set",
                "LOCK".getBytes(StandardCharsets.UTF_8),
                1,
                false,
                42);
        MqttPacket.PublishMessage msg = MqttPacket.decodePublish(MqttPacket.readPacket(new ByteArrayInputStream(raw)));
        assertEquals("aurora-tv/lock/set", msg.topic);
        assertEquals("LOCK", msg.payloadAsUtf8());
        assertEquals(1, msg.qos);
        assertFalse(msg.retain);
        assertEquals(42, msg.packetId);

        byte[] pubAck = MqttPacket.encodePubAck(msg.packetId);
        assertArrayEquals(new byte[] {(byte) 0x40, 0x02, 0x00, 0x2A}, pubAck);
    }

    @Test
    public void controlPacketsPingAndDisconnect() throws IOException {
        assertArrayEquals(new byte[] {(byte) 0xC0, 0x00}, MqttPacket.encodePingReq());
        assertArrayEquals(new byte[] {(byte) 0xD0, 0x00}, MqttPacket.encodePingResp());
        assertArrayEquals(new byte[] {(byte) 0xE0, 0x00}, MqttPacket.encodeDisconnect());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(MqttPacket.encodePingResp());
        MqttPacket.RawPacket pkt = MqttPacket.readPacket(new ByteArrayInputStream(out.toByteArray()));
        assertEquals(MqttPacket.TYPE_PINGRESP, pkt.type);
        assertEquals(0, pkt.body.length);
    }

    @Test
    public void malformedQos3PublishThrows() throws IOException {
        byte[] bad = {(byte) 0x36, 0x04, 0x00, 0x01, 'a', 'b'};
        try {
            MqttPacket.decodePublish(MqttPacket.readPacket(new ByteArrayInputStream(bad)));
            fail("Expected IOException for QoS 3 PUBLISH");
        } catch (IOException expected) {
            // ok
        }
    }
}
