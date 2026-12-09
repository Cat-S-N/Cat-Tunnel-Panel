#!/usr/bin/env bash
set -Eeuo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
DOCKER_COMPOSE=${DOCKER_COMPOSE_COMMAND:-docker compose}
TMP=$(mktemp -d)
NAME="tms-client-test-$$"
cleanup(){
  if [[ -f "$TMP/panel/docker-compose.yml" ]]; then $DOCKER_COMPOSE -p "$NAME" -f "$TMP/panel/docker-compose.yml" --env-file "$TMP/panel/.env" down -v --remove-orphans >/dev/null 2>&1 || true; fi
  if [[ -d "$TMP/panel" ]]; then docker image rm localhost:25000/tms/backend:old localhost:25000/tms/backend:failed localhost:25000/tms/frontend:old >/dev/null 2>&1 || true; fi
  if [[ -n "${KEEP_TEST_DIR:-}" ]]; then rm -rf "$KEEP_TEST_DIR"; fi
  rm -rf "$TMP"
}
trap cleanup EXIT
mkdir -p "$TMP/panel"
cp "$ROOT/gost.sql" "$TMP/panel/gost.sql"
cat > "$TMP/panel/docker-compose.yml" <<YML
services:
  mysql:
    image: mysql:5.7
    container_name: gost-mysql
    environment:
      MYSQL_ROOT_PASSWORD: tms_test_password
      MYSQL_DATABASE: tms_test
      MYSQL_USER: tms_test
      MYSQL_PASSWORD: tms_test_password
    healthcheck:
      test: ["CMD", "mysqladmin", "ping", "-h", "localhost"]
      interval: 2s
      retries: 20
    volumes:
      - mysql_data:/var/lib/mysql
    ports: ["23306:3306"]
  backend:
    image: ghcr.io/cat-s-n/springboot-backend:latest
    container_name: springboot-backend
    environment:
      DB_HOST: mysql
      DB_NAME: tms_test
      DB_USER: tms_test
      DB_PASSWORD: tms_test_password
      JWT_SECRET: tms-isolated-test-jwt-secret-key
      LOG_DIR: /tmp
    ports: ["26365:6365"]
    depends_on: [mysql]
  frontend:
    image: ghcr.io/cat-s-n/vite-frontend:latest
    container_name: vite-frontend
    ports: ["26366:80"]
    depends_on: [backend]
  registry:
    image: registry:2
    ports: ["25000:5000"]
volumes:
  mysql_data:
    name: $NAME-mysql
YML
cat > "$TMP/panel/.env" <<'ENV'
DB_NAME=tms_test
DB_USER=tms_test
DB_PASSWORD=tms_test_password
JWT_SECRET=tms-isolated-test-jwt-secret-key
FRONTEND_PORT=26366
BACKEND_PORT=26365
ENV
export TMS_COMPOSE_FILE="$TMP/panel/docker-compose.yml" TMS_ENV_FILE="$TMP/panel/.env" TMS_UPDATE_STATE_DIR="$TMP/state" TMS_UPDATE_LOCK="$TMP/update.lock" TMS_MANIFEST_URL="https://example.invalid/no-manifest"
export DOCKER_COMPOSE_COMMAND="docker compose -p $NAME" TMS_SMOKE_USERNAME=admin_user TMS_SMOKE_PASSWORD=admin_user TMS_SMOKE_SUB_TOKEN=synthetic-sub-token-1234567890
cd "$TMP/panel"
# The repository seed is a synthetic isolated fixture; add columns introduced by
# the current additive backend migrations so this DB matches the declared schema.
docker compose -p "$NAME" -f docker-compose.yml --env-file .env up -d mysql
for i in $(seq 1 60); do
  if docker exec gost-mysql mysql -uroot -ptms_test_password -N -e 'SELECT 1' >/dev/null 2>&1; then break; fi
  sleep 2
done
docker exec gost-mysql mysql -uroot -ptms_test_password -N -e 'SELECT 1' >/dev/null
docker exec -i gost-mysql mysql -uroot -ptms_test_password tms_test < "$TMP/panel/gost.sql" || {
  echo 'project gost.sql is not safely replayable as a one-shot integration fixture' >&2
  exit 1
}
docker exec gost-mysql mysql -uroot -ptms_test_password tms_test -e "
ALTER TABLE user ADD COLUMN quantumult_x_enabled TINYINT NOT NULL DEFAULT 0;
ALTER TABLE node ADD COLUMN server_ipv6 VARCHAR(64) NULL, ADD COLUMN ipv6_sub TINYINT NOT NULL DEFAULT 0, ADD COLUMN ipv6_dual TINYINT NOT NULL DEFAULT 0;
ALTER TABLE forward ADD COLUMN client_link VARCHAR(1024) NULL;
ALTER TABLE user ADD COLUMN managed_nodes VARCHAR(512) NULL;
INSERT INTO node (id,name,secret,server_ip,port_sta,port_end,version,http,tls,socks,created_time,status) VALUES (9001,'Synthetic Node','synthetic-secret','203.0.113.20',20000,30000,'test',0,0,0,1748914865000,1);
INSERT INTO tunnel (id,name,in_node_id,in_ip,out_node_id,out_ip,type,protocol,flow,created_time,updated_time,status) VALUES (9001,'Synthetic Tunnel',9001,'203.0.113.20',9001,'203.0.113.20',1,'tcp',1,1748914865000,1748914865000,1);
INSERT INTO forward (id,user_id,user_name,name,tunnel_id,in_port,out_port,remote_addr,strategy,created_time,updated_time,status,inx) VALUES (9001,1,'admin_user','Synthetic Forward',9001,24443,443,'203.0.113.20:443','fifo',1748914865000,1748914865000,1,0);
INSERT INTO inbound (id,node_id,tag,protocol,listen_port,security,sni,dest,public_key,private_key,short_id,config_json,remark,status,created_time) VALUES (9001,9001,'synthetic-vless','vless',8443,'reality','example.com','example.com:443','AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA','test-private','0123456789abcdef','{}','Synthetic VLESS',1,1748914865000);
INSERT INTO inbound_user (id,inbound_id,user_id,uuid,password,gost_forward_id,sub_token,status,created_time) VALUES (9001,9001,1,'11111111-1111-4111-8111-111111111111','synthetic-password',9001,'synthetic-sub-token-1234567890',1,1748914865000);
INSERT INTO inbound_line (id,user_id,node_id,landing_id,sub_token,flow,exp_time,status,created_time) VALUES (9001,1,9001,NULL,'synthetic-sub-token-1234567890',0,2727251700000,1,1748914865000);
"
docker compose -p "$NAME" -f docker-compose.yml --env-file .env up -d backend frontend
for i in $(seq 1 60); do
  if curl -fsS http://127.0.0.1:26365/flow/test >/dev/null 2>&1; then break; fi
  sleep 2
done
docker compose -p "$NAME" -f docker-compose.yml --env-file .env up -d registry
for i in $(seq 1 30); do curl -fsS http://127.0.0.1:25000/v2/ >/dev/null && break; sleep 1; done
docker tag ghcr.io/cat-s-n/springboot-backend:latest localhost:25000/tms/backend:old
docker tag ghcr.io/cat-s-n/vite-frontend:latest localhost:25000/tms/frontend:old
backend_push=$(docker push localhost:25000/tms/backend:old 2>&1)
printf '%s\n' "$backend_push"
frontend_push=$(docker push localhost:25000/tms/frontend:old 2>&1)
printf '%s\n' "$frontend_push"
backend_digest=$(sed -nE 's/.*digest: (sha256:[a-f0-9]{64}).*/\1/p' <<<"$backend_push" | tail -n1)
frontend_digest=$(sed -nE 's/.*digest: (sha256:[a-f0-9]{64}).*/\1/p' <<<"$frontend_push" | tail -n1)
[[ "$backend_digest" =~ ^sha256:[a-f0-9]{64}$ && "$frontend_digest" =~ ^sha256:[a-f0-9]{64}$ ]]
backend_health=$(curl -fsS http://127.0.0.1:26365/flow/test)
[[ "$backend_health" == *[Tt][Ee][Ss][Tt]* ]]
frontend_html=$(curl -fsS http://127.0.0.1:26366/)
[[ "$frontend_html" == *'<html'* || "$frontend_html" == *'<HTML'* ]]
login=$(curl -fsS -H 'Content-Type: application/json' -d '{"username":"admin_user","password":"admin_user"}' http://127.0.0.1:26365/api/v1/user/login)
echo "$login" | jq -e '.code == 0' >/dev/null
subscription=$(curl -fsS http://127.0.0.1:26365/api/v1/open_api/sub?token=synthetic-sub-token-1234567890)
[[ -n "$subscription" ]]
echo "$subscription" | base64 -d | grep -q "vless://"
db_before=$(docker inspect -f '{{.Id}}' gost-mysql)
backend_before=$(docker inspect -f '{{.Id}}' springboot-backend)
frontend_before=$(docker inspect -f '{{.Id}}' vite-frontend)
backend_image_before=$(docker inspect -f '{{.Image}}' springboot-backend)
frontend_image_before=$(docker inspect -f '{{.Image}}' vite-frontend)
assert_old_pair_healthy(){
  [[ $(docker inspect -f '{{.Id}}' gost-mysql) == "$db_before" ]]
  [[ $(docker inspect -f '{{.Image}}' springboot-backend) == "$backend_image_before" ]]
  [[ $(docker inspect -f '{{.Image}}' vite-frontend) == "$frontend_image_before" ]]
  curl -fsS http://127.0.0.1:26365/flow/test >/dev/null
  local login restored_sub
  login=$(curl -fsS -H 'Content-Type: application/json' -d '{"username":"admin_user","password":"admin_user"}' http://127.0.0.1:26365/api/v1/user/login)
  echo "$login" | jq -e '.code == 0' >/dev/null
  restored_sub=$(curl -fsS http://127.0.0.1:26365/api/v1/open_api/sub?token=synthetic-sub-token-1234567890)
  [[ -n "$restored_sub" ]]
  [[ $(echo "$restored_sub" | base64 -d) == *'vless://'* ]]
}

cat > "$TMP/panel/Dockerfile.failed-backend" <<'DOCKERFILE'
FROM localhost:25000/tms/backend:old
ENTRYPOINT ["/bin/sh", "-c", "exit 42"]
DOCKERFILE
docker build -f "$TMP/panel/Dockerfile.failed-backend" -t localhost:25000/tms/backend:failed "$TMP/panel"
broken_push=$(docker push localhost:25000/tms/backend:failed 2>&1)
printf '%s\n' "$broken_push"
broken_digest=$(sed -nE 's/.*digest: (sha256:[a-f0-9]{64}).*/\1/p' <<<"$broken_push" | tail -n1)
[[ "$broken_digest" =~ ^sha256:[a-f0-9]{64}$ ]]

# Test-only helper copy: retain production validation and switch logic; redirect
# only repository constants to the disposable job registry.
cp "$ROOT/tools/safe-panel-update.sh" "$TMP/panel/safe-panel-update-test.sh"
chmod 700 "$TMP/panel/safe-panel-update-test.sh"
sed -i 's#ghcr.io/cat-s-n/springboot-backend#localhost:25000/tms/backend#g; s#ghcr.io/cat-s-n/vite-frontend#localhost:25000/tms/frontend#g' "$TMP/panel/safe-panel-update-test.sh"
export TMS_HELPER_UNDER_TEST="$TMP/panel/safe-panel-update-test.sh"
write_manifest(){
  jq -n --arg commit "$(git -C "$ROOT" rev-parse HEAD)" --arg backend "$1" --arg frontend "$2" \
    '{schemaVersion:1,sourceCommit:$commit,platforms:["linux/amd64","linux/arm64"],images:{backend:{repository:"localhost:25000/tms/backend",digest:$backend,reference:("localhost:25000/tms/backend@"+$backend)},frontend:{repository:"localhost:25000/tms/frontend",digest:$frontend,reference:("localhost:25000/tms/frontend@"+$frontend)}}}' > "$TMP/panel/stable.json"
  export TMS_MANIFEST_URL="file://$TMP/panel/stable.json"
}

write_manifest "$backend_digest" "sha256:$(printf '0%.0s' {1..64})"
if "$TMS_HELPER_UNDER_TEST" >"$TMP/pull-failure.log" 2>&1; then echo 'expected paired pull failure'; exit 1; fi
assert_old_pair_healthy
[[ $(docker inspect -f '{{.Id}}' springboot-backend) == "$backend_before" ]]
[[ $(docker inspect -f '{{.Id}}' vite-frontend) == "$frontend_before" ]]
echo 'PASS: digest pre-pull failure preserved old app IDs, DB identity, login and non-empty subscription'

write_manifest "$broken_digest" "$frontend_digest"
if "$TMS_HELPER_UNDER_TEST" >"$TMP/backend-failure.log" 2>&1; then cat "$TMP/backend-failure.log"; echo 'expected candidate backend readiness failure'; exit 1; fi
if ! grep -q 'Container springboot-backend Started' "$TMP/backend-failure.log"; then cat "$TMP/backend-failure.log" >&2; echo 'candidate backend was not started' >&2; exit 1; fi
if ! grep -q 'restoring recorded app images' "$TMP/backend-failure.log"; then cat "$TMP/backend-failure.log" >&2; echo 'rollback path was not entered' >&2; exit 1; fi
assert_old_pair_healthy
[[ ! -e "$TMS_UPDATE_STATE_DIR/rollback.env" ]]
echo 'PASS: failed candidate backend restored exact old app image IDs; DB, login and subscription verified'

backend_tag="local/cat-tunnel-panel-backend:rollback-interrupted-$NAME"
frontend_tag="local/cat-tunnel-panel-frontend:rollback-interrupted-$NAME"
docker image tag "$backend_image_before" "$backend_tag"
docker image tag "$frontend_image_before" "$frontend_tag"
mkdir -p "$TMS_UPDATE_STATE_DIR"
cat > "$TMS_UPDATE_STATE_DIR/rollback.env" <<EOF
source_commit=$(git -C "$ROOT" rev-parse HEAD)
backend_image=$backend_image_before
frontend_image=$frontend_image_before
backend_tag=$backend_tag
frontend_tag=$frontend_tag
database_container_id=$db_before
EOF
docker compose -p "$NAME" -f docker-compose.yml --env-file .env stop backend
"$TMS_HELPER_UNDER_TEST" >"$TMP/interrupted-recovery.log" 2>&1 || { cat "$TMP/interrupted-recovery.log" >&2; exit 1; }
grep -q 'Previous app images restored' "$TMP/interrupted-recovery.log"
assert_old_pair_healthy
[[ ! -e "$TMS_UPDATE_STATE_DIR/rollback.env" ]]
echo 'PASS: interrupted transaction recovered old pair before retry'

export TMS_MANIFEST_URL=https://example.invalid/no-manifest
if "$ROOT/tools/safe-panel-update.sh" >/dev/null 2>&1; then echo 'expected manifest failure'; exit 1; fi
assert_old_pair_healthy
echo 'PASS: unavailable stable manifest preserved original services'
