#!/usr/bin/env bash
set -Eeuo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
DOCKER_COMPOSE=${DOCKER_COMPOSE_COMMAND:-docker compose}
TMP=$(mktemp -d)
NAME="tms-client-test-$$"
cleanup(){
  if [[ -f "$TMP/panel/docker-compose.yml" ]]; then $DOCKER_COMPOSE -p "$NAME" -f "$TMP/panel/docker-compose.yml" --env-file "$TMP/panel/.env" down -v --remove-orphans >/dev/null 2>&1 || true; fi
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
curl -fsS http://127.0.0.1:26365/flow/test | grep -qi test
curl -fsS http://127.0.0.1:26366/ | grep -qi '<html'
login=$(curl -fsS -H 'Content-Type: application/json' -d '{"username":"admin_user","password":"admin_user"}' http://127.0.0.1:26365/api/v1/user/login)
echo "$login" | jq -e '.code == 0' >/dev/null
subscription=$(curl -fsS http://127.0.0.1:26365/api/v1/open_api/sub?token=synthetic-sub-token-1234567890)
[[ -n "$subscription" ]]
echo "$subscription" | base64 -d | grep -q "vless://"
db_before=$(docker inspect -f '{{.Id}}' gost-mysql)
backend_before=$(docker inspect -f '{{.Id}}' springboot-backend)
frontend_before=$(docker inspect -f '{{.Id}}' vite-frontend)
if "$ROOT/tools/safe-panel-update.sh" >/dev/null 2>&1; then echo 'expected manifest failure'; exit 1; fi
[[ $(docker inspect -f '{{.Id}}' gost-mysql) == "$db_before" ]]
[[ $(docker inspect -f '{{.Id}}' springboot-backend) == "$backend_before" ]]
[[ $(docker inspect -f '{{.Id}}' vite-frontend) == "$frontend_before" ]]
echo 'isolated Docker Compose: MySQL 5.7, synthetic login/subscription fixture, manifest failure preserved all container IDs'
