#!/usr/bin/env bash
set -Eeuo pipefail

# Safe update client for existing image-based panel deployments.
COMPOSE_FILE=${TMS_COMPOSE_FILE:-docker-compose.yml}
ENV_FILE=${TMS_ENV_FILE:-.env}
MANIFEST_URL=${TMS_MANIFEST_URL:-https://raw.githubusercontent.com/Cat-S-N/Cat-Tunnel-Panel/image-manifests/stable.json}
UPDATE_TIMEOUT=${TMS_UPDATE_TIMEOUT:-240}
LOCK_FILE=${TMS_UPDATE_LOCK:-/tmp/cat-tunnel-panel-update.lock}
LOCK_WAIT=${TMS_UPDATE_LOCK_WAIT:-300}
PROJECT_ARGS=(-f "$COMPOSE_FILE" --env-file "$ENV_FILE")
DOCKER_COMPOSE=${DOCKER_COMPOSE_COMMAND:-docker compose}
OVERRIDE=".tms-update-$$.yml"
ROLLBACK=".tms-rollback-$$.yml"
MANIFEST=$(mktemp)
STARTED=0
FRONTEND_PORT=''
BACKEND_PORT=''
ROLLING_BACK=0

die() {
  echo "Panel update failed: $*" >&2
  if [[ "$STARTED" == 1 && "$ROLLING_BACK" != 1 ]]; then rollback 1; fi
  cleanup
  exit 1
}
dc() { $DOCKER_COMPOSE "${PROJECT_ARGS[@]}" -f "$OVERRIDE" "$@"; }
dc_base() { $DOCKER_COMPOSE "${PROJECT_ARGS[@]}" "$@"; }
cleanup() { rm -f "$OVERRIDE" "$ROLLBACK" "$MANIFEST"; }
rollback() {
  local rc=${1:-$?}
  ROLLING_BACK=1
  trap - ERR INT TERM
  if [[ "$STARTED" == 1 ]]; then
    echo "New application pair failed validation; restoring recorded app images." >&2
    if [[ ! -f "$ROLLBACK" && -f "${STATE_FILE:-}" ]]; then
      # shellcheck disable=SC1090
      source "$STATE_FILE"
      cat > "$ROLLBACK" <<EOF
services:
  backend:
    image: $backend_image
  frontend:
    image: $frontend_image
EOF
    fi
    $DOCKER_COMPOSE "${PROJECT_ARGS[@]}" -f "$ROLLBACK" up -d --no-deps --no-build backend frontend || true
    if wait_backend && wait_frontend; then
      echo "Application image rollback succeeded; database and schema were not rolled back." >&2
    else
      echo "Application image rollback was attempted but readiness verification failed." >&2
    fi
  fi
  cleanup
  exit "$rc"
}
trap rollback ERR INT TERM
trap cleanup EXIT

command -v docker >/dev/null || die 'docker command is unavailable'
command -v jq >/dev/null || die 'jq is required to validate stable.json'
command -v flock >/dev/null || die 'flock is required to serialize updates'
[[ -f "$COMPOSE_FILE" && -f "$ENV_FILE" ]] || die 'run from the existing deployment directory containing docker-compose.yml and .env'

STATE_DIR=${TMS_UPDATE_STATE_DIR:-/var/lib/cat-tunnel-panel}
STATE_FILE="$STATE_DIR/rollback.env"
exec 9>"$LOCK_FILE"
if ! flock -w "$LOCK_WAIT" 9; then die 'another update is still running; retry later'; fi

# Snapshot a prior interrupted deployment before any state file can be replaced.
RECOVER_PENDING=0
RECOVERY_BACKEND_IMAGE=''
RECOVERY_FRONTEND_IMAGE=''
RECOVERY_SOURCE_COMMIT=''
RECOVERY_DATABASE_ID=''
if [[ -f "$STATE_FILE" ]]; then
  # shellcheck disable=SC1090
  source "$STATE_FILE"
  RECOVERY_BACKEND_IMAGE=${backend_image:-}
  RECOVERY_FRONTEND_IMAGE=${frontend_image:-}
  RECOVERY_SOURCE_COMMIT=${source_commit:-}
  RECOVERY_DATABASE_ID=${database_container_id:-}
  if [[ -n "$RECOVERY_BACKEND_IMAGE" && -n "$RECOVERY_FRONTEND_IMAGE" && -n "$RECOVERY_DATABASE_ID" ]]; then
    current_db=$(docker inspect -f '{{.Id}}' gost-mysql 2>/dev/null || true)
    backend_state=$(docker inspect -f '{{.State.Status}}' springboot-backend 2>/dev/null || true)
    frontend_state=$(docker inspect -f '{{.State.Status}}' vite-frontend 2>/dev/null || true)
    if [[ "$current_db" == "$RECOVERY_DATABASE_ID" ]] && { [[ "$backend_state" != running ]] || [[ "$frontend_state" != running ]]; }; then
      RECOVER_PENDING=1
    fi
  fi
fi

curl --fail --silent --show-error --location --retry 3 --connect-timeout 10 --max-time 30 "$MANIFEST_URL" -o "$MANIFEST" || die 'stable image manifest could not be fetched; no service was changed'
source_commit=$(jq -er '.sourceCommit | select(test("^[0-9a-f]{40}$"))' "$MANIFEST") || die 'invalid sourceCommit in stable manifest'
schema_version=$(jq -er '.schemaVersion | select(. == 1)' "$MANIFEST") || die 'unsupported manifest schemaVersion'
jq -e '.platforms == ["linux/amd64", "linux/arm64"]' "$MANIFEST" >/dev/null || die 'manifest platform set is unsupported'
frontend=$(jq -er '.images.frontend | select(.repository == "ghcr.io/cat-s-n/vite-frontend" and (.digest|test("^sha256:[a-f0-9]{64}$")) and (.reference == (.repository + "@" + .digest))) | .reference' "$MANIFEST") || die 'invalid frontend image reference'
backend=$(jq -er '.images.backend | select(.repository == "ghcr.io/cat-s-n/springboot-backend" and (.digest|test("^sha256:[a-f0-9]{64}$")) and (.reference == (.repository + "@" + .digest))) | .reference' "$MANIFEST") || die 'invalid backend image reference'

arch=$(docker info --format '{{.Architecture}}' 2>/dev/null || true)
case "$arch" in amd64|arm64) ;; *) die "cannot determine supported host architecture: $arch" ;; esac

# Keep the existing Compose graph untouched and require the expected service/container identity.
compose_config=$(dc_base config --format json) || die 'existing Compose configuration does not parse'
for service in mysql backend frontend; do
  jq -e --arg name "$service" '.services[$name] != null' <<<"$compose_config" >/dev/null || die "existing Compose project has no $service service"
done
[[ $(jq -r '.services.mysql.container_name // "gost-mysql"' <<<"$compose_config") == gost-mysql ]] || die 'unexpected database container identity; refusing update'
[[ $(jq -r '.services.backend.container_name // "springboot-backend"' <<<"$compose_config") == springboot-backend ]] || die 'unexpected backend container identity; refusing update'
[[ $(jq -r '.services.frontend.container_name // "vite-frontend"' <<<"$compose_config") == vite-frontend ]] || die 'unexpected frontend container identity; refusing update'

for svc in mysql backend frontend; do
  case "$svc" in mysql) container=gost-mysql;; backend) container=springboot-backend;; frontend) container=vite-frontend;; esac
  state=$(docker inspect -f '{{.State.Status}}' "$container" 2>/dev/null) || die "$svc container is unavailable; refusing partial deployment update"
  if [[ "$svc" == mysql || "$RECOVER_PENDING" != 1 ]]; then
    [[ "$state" == running ]] || die "$svc container is not running; refusing update"
  fi
done

BACKEND_PORT=$(jq -r '.services.backend.ports[]? | if type == "string" then split(":")[0] else .published end' <<<"$compose_config" | head -n1)
FRONTEND_PORT=$(jq -r '.services.frontend.ports[]? | if type == "string" then split(":")[0] else .published end' <<<"$compose_config" | head -n1)

db_id_before=$(docker inspect -f '{{.Id}}' gost-mysql)
db_health=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' gost-mysql 2>/dev/null || echo none)
if [[ "$db_health" == unhealthy ]]; then die 'database health check is unhealthy; refusing app update'; fi
backend_old=$(docker inspect -f '{{.Config.Image}}' springboot-backend)
frontend_old=$(docker inspect -f '{{.Config.Image}}' vite-frontend)
mkdir -p "$STATE_DIR" || die "cannot create update state directory $STATE_DIR"
STATE_FILE="$STATE_DIR/rollback.env"
cat > "$OVERRIDE" <<EOF
services:
  backend:
    image: $backend
  frontend:
    image: $frontend
EOF
cat > "$ROLLBACK" <<EOF
services:
  backend:
    image: $backend_old
  frontend:
    image: $frontend_old
EOF

# Supported schema boundary: current backend startup migrations are additive
# ADD COLUMN / CREATE TABLE IF NOT EXISTS; older backend code ignores these.
# This client never runs the legacy installer temp migration SQL (which includes
# DROP COLUMN). Unknown/destructive migrations must be held from image publication.

wait_backend() {
  local deadline=$((SECONDS + UPDATE_TIMEOUT)) status
  while (( SECONDS < deadline )); do
    status=$(docker inspect -f '{{.State.Status}}' springboot-backend 2>/dev/null || true)
    [[ "$status" == running ]] && break
    [[ "$status" == unhealthy || "$status" == exited || "$status" == dead ]] && return 1
    sleep 3
  done
  [[ "${status:-}" == running ]] || return 1
  local db user pass
  db=$(docker exec springboot-backend printenv DB_NAME)
  user=$(docker exec springboot-backend printenv DB_USER)
  pass=$(docker exec springboot-backend printenv DB_PASSWORD)
  docker exec -e MYSQL_PWD="$pass" gost-mysql mysql -N -u "$user" "$db" -e \
    "SELECT IF(COUNT(*)=3,1,0) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('user','node','user_tunnel')" | grep -qx 1 || return 1
  for pair in 'user:user' 'user:pwd' 'user:quantumult_x_enabled' 'forward:client_link' 'node:version' 'inbound_user:sub_token'; do
    table=${pair%%:*}; column=${pair#*:}
    docker exec -e MYSQL_PWD="$pass" gost-mysql mysql -N -u "$user" "$db" -e \
      "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='$table' AND column_name='$column'" | grep -qx 1 || return 1
  done
  curl --fail --silent --max-time 5 "http://127.0.0.1:${BACKEND_PORT:-6365}/flow/test" | grep -qi test
  if [[ -n "${TMS_SMOKE_USERNAME:-}" && -n "${TMS_SMOKE_PASSWORD:-}" ]]; then
    local login_body login_response
    login_body=$(jq -n --arg username "$TMS_SMOKE_USERNAME" --arg password "$TMS_SMOKE_PASSWORD" '{username:$username,password:$password}')
    login_response=$(curl --fail --silent --show-error --max-time 10 -H 'Content-Type: application/json' -d "$login_body" \
      "http://127.0.0.1:${BACKEND_PORT:-6365}/api/v1/user/login") || return 1
    jq -e '.code == 0' <<<"$login_response" >/dev/null || return 1
  fi
  local token="${TMS_SMOKE_SUB_TOKEN:-tms-smoke-invalid-token}"
  local subscription
  subscription=$(curl --fail --silent --show-error --max-time 10 "http://127.0.0.1:${BACKEND_PORT:-6365}/api/v1/open_api/sub?token=${token}") || return 1
  if [[ "$token" != tms-smoke-invalid-token ]]; then
    [[ -n "$subscription" ]] || return 1
  fi
}

wait_frontend() {
  local deadline=$((SECONDS + UPDATE_TIMEOUT))
  while (( SECONDS < deadline )); do
    curl --fail --silent --max-time 5 "http://127.0.0.1:${FRONTEND_PORT:-6366}/" | grep -qi '<html' && return 0
    sleep 3
  done
  return 1
}

if [[ "$RECOVER_PENDING" == 1 ]]; then
  echo "Recovering interrupted app switch for $RECOVERY_SOURCE_COMMIT" >&2
  cat > "$ROLLBACK" <<EOF
services:
  backend:
    image: $RECOVERY_BACKEND_IMAGE
  frontend:
    image: $RECOVERY_FRONTEND_IMAGE
EOF
  $DOCKER_COMPOSE "${PROJECT_ARGS[@]}" -f "$ROLLBACK" up -d --no-deps --no-build backend frontend || die 'interrupted update recovery could not start old app images'
  if ! wait_backend || ! wait_frontend; then die 'interrupted update recovery failed readiness checks'; fi
  : > "$STATE_FILE"
  echo "Previous app images restored; database not restored. Verify login and subscription before retrying."
  exit 0
fi

STATE_TEMP="$STATE_FILE.tmp.$$"
umask 077
cat > "$STATE_TEMP" <<EOF
source_commit=$source_commit
backend_image=$backend_old
frontend_image=$frontend_old
database_container_id=$db_id_before
EOF
mv -f "$STATE_TEMP" "$STATE_FILE"

# Fetch and validate the complete pair before recording state or changing services.
dc pull backend frontend || die 'digest-pinned image pre-pull failed; existing services remain running'
dc config --quiet || die 'digest override does not parse; existing services remain running'

STATE_TEMP="$STATE_FILE.tmp.$$"
umask 077
cat > "$STATE_TEMP" <<EOF
source_commit=$source_commit
backend_image=$backend_old
frontend_image=$frontend_old
database_container_id=$db_id_before
EOF
mv -f "$STATE_TEMP" "$STATE_FILE"

STARTED=1
dc up -d --no-deps --no-build backend || die 'new backend could not be started'
wait_backend || die 'new backend database/schema/API readiness failed'
dc up -d --no-deps --no-build frontend || die 'new frontend could not be started'
wait_frontend || die 'new frontend HTTP readiness failed'
[[ $(docker inspect -f '{{.Id}}' gost-mysql) == "$db_id_before" ]] || die 'database container identity changed during app update'
echo "Updated application pair for $source_commit. Previous app images: backend=$backend_old frontend=$frontend_old; DB remains online and unchanged."
