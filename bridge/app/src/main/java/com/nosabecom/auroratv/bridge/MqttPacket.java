package com.nosabecom.auroratv.bridge;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

/**
 * Minimal, self-contained MQTT 3.1.1 packet encoder and decoder.
 */
final class MqttPacket {

    static final int TYPE_CONNECT = 1;
    static final int TYPE_CONNACK = 2;
    static final int TYPE_PUBLISH = 3;
    static final int TYPE_PUBACK = 4;
    static final int TYPE_SUBSCRIBE = 8;
    static final int TYPE_SUBACK = 9;
    static final int TYPE_PINGREQ = 12;
    static final int TYPE_PINGRESP = 13;
    static final int TYPE_DISCONNECT = 14;

    static final int CONNACK_ACCEPTED = 0x00;
    static final int SUBACK_FAILURE = 0x80;
    static final int MAX_PACKET_SIZE = 64 * 1024;

    private MqttPacket() {
    }

    static final class RawPacket {
        final int type;
        final int flags;
        final byte[] body;

        RawPacket(int type, int flags, byte[] body) {
            this.type = type;
            this.flags = flags;
            this.body = body;
        }
    }

    static final class ConnAck {
        final boolean sessionPresent;
        final int returnCode;

        ConnAck(boolean sessionPresent, int returnCode) {
            this.sessionPresent = sessionPresent;
            this.returnCode = returnCode;
        }
    }

    static final class PublishMessage {
        final String topic;
        final byte[] payload;
        final int qos;
        final boolean retain;
        final boolean dup;
        final int packetId;

        PublishMessage(
                String topic,
                byte[] payload,
                int qos,
                boolean retain,
                boolean dup,
                int packetId) {
            this.topic = topic;
            this.payload = payload;
            this.qos = qos;
            this.retain = retain;
            this.dup = dup;
            this.packetId = packetId;
        }

        String payloadAsUtf8() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    static final class SubAck {
        final int packetId;
        final int[] returnCodes;

        SubAck(int packetId, int[] returnCodes) {
            this.packetId = packetId;
            this.returnCodes = returnCodes;
        }
    }

    static byte[] encodeRemainingLength(int length) {
        if (length < 0 || length > 268435455) {
            throw new IllegalArgumentException("Invalid MQTT remaining length: " + length);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(4);
        int x = length;
        do {
            int encodedByte = x % 128;
            x /= 128;
            if (x > 0) {
                encodedByte |= 0x80;
            }
            out.write(encodedByte);
        } while (x > 0);
        return out.toByteArray();
    }

    static int decodeRemainingLength(InputStream in) throws IOException {
        int multiplier = 1;
        int value = 0;
        int bytesRead = 0;
        int encodedByte;
        do {
            encodedByte = in.read();
            if (encodedByte == -1) {
                throw new EOFException("Unexpected EOF while reading MQTT remaining length");
            }
            bytesRead++;
            if (bytesRead > 4) {
                throw new IOException("Malformed MQTT remaining length (exceeds 4 bytes)");
            }
            value += (encodedByte & 0x7F) * multiplier;
            multiplier *= 128;
        } while ((encodedByte & 0x80) != 0);
        return value;
    }

    static byte[] encodeConnect(
            String clientId,
            int keepAliveSeconds,
            boolean cleanSession,
            String username,
            String password,
            String willTopic,
            byte[] willMessage,
            int willQos,
            boolean willRetain) {
        if (clientId == null) {
            throw new IllegalArgumentException("clientId must not be null");
        }
        if (keepAliveSeconds < 0 || keepAliveSeconds > 65535) {
            throw new IllegalArgumentException("Invalid keepAliveSeconds: " + keepAliveSeconds);
        }
        if (willQos < 0 || willQos > 2) {
            throw new IllegalArgumentException("Invalid willQos: " + willQos);
        }

        boolean hasWill = willTopic != null && !willTopic.isEmpty();
        boolean hasUsername = username != null && !username.isEmpty();
        // MQTT 3.1.1 [MQTT-3.1.2-22]: Password flag must be 0 if Username flag is 0.
        boolean hasPassword = hasUsername && password != null && !password.isEmpty();

        int flags = 0;
        if (cleanSession) {
            flags |= 0x02;
        }
        if (hasWill) {
            flags |= 0x04;
            flags |= (willQos << 3);
            if (willRetain) {
                flags |= 0x20;
            }
        }
        if (hasUsername) {
            flags |= 0x80;
        }
        if (hasPassword) {
            flags |= 0x40;
        }

        ByteArrayOutputStream body = new ByteArrayOutputStream(128);
        writeUtf8(body, "MQTT");
        body.write(0x04); // MQTT 3.1.1 protocol level
        body.write(flags);
        writeUint16(body, keepAliveSeconds);

        writeUtf8(body, clientId);
        if (hasWill) {
            writeUtf8(body, willTopic);
            writeLengthPrefixedBytes(body, willMessage == null ? new byte[0] : willMessage);
        }
        if (hasUsername) {
            writeUtf8(body, username);
        }
        if (hasPassword) {
            writeUtf8(body, password);
        }

        return wrapPacket(TYPE_CONNECT, 0, body.toByteArray());
    }

    static byte[] encodeSubscribe(int packetId, String topicFilter, int qos) {
        return encodeSubscribe(packetId, Collections.singletonList(topicFilter), qos);
    }

    static byte[] encodeSubscribe(int packetId, List<String> topicFilters, int qos) {
        if (packetId < 1 || packetId > 65535) {
            throw new IllegalArgumentException("Invalid MQTT packetId: " + packetId);
        }
        if (qos < 0 || qos > 2) {
            throw new IllegalArgumentException("Invalid MQTT QoS: " + qos);
        }
        if (topicFilters == null || topicFilters.isEmpty()) {
            throw new IllegalArgumentException("topicFilters must not be empty");
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream(64);
        writeUint16(body, packetId);
        for (String filter : topicFilters) {
            writeUtf8(body, filter);
            body.write(qos);
        }
        // MQTT 3.1.1 requires reserved fixed-header flags 0b0010 for SUBSCRIBE.
        return wrapPacket(TYPE_SUBSCRIBE, 0x02, body.toByteArray());
    }

    static byte[] encodePublish(String topic, byte[] payload, int qos, boolean retain, int packetId) {
        if (qos < 0 || qos > 2) {
            throw new IllegalArgumentException("Invalid MQTT QoS: " + qos);
        }
        byte[] safePayload = payload == null ? new byte[0] : payload;
        ByteArrayOutputStream body = new ByteArrayOutputStream(topic.length() + safePayload.length + 4);
        writeUtf8(body, topic);
        if (qos > 0) {
            if (packetId < 1 || packetId > 65535) {
                throw new IllegalArgumentException("Invalid MQTT packetId for QoS " + qos + ": " + packetId);
            }
            writeUint16(body, packetId);
        }
        body.write(safePayload, 0, safePayload.length);
        int flags = (qos << 1) | (retain ? 0x01 : 0x00);
        return wrapPacket(TYPE_PUBLISH, flags, body.toByteArray());
    }

    static byte[] encodePublish(String topic, String payloadUtf8, boolean retain) {
        byte[] bytes = payloadUtf8 == null ? new byte[0] : payloadUtf8.getBytes(StandardCharsets.UTF_8);
        return encodePublish(topic, bytes, 0, retain, 0);
    }

    static byte[] encodePubAck(int packetId) {
        if (packetId < 1 || packetId > 65535) {
            throw new IllegalArgumentException("Invalid MQTT packetId: " + packetId);
        }
        return new byte[] {
                (byte) (TYPE_PUBACK << 4),
                0x02,
                (byte) ((packetId >> 8) & 0xFF),
                (byte) (packetId & 0xFF)
        };
    }

    static byte[] encodePingReq() {
        return new byte[] {(byte) (TYPE_PINGREQ << 4), 0x00};
    }

    static byte[] encodePingResp() {
        return new byte[] {(byte) (TYPE_PINGRESP << 4), 0x00};
    }

    static byte[] encodeDisconnect() {
        return new byte[] {(byte) (TYPE_DISCONNECT << 4), 0x00};
    }

    static RawPacket readPacket(InputStream in) throws IOException {
        int header = in.read();
        if (header == -1) {
            throw new EOFException("MQTT stream closed");
        }
        int type = (header >> 4) & 0x0F;
        int flags = header & 0x0F;
        int remainingLength = decodeRemainingLength(in);
        if (remainingLength > MAX_PACKET_SIZE) {
            throw new IOException("MQTT packet exceeds max size: " + remainingLength);
        }
        byte[] body = new byte[remainingLength];
        readFully(in, body);
        return new RawPacket(type, flags, body);
    }

    static ConnAck decodeConnAck(RawPacket packet) throws IOException {
        if (packet.type != TYPE_CONNACK) {
            throw new IOException("Expected CONNACK, got packet type " + packet.type);
        }
        if (packet.body.length != 2) {
            throw new IOException("Invalid CONNACK length: " + packet.body.length);
        }
        boolean sessionPresent = (packet.body[0] & 0x01) != 0;
        int returnCode = packet.body[1] & 0xFF;
        return new ConnAck(sessionPresent, returnCode);
    }

    static SubAck decodeSubAck(RawPacket packet) throws IOException {
        if (packet.type != TYPE_SUBACK) {
            throw new IOException("Expected SUBACK, got packet type " + packet.type);
        }
        if (packet.body.length < 3) {
            throw new IOException("Invalid SUBACK length: " + packet.body.length);
        }
        int packetId = readUint16(packet.body, 0);
        int[] codes = new int[packet.body.length - 2];
        for (int i = 0; i < codes.length; i++) {
            codes[i] = packet.body[i + 2] & 0xFF;
        }
        return new SubAck(packetId, codes);
    }

    static PublishMessage decodePublish(RawPacket packet) throws IOException {
        if (packet.type != TYPE_PUBLISH) {
            throw new IOException("Expected PUBLISH, got packet type " + packet.type);
        }
        boolean dup = (packet.flags & 0x08) != 0;
        int qos = (packet.flags >> 1) & 0x03;
        boolean retain = (packet.flags & 0x01) != 0;
        if (qos == 3) {
            throw new IOException("Malformed PUBLISH with QoS 3");
        }
        byte[] body = packet.body;
        if (body.length < 2) {
            throw new IOException("Malformed PUBLISH missing topic length");
        }
        int topicLen = readUint16(body, 0);
        int offset = 2;
        if (offset + topicLen > body.length) {
            throw new IOException("Malformed PUBLISH topic exceeds body length");
        }
        String topic = new String(body, offset, topicLen, StandardCharsets.UTF_8);
        offset += topicLen;

        int packetId = 0;
        if (qos > 0) {
            if (offset + 2 > body.length) {
                throw new IOException("Malformed PUBLISH missing packet identifier");
            }
            packetId = readUint16(body, offset);
            offset += 2;
        }

        int payloadLen = body.length - offset;
        byte[] payload = new byte[payloadLen];
        if (payloadLen > 0) {
            System.arraycopy(body, offset, payload, 0, payloadLen);
        }
        return new PublishMessage(topic, payload, qos, retain, dup, packetId);
    }

    static void writePacket(OutputStream out, byte[] packet) throws IOException {
        out.write(packet);
        out.flush();
    }

    private static byte[] wrapPacket(int type, int flags, byte[] body) {
        byte[] remLen = encodeRemainingLength(body.length);
        byte[] packet = new byte[1 + remLen.length + body.length];
        packet[0] = (byte) ((type << 4) | (flags & 0x0F));
        System.arraycopy(remLen, 0, packet, 1, remLen.length);
        System.arraycopy(body, 0, packet, 1 + remLen.length, body.length);
        return packet;
    }

    static void writeUtf8(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeLengthPrefixedBytes(out, bytes);
    }

    private static void writeLengthPrefixedBytes(ByteArrayOutputStream out, byte[] bytes) {
        if (bytes.length > 65535) {
            throw new IllegalArgumentException("MQTT field exceeds 65535 bytes: " + bytes.length);
        }
        writeUint16(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    static void writeUint16(ByteArrayOutputStream out, int value) {
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    static int readUint16(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    private static void readFully(InputStream in, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = in.read(buffer, offset, buffer.length - offset);
            if (read == -1) {
                throw new EOFException("Unexpected EOF while reading MQTT packet body");
            }
            offset += read;
        }
    }
}
