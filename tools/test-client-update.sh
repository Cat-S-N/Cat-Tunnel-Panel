#!/usr/bin/env bash
set -Eeuo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TMP=$(mktemp -d)
NAME="tms-client-test-$$"
cleanup(){
  for c in gost-mysql springboot-backend vite-frontend; do podman rm -f "$c" >/dev/null 2>&1 || true; done
  podman volume rm "$NAME-mysql" >/dev/null 2>&1 || true
  if [[ -n "${KEEP_TEST_DIR:-}" ]]; then rm -rf "$KEEP_TEST_DIR"; fi
  rm -rf "$TMP"
}
trap cleanup EXIT
mkdir -p "$TMP/panel"
cat > "$TMP/panel/gost.sql" <<'SQL'
CREATE TABLE `user` (`id` int NOT NULL AUTO_INCREMENT,`user` varchar(100) NOT NULL,`pwd` varchar(100) NOT NULL,`role_id` int NOT NULL,`exp_time` bigint NOT NULL,`flow` bigint NOT NULL,`in_flow` bigint NOT NULL DEFAULT 0,`out_flow` bigint NOT NULL DEFAULT 0,`flow_reset_time` bigint NOT NULL,`num` int NOT NULL,`all_sub_token` varchar(64),`created_time` bigint NOT NULL,`updated_time` bigint,`status` int NOT NULL,`quantumult_x_enabled` tinyint NOT NULL DEFAULT 0,`managed_nodes` varchar(512),PRIMARY KEY (`id`));
INSERT INTO `user` (`user`,`pwd`,`role_id`,`exp_time`,`flow`,`in_flow`,`out_flow`,`flow_reset_time`,`num`,`all_sub_token`,`created_time`,`status`) VALUES ('admin_user','3c85cdebade1c51cf64ca9f3c09d182d',0,2727251700000,99999,0,0,1,99999,'synthetic-sub-token-1234567890',1748914865000,1);
CREATE TABLE `node` (`id` int NOT NULL AUTO_INCREMENT,`name` varchar(100) NOT NULL,`secret` varchar(100) NOT NULL,`ip` text,`server_ip` varchar(100) NOT NULL,`port_sta` int NOT NULL,`port_end` int NOT NULL,`version` varchar(100),`http` int NOT NULL DEFAULT 0,`tls` int NOT NULL DEFAULT 0,`socks` int NOT NULL DEFAULT 0,`domain` varchar(255),`server_ipv6` varchar(64),`ipv6_sub` tinyint NOT NULL DEFAULT 0,`ipv6_dual` tinyint NOT NULL DEFAULT 0,PRIMARY KEY (`id`));
CREATE TABLE `user_tunnel` (`id` int NOT NULL AUTO_INCREMENT,`user_id` int,`tunnel_id` int,PRIMARY KEY (`id`));
CREATE TABLE `forward` (`id` int NOT NULL AUTO_INCREMENT,`user_id` int NOT NULL,`client_link` varchar(1024),PRIMARY KEY (`id`));
CREATE TABLE `inbound` (`id` int NOT NULL AUTO_INCREMENT,`node_id` int,`tag` varchar(100),`protocol` varchar(50),`listen_port` int,`security` varchar(20) DEFAULT 'reality',`sni` varchar(255),`dest` varchar(255),`public_key` varchar(255),`private_key` varchar(255),`short_id` varchar(100),`config_json` longtext,`remark` varchar(255),`status` int NOT NULL DEFAULT 1,`created_time` bigint NOT NULL,`updated_time` bigint,PRIMARY KEY (`id`));
CREATE TABLE `inbound_user` (`id` int NOT NULL AUTO_INCREMENT,`inbound_id` int NOT NULL,`user_id` int NOT NULL,`uuid` varchar(100),`password` varchar(255),`gost_forward_id` int,`sub_token` varchar(100),`status` int NOT NULL DEFAULT 1,`created_time` bigint NOT NULL,PRIMARY KEY (`id`));
CREATE TABLE `inbound_line` (`id` int NOT NULL AUTO_INCREMENT,`user_id` int NOT NULL,`node_id` int NOT NULL,`landing_id` int,`sub_token` varchar(100),`flow` bigint,`exp_time` bigint,`status` int NOT NULL DEFAULT 1,`created_time` bigint NOT NULL,`updated_time` bigint,PRIMARY KEY (`id`));
SQL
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
export DOCKER_COMPOSE_COMMAND='podman compose' TMS_SMOKE_USERNAME=admin_user TMS_SMOKE_PASSWORD=admin_user TMS_SMOKE_SUB_TOKEN=synthetic-sub-token-1234567890
cd "$TMP/panel"
# The repository seed is a synthetic isolated fixture; add columns introduced by
# the current additive backend migrations so this DB matches the declared schema.
podman compose -f docker-compose.yml --env-file .env up -d mysql
for i in $(seq 1 60); do
  if podman exec gost-mysql mysqladmin ping -uroot -ptms_test_password --silent >/dev/null 2>&1; then break; fi
  sleep 2
done
podman exec -i gost-mysql mysql -uroot -ptms_test_password tms_test < "$TMP/panel/gost.sql"
podman compose -f docker-compose.yml --env-file .env up -d backend frontend
for i in $(seq 1 60); do
  if curl -fsS http://127.0.0.1:26365/flow/test >/dev/null 2>&1; then break; fi
  sleep 2
done
curl -fsS http://127.0.0.1:26365/flow/test | grep -qi test
curl -fsS http://127.0.0.1:26366/ | grep -qi '<html'
login=$(curl -fsS -H 'Content-Type: application/json' -d '{"username":"admin_user","password":"admin_user"}' http://127.0.0.1:26365/api/v1/user/login)
echo "$login" | jq -e '.code == 0' >/dev/null
curl -fsS http://127.0.0.1:26365/api/v1/open_api/sub?token=synthetic-sub-token-1234567890 >/dev/null
db_before=$(podman inspect -f '{{.Id}}' gost-mysql)
backend_before=$(podman inspect -f '{{.Id}}' springboot-backend)
frontend_before=$(podman inspect -f '{{.Id}}' vite-frontend)
if "$ROOT/tools/safe-panel-update.sh" >/dev/null 2>&1; then echo 'expected manifest failure'; exit 1; fi
[[ $(podman inspect -f '{{.Id}}' gost-mysql) == "$db_before" ]]
[[ $(podman inspect -f '{{.Id}}' springboot-backend) == "$backend_before" ]]
[[ $(podman inspect -f '{{.Id}}' vite-frontend) == "$frontend_before" ]]
echo 'isolated Podman: mysql 5.7, backend login endpoint, frontend HTTP online; manifest failure preserved all container IDs'
