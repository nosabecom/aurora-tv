package com.nosabecom.auroratv.bridge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Configuration storage, MQTT topic helpers, command parser, and Home Assistant discovery payload.
 */
final class BridgeConfig {

    static final String PREFS_NAME = "aurora_tv_bridge_config";

    static final String KEY_BROKER_HOST = "broker_host";
    static final String KEY_BROKER_PORT = "broker_port";
    static final String KEY_USERNAME = "username";
    static final String KEY_PASSWORD = "password";
    static final String KEY_TOPIC_PREFIX = "topic_prefix";
    static final String KEY_ENABLED = "enabled";

    static final int DEFAULT_PORT = 1883;
    static final String DEFAULT_TOPIC_PREFIX = "aurora-tv";
    static final String DEFAULT_CLIENT_ID = "aurora-tv-bridge";
    static final String DISCOVERY_TOPIC = "homeassistant/lock/aurora_tv/config";

    static final String PAYLOAD_LOCK = "LOCK";
    static final String PAYLOAD_UNLOCK = "UNLOCK";
    static final String STATE_LOCKED = "LOCKED";
    static final String STATE_UNLOCKED = "UNLOCKED";
    static final String AVAILABILITY_ONLINE = "online";
    static final String AVAILABILITY_OFFLINE = "offline";

    enum Command {
        LOCK,
        UNLOCK
    }

    final String brokerHost;
    final int brokerPort;
    final String username;
    final String password;
    final String topicPrefix;
    final boolean enabled;

    BridgeConfig(
            String brokerHost,
            int brokerPort,
            String username,
            String password,
            String topicPrefix,
            boolean enabled) {
        this.brokerHost = brokerHost == null ? "" : brokerHost.trim();
        this.brokerPort = normalizePort(brokerPort);
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        this.topicPrefix = normalizeTopicPrefix(topicPrefix);
        this.enabled = enabled;
    }

    boolean isValid() {
        return !brokerHost.isEmpty() && brokerPort >= 1 && brokerPort <= 65535;
    }

    boolean isActive() {
        return enabled && isValid();
    }

    String commandTopic() {
        return topicPrefix + "/lock/set";
    }

    String stateTopic() {
        return topicPrefix + "/lock/state";
    }

    String availabilityTopic() {
        return topicPrefix + "/availability";
    }

    String buildDiscoveryJson() {
        try {
            JSONObject device = new JSONObject();
            JSONArray identifiers = new JSONArray();
            identifiers.put("aurora_tv_living_room");
            device.put("identifiers", identifiers);
            device.put("name", "Aurora TV");
            device.put("manufacturer", "Aurora TV");
            device.put("model", "Living Room TV");

            JSONObject root = new JSONObject();
            root.put("name", "Aurora TV Lock");
            root.put("unique_id", "aurora_tv_lock");
            root.put("object_id", "aurora_tv");
            root.put("command_topic", commandTopic());
            root.put("state_topic", stateTopic());
            root.put("availability_topic", availabilityTopic());
            root.put("payload_lock", PAYLOAD_LOCK);
            root.put("payload_unlock", PAYLOAD_UNLOCK);
            root.put("state_locked", STATE_LOCKED);
            root.put("state_unlocked", STATE_UNLOCKED);
            root.put("payload_available", AVAILABILITY_ONLINE);
            root.put("payload_not_available", AVAILABILITY_OFFLINE);
            root.put("device", device);
            return root.toString();
        } catch (JSONException e) {
            throw new IllegalStateException("Failed to build Home Assistant discovery JSON", e);
        }
    }

    String summary() {
        return "host=" + (brokerHost.isEmpty() ? "<unset>" : brokerHost)
                + " port=" + brokerPort
                + " prefix=" + topicPrefix
                + " auth=" + (!username.isEmpty() ? "yes" : "no")
                + " enabled=" + enabled;
    }

    static int normalizePort(int port) {
        return (port >= 1 && port <= 65535) ? port : DEFAULT_PORT;
    }

    static String normalizeTopicPrefix(String raw) {
        if (raw == null) {
            return DEFAULT_TOPIC_PREFIX;
        }
        String trimmed = raw.trim();
        int start = 0;
        int end = trimmed.length();
        while (start < end && trimmed.charAt(start) == '/') {
            start++;
        }
        while (end > start && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        String normalized = trimmed.substring(start, end).trim();
        return normalized.isEmpty() ? DEFAULT_TOPIC_PREFIX : normalized;
    }

    static Command parseCommand(String payload) {
        if (payload == null) {
            return null;
        }
        String normalized = payload.trim().toUpperCase(Locale.US);
        if (PAYLOAD_LOCK.equals(normalized)) {
            return Command.LOCK;
        }
        if (PAYLOAD_UNLOCK.equals(normalized)) {
            return Command.UNLOCK;
        }
        return null;
    }

    static String statePayload(boolean locked) {
        return locked ? STATE_LOCKED : STATE_UNLOCKED;
    }

    static BridgeConfig load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return new BridgeConfig(
                prefs.getString(KEY_BROKER_HOST, ""),
                prefs.getInt(KEY_BROKER_PORT, DEFAULT_PORT),
                prefs.getString(KEY_USERNAME, ""),
                prefs.getString(KEY_PASSWORD, ""),
                prefs.getString(KEY_TOPIC_PREFIX, DEFAULT_TOPIC_PREFIX),
                prefs.getBoolean(KEY_ENABLED, false));
    }

    static void save(Context context, BridgeConfig config) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(KEY_BROKER_HOST, config.brokerHost)
                .putInt(KEY_BROKER_PORT, config.brokerPort)
                .putString(KEY_USERNAME, config.username)
                .putString(KEY_PASSWORD, config.password)
                .putString(KEY_TOPIC_PREFIX, config.topicPrefix)
                .putBoolean(KEY_ENABLED, config.enabled)
                .apply();
    }

    static void setEnabled(Context context, boolean enabled) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply();
    }
}
