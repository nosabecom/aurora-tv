# Aurora TV Home Assistant & Mosquitto Stack

Reproducible Docker Compose stack pairing **Eclipse Mosquitto** (authenticated MQTT broker) and **Home Assistant** (with MQTT Discovery, built-in MCP Server, and Google Home compatibility) for controlling the Aurora TV companion bridge APK.

> Keep secrets and private addresses out of Git. Runtime files (`.env`, `mosquitto/config/passwd`, `mosquitto/data/`, `mosquitto/log/`, `homeassistant/`) are ignored by `server/.gitignore`.

## MQTT Contract

The companion bridge APK publishes Home Assistant MQTT Discovery automatically using these topics:

| Purpose | Topic | Values / Notes |
| --- | --- | --- |
| HA Discovery | `homeassistant/lock/aurora_tv/config` | Auto-creates `lock.aurora_tv` |
| Availability | `aurora-tv/availability` | `online` / `offline` (retained) |
| Lock state | `aurora-tv/lock/state` | `LOCKED` / `UNLOCKED` (retained) |
| Lock command | `aurora-tv/lock/set` | `LOCK` / `UNLOCK` |

Broker settings (`mosquitto/config/mosquitto.conf`):

- Port `1883` (`allow_anonymous false`)
- Password-file authentication (`/mosquitto/config/passwd`)
- Persistent message store in `/mosquitto/data/`

## 1. Deploy on the Always-On Linux Box

Copy `server/` to your host (for example `~/aurora-tv-server/`) and run the idempotent setup script:

```bash
cd ~/aurora-tv-server
chmod +x setup-ewaste.sh
./setup-ewaste.sh
```

What `setup-ewaste.sh` does:

1. Installs `docker.io` and `docker-compose-v2` via `apt-get` if not already installed, enables the Docker service, and adds your user to the `docker` group.
2. Creates persistent directories (`mosquitto/data`, `mosquitto/log`, `homeassistant`).
3. Generates strong random passwords into `.env` (mode `0600`) for two accounts if not already present:
   - `aurora_tv` — used by the TV companion bridge APK
   - `homeassistant` — used by Home Assistant's MQTT integration
4. Hashes both accounts into `mosquitto/config/passwd` (owned by UID/GID `1883`, mode `0600`) via `mosquitto_passwd` inside the container.
5. Starts `mosquitto` (`eclipse-mosquitto:2`) and `homeassistant` (`ghcr.io/home-assistant/home-assistant:stable`, `network_mode: host`, `TZ=America/Chicago`) with `docker compose up -d`.
6. Verifies Home Assistant answers on `http://127.0.0.1:8123`, confirms Mosquitto **rejects** anonymous publishes, and runs an authenticated pub/sub round-trip test.

### Day-to-day operations

```bash
docker compose ps                     # Check container health
docker compose logs -f mosquitto      # Broker logs
docker compose logs -f homeassistant  # Home Assistant logs
docker compose pull && docker compose up -d  # Update images
```

## 2. Home Assistant First-Time Onboarding & MQTT

1. Open `http://<ewaste-ip>:8123` in your browser and create the owner account.
2. Go to **Settings -> Devices & Services -> Add Integration** and search for **MQTT**.
3. Enter the broker details:
   - **Broker:** `127.0.0.1`
   - **Port:** `1883`
   - **Username:** `homeassistant`
   - **Password:** `<mqtt-ha-password>` (value of `MQTT_HA_PASSWORD` in `.env`)
4. Click **Submit**. Once the TV companion bridge APK connects using `aurora_tv` / `<mqtt-tv-password>`, Home Assistant automatically discovers `lock.aurora_tv`.

> Never expose MQTT port `1883` to the public internet. Keep it reachable only on your private LAN or tailnet (e.g., Tailscale).

## 3. Enable Home Assistant's Built-in MCP Server (AI Agents)

Home Assistant ships with a native **Model Context Protocol (MCP) Server** integration so AI agents (Claude, Gemini CLI, Grok Bot, etc.) can read state and lock/unlock the TV directly.

1. In Home Assistant, go to **Settings -> Devices & Services -> Add Integration** and add **Model Context Protocol Server**.
2. Expose `lock.aurora_tv` to Assist (**Settings -> Voice assistants -> Expose**).
3. Create a Long-Lived Access Token under **Profile -> Security -> Long-Lived Access Tokens** and save it securely as `<ha-token>`.
4. Point your MCP client at the Streamable HTTP endpoint:
   - URL: `http://<ewaste-ip>:8123/api/mcp`
   - Header: `Authorization: Bearer <ha-token>`
   - (For older SSE-only MCP clients, Home Assistant historically used `/mcp_server/sse`, which may require a local `mcp-proxy` bridge.)

Example client configuration:

```json
{
  "mcpServers": {
    "home-assistant": {
      "url": "http://<ewaste-ip>:8123/api/mcp",
      "headers": {
        "Authorization": "Bearer <ha-token>"
      }
    }
  }
}
```

## 4. Connect "Hey Google, lock/unlock my TV"

You have two options to link `lock.aurora_tv` to Google Home.

### Option A: Free (Cloudflare Tunnel or Tailscale Funnel + Google Cloud Smart Home)

1. Expose **only** Home Assistant's HTTPS endpoint (`127.0.0.1:8123`) over a trusted public TLS hostname (`https://<your-domain>`):
   - **Cloudflare Tunnel:** run `cloudflared` pointing `https://<your-domain>` to `http://127.0.0.1:8123`.
   - **Tailscale Funnel:** run `tailscale funnel 8123` (or reverse proxy `https://<your-node>.ts.net` to `http://127.0.0.1:8123`).
   - Do **not** expose port `1883`.
2. In the Google Cloud / Actions console, create a Smart Home project and configure account linking to `https://<your-domain>/auth/authorize` and token endpoint `https://<your-domain>/auth/token`, with fulfillment URL `https://<your-domain>/api/google_assistant`.
3. Configure Home Assistant's HTTP reverse-proxy settings (`use_x_forwarded_for: true` and `trusted_proxies: ["127.0.0.1", "::1"]` in HA's HTTP settings / `.storage/http`), and add the template switch + `google_assistant` block to `homeassistant/configuration.yaml` (replace placeholders; keep `expose_by_default: false` so only intended entities are shared). Exposing a **template switch** (`switch.tv_lock`) and scripts alongside `lock.aurora_tv` lets Gemini / Google Assistant lock and unlock directly by voice without redirecting to the Google Home app:

   ```yaml
   template:
     - switch:
         - name: "TV Lock"
           unique_id: aurora_tv_lock_switch
           state: "{{ is_state('lock.aurora_tv', 'locked') }}"
           availability: "{{ states('lock.aurora_tv') in ['locked', 'unlocked'] }}"
           turn_on:
             - action: lock.lock
               target:
                 entity_id: lock.aurora_tv
           turn_off:
             - action: lock.unlock
               target:
                 entity_id: lock.aurora_tv

   google_assistant:
     project_id: <gcp-project-id>
     service_account: !include SERVICE_ACCOUNT.json
     report_state: true
     expose_by_default: false
     # Optional: required by Google Home for voice unlocking Lock entities
     secure_devices_pin: !secret google_assistant_pin
     entity_config:
       switch.tv_lock:
         name: "TV Lock"
         aliases:
           - "Aurora TV Lock"
           - "Living Room TV Lock"
         expose: true
   ```

4. Restart Home Assistant, open the **Google Home** app -> **Devices -> Add -> Works with Google Home**, select your `[test]` integration, sign in with your Home Assistant account, and assign **`TV Lock`** to a Home and Room so Favorites and Automations work.

### Option B: 2-Click Setup (Home Assistant Cloud / Nabu Casa)

1. Sign up and sign in under **Settings -> Home Assistant Cloud**.
2. Enable **Google Assistant**, expose `lock.aurora_tv`, and set an optional unlock PIN.
3. Open the **Google Home** app -> **Works with Google Home** -> **Home Assistant Cloud by Nabu Casa**, and sign in.

Once linked, you can say:
- *"Hey Google, lock my TV."*
- *"Hey Google, unlock my TV."* (Google will prompt for your PIN if configured.)

## Security Checklist

- Keep `.env`, `mosquitto/config/passwd`, `homeassistant/`, and any `SERVICE_ACCOUNT.json` out of Git.
- Verify anonymous MQTT connections stay rejected (`allow_anonymous false`).
- If `ufw` is enabled on the host, allow ports `1883` and `8123` only on private LAN / Tailscale interfaces — never from the public internet.
- Rotate MQTT passwords by removing `.env` and `mosquitto/config/passwd`, re-running `./setup-ewaste.sh`, and updating Home Assistant and the TV bridge APK.
