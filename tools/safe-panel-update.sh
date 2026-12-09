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
ROLLBACK_TAG_SUFFIX="${BASHPID:-$$}-$(date +%s)"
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
normalize_arch() {
  case "$1" in
    amd64|x86_64|x86-64) printf '%s' amd64;;
    arm64|aarch64|armv8|armv8l) printf '%s' arm64;;
    *) return 1;;
  esac
}
remove_rollback_tags() {
  [[ -n "${RECOVERY_BACKEND_TAG:-}" ]] && docker image rm "$RECOVERY_BACKEND_TAG" >/dev/null 2>&1 || true
  [[ -n "${RECOVERY_FRONTEND_TAG:-}" ]] && docker image rm "$RECOVERY_FRONTEND_TAG" >/dev/null 2>&1 || true
  [[ -n "${backend_rollback_tag:-}" ]] && docker image rm "$backend_rollback_tag" >/dev/null 2>&1 || true
  [[ -n "${frontend_rollback_tag:-}" ]] && docker image rm "$frontend_rollback_tag" >/dev/null 2>&1 || true
}
verify_rollback_ids() {
  local actual_backend actual_frontend
  [[ -f "$STATE_FILE" ]] || return 1
  # shellcheck disable=SC1090
  source "$STATE_FILE"
  actual_backend=$(docker inspect -f '{{.Image}}' springboot-backend 2>/dev/null || true)
  actual_frontend=$(docker inspect -f '{{.Image}}' vite-frontend 2>/dev/null || true)
  [[ "$actual_backend" == "$backend_image" && "$actual_frontend" == "$frontend_image" ]]
}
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
    image: $backend_tag
  frontend:
    image: $frontend_tag
EOF
    fi
    $DOCKER_COMPOSE "${PROJECT_ARGS[@]}" -f "$ROLLBACK" up -d --no-deps --no-build --pull never backend frontend || true
    if wait_backend && wait_frontend && verify_rollback_ids; then
      echo "Application image rollback succeeded; database and schema were not rolled back." >&2
      rm -f "$STATE_FILE"
      remove_rollback_tags || true
      ROLLBACK_VERIFIED=1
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

# Snapshot and reconcile any interrupted transaction before fetching a new manifest.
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
    backend_id=$(docker inspect -f '{{.Image}}' springboot-backend 2>/dev/null || true)
    frontend_id=$(docker inspect -f '{{.Image}}' vite-frontend 2>/dev/null || true)
    RECOVERY_BACKEND_TAG=${backend_tag:-}
    RECOVERY_FRONTEND_TAG=${frontend_tag:-}
    if [[ "$current_db" == "$RECOVERY_DATABASE_ID" ]] && \
       { [[ "$backend_state" != running ]] || [[ "$frontend_state" != running ]] || \
         [[ "$backend_id" != "$RECOVERY_BACKEND_IMAGE" ]] || [[ "$frontend_id" != "$RECOVERY_FRONTEND_IMAGE" ]]; }; then
      RECOVER_PENDING=1
    elif [[ "$current_db" == "$RECOVERY_DATABASE_ID" ]]; then
      rm -f "$STATE_FILE"
      remove_rollback_tags || true
    else
      die 'database container identity changed since interrupted update; preserving rollback state for manual recovery'
    fi
  else
    die 'incomplete interrupted update state; preserving it for manual recovery'
  fi
fi

if [[ "$RECOVER_PENDING" == 1 ]]; then
  RECOVERY_MANIFEST_AVAILABLE=0
  curl --fail --silent --show-error --location --retry 1 --connect-timeout 5 --max-time 10 "$MANIFEST_URL" -o "$MANIFEST" 2>/dev/null && RECOVERY_MANIFEST_AVAILABLE=1 || true
  RECOVERY_MODE=1
  backend=''
  frontend=''
  source_commit=${RECOVERY_SOURCE_COMMIT:-interrupted}
  arch_raw=$(docker info --format '{{.Architecture}}' 2>/dev/null || true)
  arch=$(normalize_arch "$arch_raw") || die "cannot determine supported host architecture: $arch_raw"
else
  RECOVERY_MODE=0
  curl --fail --silent --show-error --location --retry 3 --connect-timeout 10 --max-time 30 "$MANIFEST_URL" -o "$MANIFEST" || die 'stable image manifest could not be fetched; no service was changed'
  source_commit=$(jq -er '.sourceCommit | select(test("^[0-9a-f]{40}$"))' "$MANIFEST") || die 'invalid sourceCommit in stable manifest'
  schema_version=$(jq -er '.schemaVersion | select(. == 1)' "$MANIFEST") || die 'unsupported manifest schemaVersion'
  frontend=$(jq -er '.images.frontend | select(.repository == "ghcr.io/cat-s-n/vite-frontend" and (.digest|test("^sha256:[a-f0-9]{64}$")) and (.reference == (.repository + "@" + .digest))) | .reference' "$MANIFEST") || die 'invalid frontend image reference'
  backend=$(jq -er '.images.backend | select(.repository == "ghcr.io/cat-s-n/springboot-backend" and (.digest|test("^sha256:[a-f0-9]{64}$")) and (.reference == (.repository + "@" + .digest))) | .reference' "$MANIFEST") || die 'invalid backend image reference'
fi

arch_raw=$(docker info --format '{{.Architecture}}' 2>/dev/null || true)
arch=$(normalize_arch "$arch_raw") || die "cannot determine supported host architecture: $arch_raw"
if [[ "$RECOVERY_MODE" == 0 ]]; then
  jq -e --arg platform "linux/$arch" '.platforms | index($platform) != null' "$MANIFEST" >/dev/null || die 'manifest does not support this host platform'
fi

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
if [[ "$RECOVER_PENDING" == 1 ]]; then
  backend_old=$RECOVERY_BACKEND_IMAGE
  frontend_old=$RECOVERY_FRONTEND_IMAGE
  backend_rollback_tag=$RECOVERY_BACKEND_TAG
  frontend_rollback_tag=$RECOVERY_FRONTEND_TAG
  [[ $(docker image inspect -f '{{.Id}}' "$backend_rollback_tag") == "$backend_old" ]] || die 'recorded backend rollback tag is missing or changed; preserving state'
  [[ $(docker image inspect -f '{{.Id}}' "$frontend_rollback_tag") == "$frontend_old" ]] || die 'recorded frontend rollback tag is missing or changed; preserving state'
else
  backend_old=$(docker inspect -f '{{.Image}}' springboot-backend)
  frontend_old=$(docker inspect -f '{{.Image}}' vite-frontend)
  backend_rollback_tag="local/cat-tunnel-panel-backend:rollback-${ROLLBACK_TAG_SUFFIX}"
  frontend_rollback_tag="local/cat-tunnel-panel-frontend:rollback-${ROLLBACK_TAG_SUFFIX}"
  docker image tag "$backend_old" "$backend_rollback_tag" || die 'could not preserve backend rollback image locally'
  docker image tag "$frontend_old" "$frontend_rollback_tag" || die 'could not preserve frontend rollback image locally'
  [[ $(docker image inspect -f '{{.Id}}' "$backend_rollback_tag") == "$backend_old" ]] || die 'backend rollback tag does not match recorded image ID'
  [[ $(docker image inspect -f '{{.Id}}' "$frontend_rollback_tag") == "$frontend_old" ]] || die 'frontend rollback tag does not match recorded image ID'
fi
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
    image: $backend_rollback_tag
  frontend:
    image: $frontend_rollback_tag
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
  db=$(docker exec springboot-backend printenv DB_NAME) || return 1
  user=$(docker exec springboot-backend printenv DB_USER) || return 1
  pass=$(docker exec springboot-backend printenv DB_PASSWORD) || return 1
  local deadline=$((SECONDS + UPDATE_TIMEOUT)) schema_ready=0 http_ready=0
  while (( SECONDS < deadline )); do
    local query_result
    query_result=$(docker exec -e MYSQL_PWD="$pass" gost-mysql mysql -N -u "$user" "$db" -e \
      "SELECT IF(COUNT(*)=3,1,0) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('user','node','user_tunnel')" 2>/dev/null) || query_result=''
    if [[ "$query_result" == 1 ]]; then
      schema_ready=1
      for pair in 'user:user' 'user:pwd' 'user:quantumult_x_enabled' 'forward:client_link' 'node:version' 'inbound_user:sub_token'; do
        table=${pair%%:*}; column=${pair#*:}
        query_result=$(docker exec -e MYSQL_PWD="$pass" gost-mysql mysql -N -u "$user" "$db" -e \
          "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='$table' AND column_name='$column'" 2>/dev/null) || query_result=''
        if [[ "$query_result" != 1 ]]; then
          schema_ready=0
          break
        fi
      done
    fi
    local http_body
    http_body=$(curl --fail --silent --show-error --max-time 5 "http://127.0.0.1:${BACKEND_PORT:-6365}/flow/test" 2>/dev/null) || http_body=''
    if [[ "$http_body" == *[Tt][Ee][Ss][Tt]* ]]; then
      http_ready=1
    fi
    [[ "$schema_ready" == 1 && "$http_ready" == 1 ]] && break
    schema_ready=0
    http_ready=0
    sleep 3
  done
  [[ "$schema_ready" == 1 && "$http_ready" == 1 ]] || return 1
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
    local html
    html=$(curl --fail --silent --show-error --max-time 5 "http://127.0.0.1:${FRONTEND_PORT:-6366}/" 2>/dev/null) || html=''
    if [[ "$html" == *'<html'* || "$html" == *'<HTML'* ]]; then
      return 0
    fi
    sleep 3
  done
  return 1
}

# Interrupted recovery uses the durable exact old image tags; finish it before retrying.
if [[ "$RECOVERY_MODE" == 1 ]]; then
  cat > "$ROLLBACK" <<EOF
services:
  backend:
    image: $RECOVERY_BACKEND_TAG
  frontend:
    image: $RECOVERY_FRONTEND_TAG
EOF
  $DOCKER_COMPOSE "${PROJECT_ARGS[@]}" -f "$ROLLBACK" up -d --no-deps --no-build --pull never backend frontend || die 'interrupted update recovery could not start old app images'
  if ! wait_backend || ! wait_frontend || ! verify_rollback_ids; then die 'interrupted update recovery failed readiness or image ID checks'; fi
  [[ $(docker inspect -f '{{.Id}}' gost-mysql) == "$RECOVERY_DATABASE_ID" ]] || die 'database identity changed during interrupted recovery'
  rm -f "$STATE_FILE"
  remove_rollback_tags || true
  echo "Previous app images restored; database not restored. Verify login and subscription before retrying."
  if [[ "$RECOVERY_MANIFEST_AVAILABLE" != 1 ]]; then die 'old pair recovered; stable manifest is unavailable, retry when network returns'; fi
  exit 0
fi

# Fetch and validate the complete pair before recording state or changing services.
dc pull backend frontend || die 'digest-pinned image pre-pull failed; existing services remain running'
dc config --quiet || die 'digest override does not parse; existing services remain running'

STATE_TEMP="$STATE_FILE.tmp.$$"
umask 077
cat > "$STATE_TEMP" <<EOF
source_commit=$source_commit
backend_image=$backend_old
frontend_image=$frontend_old
backend_tag=$backend_rollback_tag
frontend_tag=$frontend_rollback_tag
database_container_id=$db_id_before
EOF
mv -f "$STATE_TEMP" "$STATE_FILE"

STARTED=1
dc up -d --no-deps --no-build backend || die 'new backend could not be started'
wait_backend || die 'new backend database/schema/API readiness failed'
dc up -d --no-deps --no-build frontend || die 'new frontend could not be started'
wait_frontend || die 'new frontend HTTP readiness failed'
[[ $(docker inspect -f '{{.Id}}' gost-mysql) == "$db_id_before" ]] || die 'database container identity changed during app update'
rm -f "$STATE_FILE"
remove_rollback_tags || true
ROLLBACK_VERIFIED=1
echo "Updated application pair for $source_commit. Previous app images: backend=$backend_old frontend=$frontend_old; DB remains online and unchanged."
