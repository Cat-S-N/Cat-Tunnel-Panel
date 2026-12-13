# 中转线路流量倍率

超级管理员可在「中转」页按前置机与落地组合设置倍率。范围为 0–100，最多一位小数，留空沿用原隧道倍率。该值适用于这条线路的所有车友及协议。0 倍表示新区间扣量为零，已有用量、配额和到期仍参与原有检查。

面板从转发关联的 `inbound_user` 和 `inbound` 查出线路，再按 `(node_id, landing_id)` 取倍率。线路配额仍按 `(user_id, node_id, landing_id)` 汇总对应转发的用量。直连、普通隧道和沿用隧道倍率的中转继续使用 `tunnel.trafficRatio`，单双向系数与每方向取整规则沿用原逻辑。启动迁移只增加倍率历史和上报序号两张表，已有计量、配额、到期、分配和 token 保存在原表。

## 计量切换

- 已升级的节点按服务实例和 TCP/UDP 生成独立序列。每条样本携带采样区间开始时间、实例 ID 和序号。面板按区间开始时间选择当时的倍率。跨越保存时刻的区间沿用原倍率，从首个完整新区间起应用新值。重试拥堵会延长当前区间。
- 同一样本即使跨过倍率变更后才送达，也按原区间计量。面板在同一个 InnoDB 事务里提交样本序号和用量。收到 `ok` 后节点才释放待确认样本。节点服务重建后用新实例 ID 和新序号上报。
- 旧节点只有 `n/u/d`，继续按隧道倍率扣量。旧面板能读取新节点包中的 `n/u/d` 并返回 `ok`，仍执行旧版的扣量与重试行为。端到端去重需要新版面板与新版节点同时在线；旧协议遇到已入账但响应丢失时缺少去重标识。
- 节点和数据库主机需同步时钟。建议在低流量窗口设置倍率，等在途样本和跨界区间按原价入账，再用一笔可测量的新连接验收。待确认样本保存在节点内存，重启或重建服务前先排空；已经提交的用量存在数据库。

## Rak 上线与回滚

1. 在管理员维护窗口保存数据库一致性备份（`mysqldump --single-transaction`）、Compose 与环境配置、目前前后端镜像 digest，以及各节点正在运行的 GOST 二进制和 `/etc/gost` 配置。记录日本、新加坡和洛杉矶的 13 组真实线路 ID 及同机直连基线。保留发布版本、二进制校验值和保护好的备份。
2. 用同一提交的配对前后端镜像先升级面板。保留当前 MySQL 实例和卷。确认启动已建 `relay_traffic_ratio` 与 `traffic_report_cursor`，旧节点仍按 1 倍扣量，原订阅可拉取。让每台前置机旧版 GOST 先跑完在途上报，再逐台换为该提交发布的混合版 GOST。确认节点重连，在隔离的测试车友上产生少量流量，查看该节点的 `traffic_report_cursor` 序号前进。
3. 从一组线路试点，在中转卡片保存 2 倍。在新采样区间内产生可测上报，按转发 ID 比对面板实际接收的原始上下行样本与 `forward`、`user` 的用量增量。用同一前置机上的直连和另一既有线路做对照，验证直连 1 倍和对照线路当前倍率。抽查原配额、到期时间、原订阅链接及返回的节点。按同样步骤完成剩余 12 组并记录结果。
4. 只需回退倍率时，在新版面板逐条清空这次设置。等旧区间和待确认样本入账，再验证中转与直连均按当前 Rak 隧道的 1 倍扣量。若需要回退程序，先停止测试流量并留出低流量维护窗口排空样本，在当前数据库上换回应用镜像。需要换回节点二进制时，用备份文件逐台恢复，核对在线状态和计量。保留当前 MySQL 卷和两张新增表，已入账的新用量随库保留；升级前快照留作灾难恢复。紧急回退时若无法先清空，下一次升级后应核对仍保存的倍率并在恢复接入前处理。

## 隔离复测

准备 Go 1.23.4、JDK 21、Maven、Node 和 Podman。在仓库根目录运行下面的命令。数据库发布到随机 loopback 端口，测试只接受名称为 `relay_ratio_test` 的 loopback 数据库，并会清理该库中的合成夹具表。

```bash
podman run -d --rm --name relay-ratio-test-db -p 127.0.0.1::3306 \
  -e MYSQL_ROOT_PASSWORD=relay-test-root -e MYSQL_DATABASE=relay_ratio_test \
  -e MYSQL_USER=relay_test -e MYSQL_PASSWORD=relay-test-password mysql:5.7
# 容器初始化完成后执行
relay_db_port=$(podman port relay-ratio-test-db 3306/tcp | awk -F: '{print $NF}')
RELAY_RATIO_MYSQL_URL="jdbc:mysql://127.0.0.1:${relay_db_port}/relay_ratio_test?useSSL=false&allowPublicKeyRetrieval=true" \
RELAY_RATIO_MYSQL_USER=relay_test RELAY_RATIO_MYSQL_PASSWORD=relay-test-password \
mvn -B -f springboot-backend/pom.xml test
podman stop relay-ratio-test-db

traffic_test_dir=$(mktemp -d)
(cd go-gost && go test -mod=mod -race -c -o "$traffic_test_dir/reporter.test" github.com/go-gost/x/service)
printf '{}\n' > "$traffic_test_dir/config.json"
(cd "$traffic_test_dir" && ./reporter.test -test.v)

(cd vite-frontend && npm ci --legacy-peer-deps && npm test && npm run build)
```

MySQL 5.7 用例用同一协议隧道验证直连 1 倍、两条既有中转 2 倍、单条调到 3 倍、切换前后和重试、清空后恢复 1 倍。用例还覆盖同落地跨节点、TCP/UDP 和服务重建、提交中途失败后重试、并发重试、升级后的新分配、历史用量、配额与到期停用，以及原线路与聚合订阅。Go 竞态测试用回环 HTTP 模拟已接收样本但响应丢失，并检查重试载荷和并发计数守恒。

额外实测用本提交和升级前 `92b2063` 各构建的面板 JAR，依次连接同一个隔离 MySQL。每次对同一台前置机的两个服务用纯 HTTP 提交上行 7、下行 14。新版每个样本重复提交一次。以下为数据库中的 `(下行, 上行)`，三次读取同一个中转订阅 token 得到相同内容。

| 面板 | 直连累计 | 中转累计 |
| --- | --- | --- |
| 新版 | (231, 453) → (245, 460) | (263, 470) → (291, 484) |
| 回退到原版 | (245, 460) → (259, 467) | (291, 484) → (305, 491) |
| 再切回新版 | (259, 467) → (273, 474) | (305, 491) → (333, 505) |
