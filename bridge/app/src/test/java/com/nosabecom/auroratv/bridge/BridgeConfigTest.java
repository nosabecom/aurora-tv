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
                cfg.candidateHosts(""));

        assertEquals(
                Arrays.asList("100.64.0.10", "192.168.1.50", "broker.lan"),
                cfg.candidateHosts("100.64.0.10"));

        // Unknown / unconfigured hosts are never added or prioritized.
        assertEquals(
                Arrays.asList("192.168.1.50", "100.64.0.10", "broker.lan"),
                cfg.candidateHosts("10.0.0.1"));

        assertEquals(
                Arrays.asList("192.168.1.50", "100.64.0.10", "broker.lan"),
                cfg.candidateHosts(null));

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

    @Test
    public void classifyIncomingMessageRejectsRetainedCommandsAndHandlesLiveMessages() {
        BridgeConfig cfg = new BridgeConfig("192.168.1.50", 1883, "u", "p", "aurora-tv", true);

        // Retained commands on commandTopic must always be ignored so reconnects never replay stale actions.
        assertEquals(
                BridgeService.IncomingAction.NONE,
                BridgeService.classifyIncomingMessage(cfg, cfg.commandTopic(), "LOCK", true));
        assertEquals(
                BridgeService.IncomingAction.NONE,
                BridgeService.classifyIncomingMessage(cfg, cfg.commandTopic(), "UNLOCK", true));

        // Live (non-retained) commands are executed normally.
        assertEquals(
                BridgeService.IncomingAction.LOCK,
                BridgeService.classifyIncomingMessage(cfg, cfg.commandTopic(), "LOCK", false));
        assertEquals(
                BridgeService.IncomingAction.UNLOCK,
                BridgeService.classifyIncomingMessage(cfg, cfg.commandTopic(), " unlock ", false));
        assertEquals(
                BridgeService.IncomingAction.NONE,
                BridgeService.classifyIncomingMessage(cfg, cfg.commandTopic(), "TOGGLE", false));

        // Home Assistant birth message requires non-retained "online".
        assertEquals(
                BridgeService.IncomingAction.NONE,
                BridgeService.classifyIncomingMessage(cfg, BridgeConfig.HA_STATUS_TOPIC, "online", true));
        assertEquals(
                BridgeService.IncomingAction.HA_BIRTH,
                BridgeService.classifyIncomingMessage(cfg, BridgeConfig.HA_STATUS_TOPIC, "online", false));

        // Unrelated topic is ignored.
        assertEquals(
                BridgeService.IncomingAction.NONE,
                BridgeService.classifyIncomingMessage(cfg, "other/lock/set", "UNLOCK", false));
    }

    @Test
    public void hostUpdateKeepsEverySettingThatWasNotSent() {
        BridgeConfig stored = new BridgeConfig("old.example.test", 8883, "u", "p", "my/tv", true);

        BridgeConfig moved = stored.withUpdates("new.example.test,backup.example.test", null, null, null, null, null);
        assertEquals(Arrays.asList("new.example.test", "backup.example.test"), moved.brokerHosts);
        assertEquals(8883, moved.brokerPort);
        assertEquals("u", moved.username);
        assertEquals("p", moved.password);
        assertEquals("my/tv", moved.topicPrefix);
        assertTrue(moved.enabled);

        BridgeConfig stopped = new BridgeConfig("old.example.test", 8883, "u", "p", "my/tv", false);
        assertFalse(stopped.withUpdates("new.example.test", null, null, null, null, null).enabled);
        assertTrue(stopped.withUpdates("new.example.test", null, null, null, null, true).enabled);
    }

    @Test
    public void updatesReplaceOnlyWhatWasSentAndEmptyClearsCredentials() {
        BridgeConfig stored = new BridgeConfig("old.example.test", 8883, "u", "p", "my/tv", true);

        BridgeConfig cleared = stored.withUpdates("new.example.test", null, "", "", null, null);
        assertEquals("", cleared.username);
        assertEquals("", cleared.password);
        assertEquals(8883, cleared.brokerPort);

        BridgeConfig changed = stored.withUpdates(null, 1884, "u2", null, "other", false);
        assertEquals("old.example.test", changed.brokerHost);
        assertEquals(1884, changed.brokerPort);
        assertEquals("u2", changed.username);
        assertEquals("p", changed.password);
        assertEquals("other", changed.topicPrefix);
        assertFalse(changed.enabled);
    }

    @Test
    public void firstSetupIsEnabledByDefault() {
        // What load() returns when nothing has been stored yet.
        BridgeConfig unset = new BridgeConfig("", 1883, "", "", "aurora-tv", false);
        assertTrue(unset.withUpdates("broker.example.test", null, null, null, null, null).isActive());
        assertFalse(unset.withUpdates("broker.example.test", null, null, null, null, false).enabled);
        assertFalse(unset.withUpdates(null, 1884, null, null, null, null).enabled);
    }
}
