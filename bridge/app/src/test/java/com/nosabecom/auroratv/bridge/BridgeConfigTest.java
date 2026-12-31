package com.nosabecom.auroratv.bridge;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class BridgeConfigTest {

    @Test
    public void parseCommandHandlesCaseWhitespaceAndInvalidInputs() {
        assertEquals(BridgeConfig.Command.LOCK, BridgeConfig.parseCommand("LOCK"));
        assertEquals(BridgeConfig.Command.LOCK, BridgeConfig.parseCommand("  lock \n"));
        assertEquals(BridgeConfig.Command.UNLOCK, BridgeConfig.parseCommand("UNLOCK"));
        assertEquals(BridgeConfig.Command.UNLOCK, BridgeConfig.parseCommand("\tUnLoCk  "));
        assertNull(BridgeConfig.parseCommand(null));
        assertNull(BridgeConfig.parseCommand(""));
        assertNull(BridgeConfig.parseCommand("   "));
        assertNull(BridgeConfig.parseCommand("TOGGLE"));
        assertNull(BridgeConfig.parseCommand("LOCKED"));
    }

    @Test
    public void configNormalizationAndValidation() {
        BridgeConfig empty = new BridgeConfig("   ", 1883, "", "", "", true);
        assertFalse(empty.isValid());
        assertFalse(empty.isActive());
        assertEquals("aurora-tv", empty.topicPrefix);

        BridgeConfig badPort = new BridgeConfig("broker.example.test", 99999, "u", "p", "///my/tv///", true);
        assertTrue(badPort.isValid());
        assertTrue(badPort.isActive());
        assertEquals(1883, badPort.brokerPort);
        assertEquals("my/tv", badPort.topicPrefix);
        assertEquals("my/tv/lock/set", badPort.commandTopic());
        assertEquals("my/tv/lock/state", badPort.stateTopic());
        assertEquals("my/tv/availability", badPort.availabilityTopic());

        BridgeConfig disabled = new BridgeConfig("broker.example.test", 1883, "u", "p", "aurora-tv", false);
        assertTrue(disabled.isValid());
        assertFalse(disabled.isActive());
    }

    @Test
    public void statePayloadStrings() {
        assertEquals("LOCKED", BridgeConfig.statePayload(true));
        assertEquals("UNLOCKED", BridgeConfig.statePayload(false));
    }

    @Test
    public void discoveryJsonMatchesContract() throws JSONException {
        BridgeConfig cfg = new BridgeConfig("broker.example.test", 1883, "u", "p", "custom-tv/", true);
        JSONObject json = new JSONObject(cfg.buildDiscoveryJson());

        assertEquals("Aurora TV Lock", json.getString("name"));
        assertEquals("aurora_tv_lock", json.getString("unique_id"));
        assertEquals("aurora_tv", json.getString("object_id"));
        assertEquals("custom-tv/lock/set", json.getString("command_topic"));
        assertEquals("custom-tv/lock/state", json.getString("state_topic"));
        assertEquals("custom-tv/availability", json.getString("availability_topic"));
        assertEquals("LOCK", json.getString("payload_lock"));
        assertEquals("UNLOCK", json.getString("payload_unlock"));
        assertEquals("LOCKED", json.getString("state_locked"));
        assertEquals("UNLOCKED", json.getString("state_unlocked"));
        assertEquals("online", json.getString("payload_available"));
        assertEquals("offline", json.getString("payload_not_available"));

        JSONObject device = json.getJSONObject("device");
        JSONArray identifiers = device.getJSONArray("identifiers");
        assertEquals(1, identifiers.length());
        assertEquals("aurora_tv_living_room", identifiers.getString(0));
        assertEquals("Aurora TV", device.getString("name"));
        assertEquals("Aurora TV", device.getString("manufacturer"));
        assertEquals("Living Room TV", device.getString("model"));
    }

    @Test
    public void exponentialBackoffCapsAtThirtySeconds() {
        assertEquals(2_000L, MqttClient.nextBackoffMs(0L));
        assertEquals(4_000L, MqttClient.nextBackoffMs(2_000L));
        assertEquals(8_000L, MqttClient.nextBackoffMs(4_000L));
        assertEquals(16_000L, MqttClient.nextBackoffMs(8_000L));
        assertEquals(30_000L, MqttClient.nextBackoffMs(16_000L));
        assertEquals(30_000L, MqttClient.nextBackoffMs(30_000L));
    }

    @Test
    public void multiHostParsingDeduplicationAndCandidateOrdering() {
        BridgeConfig cfg = new BridgeConfig(
                " 192.168.1.50 , 100.64.0.10; 192.168.1.50  broker.lan ",
                1883,
                "u",
                "p",
                "aurora-tv",
                true);
        assertEquals(Arrays.asList("192.168.1.50", "100.64.0.10", "broker.lan"), cfg.brokerHosts);
        assertEquals("192.168.1.50,100.64.0.10,broker.lan", cfg.brokerHost);
        assertEquals("192.168.1.50", cfg.primaryBrokerHost());

        assertEquals(
                Arrays.asList("192.168.1.50", "100.64.0.10", "broker.lan"),
                cfg.candidateHosts("", ""));

        assertEquals(
                Arrays.asList("100.64.0.10", "192.168.1.50", "broker.lan", "192.168.1.99"),
                cfg.candidateHosts("100.64.0.10", "192.168.1.99"));

        assertEquals(
                Arrays.asList("192.168.1.99", "192.168.1.50", "100.64.0.10", "broker.lan"),
                cfg.candidateHosts("192.168.1.99", "192.168.1.99"));

        // Unknown preferred host is ignored.
        assertEquals(
                Arrays.asList("192.168.1.50", "100.64.0.10", "broker.lan"),
                cfg.candidateHosts("10.0.0.1", ""));

        assertEquals(Collections.emptyList(), BridgeConfig.parseBrokerHosts(" , ;  "));
    }

    @Test
    public void haStatusOnlineParsing() {
        assertTrue(BridgeConfig.isHaStatusOnline("online"));
        assertTrue(BridgeConfig.isHaStatusOnline(" ONLINE \n"));
        assertFalse(BridgeConfig.isHaStatusOnline("offline"));
        assertFalse(BridgeConfig.isHaStatusOnline(""));
        assertFalse(BridgeConfig.isHaStatusOnline(null));
    }
}
