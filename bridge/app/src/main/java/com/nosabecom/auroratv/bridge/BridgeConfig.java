package com.nosabecom.auroratv.bridge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Configuration storage, multi-host failover list, MQTT topic helpers, command parser,
 * and Home Assistant discovery payload.
 */
final class BridgeConfig {

    static final String PREFS_NAME = "aurora_tv_bridge_config";

    static final String KEY_BROKER_HOST = "broker_host";
    static final String KEY_BROKER_HOSTS = "broker_hosts";
    static final String KEY_BROKER_PORT = "broker_port";
    static final String KEY_USERNAME = "username";
    static final String KEY_PASSWORD = "password";
    static final String KEY_TOPIC_PREFIX = "topic_prefix";
    static final String KEY_ENABLED = "enabled";

    static final int DEFAULT_PORT = 1883;
    static final String DEFAULT_TOPIC_PREFIX = "aurora-tv";
    static final String DEFAULT_CLIENT_ID = "aurora-tv-bridge";
    static final String DISCOVERY_TOPIC = "homeassistant/lock/aurora_tv/config";
    static final String HA_STATUS_TOPIC = "homeassistant/status";
    static final String HA_STATUS_ONLINE = "online";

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

    /** Normalized comma-separated host list (or single host) persisted in SharedPreferences. */
    final String brokerHost;
    /** Ordered, deduplicated list of configured broker hosts to try in priority order. */
    final List<String> brokerHosts;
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
        this.brokerHosts = parseBrokerHosts(brokerHost);
        this.brokerHost = joinHosts(this.brokerHosts);
        this.brokerPort = normalizePort(brokerPort);
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        this.topicPrefix = normalizeTopicPrefix(topicPrefix);
        this.enabled = enabled;
    }

    /**
     * Returns a copy with the non-null values replaced; null keeps the stored value, and an empty
     * username or password clears it. A first setup (no stored host) is enabled unless told otherwise.
     */
    BridgeConfig withUpdates(
            String newHosts,
            Integer newPort,
            String newUsername,
            String newPassword,
            String newTopicPrefix,
            Boolean newEnabled) {
        boolean keptEnabled = enabled || (newHosts != null && !isValid());
        return new BridgeConfig(
                newHosts != null ? newHosts : brokerHost,
                newPort != null ? newPort : brokerPort,
                newUsername != null ? newUsername : username,
                newPassword != null ? newPassword : password,
                newTopicPrefix != null ? newTopicPrefix : topicPrefix,
                newEnabled != null ? newEnabled : keptEnabled);
    }

    boolean isValid() {
        return !brokerHosts.isEmpty() && brokerPort >= 1 && brokerPort <= 65535;
    }

    boolean isActive() {
        return enabled && isValid();
    }

    String primaryBrokerHost() {
        return brokerHosts.isEmpty() ? "" : brokerHosts.get(0);
    }

    /**
     * Builds the ordered, deduplicated list of configured broker hosts to attempt in a reconnect round.
     * If {@code preferredHost} is set and belongs to the configured hosts, it is tried first so brief
     * broker restarts reconnect immediately without waiting on dead entries.
     */
    List<String> candidateHosts(String preferredHost) {
        String cleanPreferred = preferredHost == null ? "" : preferredHost.trim();
        if (!cleanPreferred.isEmpty() && brokerHosts.contains(cleanPreferred)) {
            List<String> ordered = new ArrayList<>(brokerHosts.size());
            ordered.add(cleanPreferred);
            for (String h : brokerHosts) {
                if (!cleanPreferred.equals(h)) {
                    ordered.add(h);
                }
            }
            return Collections.unmodifiableList(ordered);
        }
        return brokerHosts;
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
        return "hosts=" + (brokerHost.isEmpty() ? "<unset>" : brokerHost)
                + " port=" + brokerPort
                + " prefix=" + topicPrefix
                + " auth=" + (!username.isEmpty() ? "yes" : "no")
                + " enabled=" + enabled;
    }

    static List<String> parseBrokerHosts(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String[] parts = raw.split("[,;\\s]+");
        Set<String> unique = new LinkedHashSet<>();
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                unique.add(trimmed);
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(unique));
    }

    private static String joinHosts(List<String> hosts) {
        if (hosts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hosts.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(hosts.get(i));
        }
        return sb.toString();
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

    static boolean isHaStatusOnline(String payload) {
        return payload != null && HA_STATUS_ONLINE.equalsIgnoreCase(payload.trim());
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
