#!/usr/bin/env bash
set -euo pipefail

# Idempotent setup & verification script for the Aurora TV
# Home Assistant + Mosquitto server stack on Ubuntu/Debian.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

MOSQ_IMAGE="eclipse-mosquitto:2"
ENV_FILE="$SCRIPT_DIR/.env"
CONF_FILE="$SCRIPT_DIR/mosquitto/config/mosquitto.conf"
PASSWD_FILE="$SCRIPT_DIR/mosquitto/config/passwd"
MOSQ_UID=1883
MOSQ_GID=1883

log() {
  printf '[aurora-tv-server] %s\n' "$*"
}

die() {
  printf '[aurora-tv-server] ERROR: %s\n' "$*" >&2
  exit 1
}

need_sudo() {
  if [[ "$EUID" -eq 0 ]]; then
    return 1
  fi
  return 0
}

run_root() {
  if need_sudo; then
    sudo "$@"
  else
    "$@"
  fi
}

gen_password() {
  if command -v openssl >/dev/null 2>&1; then
    # 32 URL-safe alphanumeric chars (avoiding special chars that break shells/URIs).
    openssl rand -base64 48 | tr -dc 'A-Za-z0-9' | head -c 32
  elif command -v python3 >/dev/null 2>&1; then
    python3 -c "import secrets, string; alphabet = string.ascii_letters + string.digits; print(''.join(secrets.choice(alphabet) for _ in range(32)), end='')"
  else
    die "Neither openssl nor python3 is available to generate passwords."
  fi
}

install_docker_if_missing() {
  local need_install=0
  if ! command -v docker >/dev/null 2>&1; then
    need_install=1
  elif ! docker compose version >/dev/null 2>&1 && ! run_root docker compose version >/dev/null 2>&1; then
    need_install=1
  fi

  if [[ "$need_install" -eq 1 ]]; then
    log "Installing Docker Engine and Docker Compose v2 plugin..."
    command -v apt-get >/dev/null 2>&1 || die "Automatic Docker install currently supports Ubuntu/Debian (apt-get)."
    run_root env DEBIAN_FRONTEND=noninteractive apt-get update -qq
    run_root env DEBIAN_FRONTEND=noninteractive apt-get install -y -qq docker.io docker-compose-v2
    run_root systemctl enable --now docker
  else
    log "Docker and Docker Compose are already installed."
    if command -v systemctl >/dev/null 2>&1 && ! run_root systemctl is-active --quiet docker; then
      run_root systemctl start docker
    fi
  fi

  local target_user="${SUDO_USER:-$USER}"
  if [[ "$target_user" != "root" ]] && id "$target_user" >/dev/null 2>&1; then
    if ! id -nG "$target_user" | tr ' ' '\n' | grep -qx docker; then
      log "Adding user '$target_user' to docker group..."
      run_root usermod -aG docker "$target_user"
      log "Note: log out and back in for group membership to apply to new shells."
    fi
  fi
}

detect_docker_cmd() {
  if docker info >/dev/null 2>&1; then
    DOCKER=(docker)
  else
    DOCKER=(sudo docker)
    if ! need_sudo; then
      DOCKER=(docker)
    fi
  fi
}

prepare_dirs() {
  log "Creating persistent directories..."
  mkdir -p \
    "$SCRIPT_DIR/mosquitto/config" \
    "$SCRIPT_DIR/mosquitto/data" \
    "$SCRIPT_DIR/mosquitto/log" \
    "$SCRIPT_DIR/homeassistant"

  [[ -f "$CONF_FILE" ]] || die "Missing $CONF_FILE"
  chmod 0644 "$CONF_FILE"
}

ensure_credentials() {
  if [[ ! -f "$ENV_FILE" ]]; then
    log "Generating strong random MQTT credentials into .env (chmod 600)..."
    local tv_pass ha_pass
    tv_pass="$(gen_password)"
    ha_pass="$(gen_password)"
    [[ ${#tv_pass} -ge 24 && ${#ha_pass} -ge 24 ]] || die "Failed to generate sufficiently long passwords."

    local old_umask
    old_umask="$(umask)"
    umask 077
    cat >"$ENV_FILE" <<EOF
MQTT_BROKER_PORT=1883
MQTT_TV_USERNAME=aurora_tv
MQTT_TV_PASSWORD=${tv_pass}
MQTT_HA_USERNAME=homeassistant
MQTT_HA_PASSWORD=${ha_pass}
EOF
    umask "$old_umask"
    chmod 0600 "$ENV_FILE"
  else
    log "Existing .env found; preserving existing MQTT credentials."
    chmod 0600 "$ENV_FILE"
  fi

  # shellcheck disable=SC1090
  source "$ENV_FILE"
  : "${MQTT_TV_USERNAME:?MQTT_TV_USERNAME missing in .env}"
  : "${MQTT_TV_PASSWORD:?MQTT_TV_PASSWORD missing in .env}"
  : "${MQTT_HA_USERNAME:?MQTT_HA_USERNAME missing in .env}"
  : "${MQTT_HA_PASSWORD:?MQTT_HA_PASSWORD missing in .env}"

  if [[ ! -f "$PASSWD_FILE" ]]; then
    log "Creating Mosquitto password file via $MOSQ_IMAGE..."
    "${DOCKER[@]}" pull -q "$MOSQ_IMAGE" >/dev/null

    local tmp_passwd
    tmp_passwd="$SCRIPT_DIR/mosquitto/config/.passwd.tmp.$$"

    local old_umask
    old_umask="$(umask)"
    umask 077
    printf '%s:%s\n%s:%s\n' \
      "$MQTT_TV_USERNAME" "$MQTT_TV_PASSWORD" \
      "$MQTT_HA_USERNAME" "$MQTT_HA_PASSWORD" >"$tmp_passwd"
    umask "$old_umask"
    chmod 0600 "$tmp_passwd"

    # Hash credentials in place inside the container (avoids passwords on host argv).
    if ! "${DOCKER[@]}" run --rm \
      -v "$SCRIPT_DIR/mosquitto/config:/mosquitto/config" \
      "$MOSQ_IMAGE" \
      sh -eu -c '
        tmp="/mosquitto/config/'"$(basename "$tmp_passwd")"'"
        chown 0:0 "$tmp"
        chmod 0600 "$tmp"
        mosquitto_passwd -U "$tmp"
        mv "$tmp" /mosquitto/config/passwd
        chown '"$MOSQ_UID:$MOSQ_GID"' /mosquitto/config/passwd
        chmod 0600 /mosquitto/config/passwd
      '; then
      run_root rm -f "$tmp_passwd"
      die "Failed to generate Mosquitto password file."
    fi
    rm -f "$tmp_passwd"
  else
    log "Existing Mosquitto password file found; keeping it."
  fi

  # Ensure Mosquitto owns its writable directories and password file.
  run_root chown -R "$MOSQ_UID:$MOSQ_GID" "$SCRIPT_DIR/mosquitto/data" "$SCRIPT_DIR/mosquitto/log"
  run_root chown "$MOSQ_UID:$MOSQ_GID" "$PASSWD_FILE"
  run_root chmod 0600 "$PASSWD_FILE"
}

start_stack() {
  log "Starting Mosquitto and Home Assistant containers..."
  "${DOCKER[@]}" compose -f "$SCRIPT_DIR/docker-compose.yml" up -d
}

verify_homeassistant() {
  log "Waiting for Home Assistant on http://127.0.0.1:8123 ..."
  local code=""
  local attempt
  for attempt in $(seq 1 40); do
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 http://127.0.0.1:8123 || true)"
    if [[ "$code" == "200" || "$code" == "302" || "$code" == "307" ]]; then
      log "Home Assistant responded with HTTP $code."
      return 0
    fi
    sleep 3
  done
  die "Home Assistant did not return HTTP 200/302 on http://127.0.0.1:8123 (last status: ${code:-none})."
}

verify_mosquitto() {
  log "Verifying Mosquitto rejects anonymous clients..."
  if "${DOCKER[@]}" exec aurora-tv-mosquitto \
    mosquitto_pub -h 127.0.0.1 -p 1883 -t "aurora-tv/_healthcheck" -m "anon-should-fail" >/dev/null 2>&1; then
    die "SECURITY ERROR: Mosquitto accepted an anonymous publish!"
  fi
  log "Confirmed: anonymous publish rejected."

  log "Verifying authenticated MQTT pub/sub..."
  # shellcheck disable=SC1090
  source "$ENV_FILE"

  local nonce topic received
  nonce="ok-$(date +%s)-$$"
  topic="aurora-tv/_healthcheck"

  # Start subscriber in background using HA credentials, publish using TV credentials.
  "${DOCKER[@]}" exec \
    -e "MQTT_USER=$MQTT_HA_USERNAME" \
    -e "MQTT_PASS=$MQTT_HA_PASSWORD" \
    -e "MQTT_TOPIC=$topic" \
    aurora-tv-mosquitto \
    sh -eu -c 'mosquitto_sub -h 127.0.0.1 -p 1883 -u "$MQTT_USER" -P "$MQTT_PASS" -t "$MQTT_TOPIC" -C 1 -W 10' \
    >/tmp/aurora_mqtt_sub.$$ &
  local sub_pid=$!

  sleep 1

  "${DOCKER[@]}" exec \
    -e "MQTT_USER=$MQTT_TV_USERNAME" \
    -e "MQTT_PASS=$MQTT_TV_PASSWORD" \
    -e "MQTT_TOPIC=$topic" \
    -e "MQTT_MSG=$nonce" \
    aurora-tv-mosquitto \
    sh -eu -c 'mosquitto_pub -h 127.0.0.1 -p 1883 -u "$MQTT_USER" -P "$MQTT_PASS" -t "$MQTT_TOPIC" -m "$MQTT_MSG"'

  wait "$sub_pid"
  received="$(cat /tmp/aurora_mqtt_sub.$$)"
  rm -f /tmp/aurora_mqtt_sub.$$

  if [[ "$received" != "$nonce" ]]; then
    die "Authenticated MQTT pub/sub mismatch (expected '$nonce', got '$received')."
  fi
  log "Confirmed: authenticated pub/sub succeeded."
}

main() {
  install_docker_if_missing
  detect_docker_cmd
  prepare_dirs
  ensure_credentials
  start_stack
  verify_homeassistant
  verify_mosquitto
  log "Stack is up and verified."
  log "Local MQTT credentials are stored in $ENV_FILE (mode 600, gitignored)."
  log "Open http://127.0.0.1:8123 (or http://<host-ip>:8123) to finish Home Assistant onboarding."
}

main "$@"
