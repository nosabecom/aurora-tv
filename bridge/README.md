# Aurora TV MQTT Bridge

Lightweight Android TV companion APK (`com.nosabecom.auroratv.bridge`) that connects outbound via MQTT 3.1.1 to a Mosquitto broker and bridges lock commands and live lock state between Home Assistant and Aurora TV (`com.nosabecom.auroratv`).

- Zero third-party runtime dependencies (plain Java 17 + Android SDK).
- No `LAUNCHER` / `LEANBACK_LAUNCHER` activity (hidden from TV app tiles).
- Signed with the debug keystore so it shares Aurora TV's signature-level permission (`com.nosabecom.auroratv.permission.LOCK_CONTROL`).
- `android:allowBackup="false"` so broker credentials stay local.

## Build & Verify

```bash
cd bridge
ANDROID_HOME=/home/nosa/Android/sdk ./gradlew --no-daemon testReleaseUnitTest lintRelease assembleRelease
```

Release APK output: `bridge/app/build/outputs/apk/release/app-release.apk`.

## Provisioning via ADB

`BridgeConfigReceiver` is protected by `android.permission.WRITE_SECURE_SETTINGS`, so it can be configured directly over `adb shell`.

### Configure and start

`broker_host` (or `broker_hosts`) accepts a single host or a comma-separated failover list in priority order (for example, a static LAN IP / DHCP reservation first, with a Tailscale IP or MagicDNS hostname as fallback). The bridge only connects to explicitly configured hosts and never performs automatic LAN mDNS discovery.

```bash
adb shell am broadcast \
  -n com.nosabecom.auroratv.bridge/.BridgeConfigReceiver \
  -a com.nosabecom.auroratv.bridge.action.CONFIGURE \
  --es broker_host "<lan-host>,<tailscale-host>" \
  --ei broker_port 1883 \
  --es username "<user>" \
  --es password "<password>" \
  --es topic_prefix "aurora-tv" \
  --ez enabled true
```

`CONFIGURE` changes only the extras you send; everything else keeps its stored value. For example, this moves the bridge to another broker and keeps the port, login, topic prefix and enabled state:

```bash
adb shell am broadcast \
  -n com.nosabecom.auroratv.bridge/.BridgeConfigReceiver \
  -a com.nosabecom.auroratv.bridge.action.CONFIGURE \
  --es broker_host "<new-host>"
```

To clear the stored login, send it without a value: `--esn username --esn password`.

### Check status (see `logcat -s AuroraBridgeConfig AuroraBridgeService`)

```bash
adb shell am broadcast \
  -n com.nosabecom.auroratv.bridge/.BridgeConfigReceiver \
  -a com.nosabecom.auroratv.bridge.action.STATUS
```

### Stop and disable auto-start

```bash
adb shell am broadcast \
  -n com.nosabecom.auroratv.bridge/.BridgeConfigReceiver \
  -a com.nosabecom.auroratv.bridge.action.STOP
```

## MQTT Topics (default prefix `aurora-tv`)

- Discovery (retained): `homeassistant/lock/aurora_tv/config`
- Availability / LWT (retained): `aurora-tv/availability` → `online` / `offline`
- State (retained): `aurora-tv/lock/state` → `LOCKED` / `UNLOCKED`
- Command (subscribed, QoS 0/1, non-retained only): `aurora-tv/lock/set` → `LOCK` / `UNLOCK` (retained commands are ignored on reconnect)
- Home Assistant birth (subscribed, optional): `homeassistant/status`. If the broker's ACL refuses it, the bridge logs a warning and lock control keeps working.
