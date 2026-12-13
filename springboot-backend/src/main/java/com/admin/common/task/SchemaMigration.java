package com.admin.common.task;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 启动时的表结构自动迁移。
 *
 * gost.sql 只在【新装】时执行一次,已经装好的面板 tms update 只换镜像、不动表结构。
 * 所以往实体里加字段必须配一次 ALTER,否则老用户一查就 Unknown column,面板直接崩。
 *
 * 这里只做「列不存在就加」这一种最安全的迁移:先查 information_schema 确认列缺失,
 * 再执行 ADD COLUMN。幂等、可重复执行,失败也只记日志不影响启动 ——
 * 迁移挂了顶多是新功能不可用,不能连带把整个面板拖死。
 */
@Slf4j
@Component
@Order(1)
public class SchemaMigration implements ApplicationRunner {

    @Resource
    private DataSource dataSource;

    @Override
    public void run(ApplicationArguments args) {
        // Quantumult X 订阅权限开关
        addColumnIfMissing("user", "quantumult_x_enabled",
                "ALTER TABLE `user` ADD COLUMN `quantumult_x_enabled` TINYINT NOT NULL DEFAULT 0");

        // 转发机的「连接域名」:填了就用它生成节点链接,车友看到的是域名而不是车主的 IP
        addColumnIfMissing("node", "domain",
                "ALTER TABLE `node` ADD COLUMN `domain` VARCHAR(255) NULL COMMENT '连接域名(可选,留空用 server_ip)'");

        // 「全部线路」聚合订阅 token:一条链接包含该车友所有未停用线路的节点
        addColumnIfMissing("user", "all_sub_token",
                "ALTER TABLE `user` ADD COLUMN `all_sub_token` VARCHAR(64) NULL COMMENT '全部线路聚合订阅token'");

        // 分给车友的转发要能进订阅,面板就得持有一条可直接导入客户端的链接。
        // 落地的账号密码本来只存在车主本机(gost 只搬字节,凭据不上传)——
        // 这是三月明确权衡后选的:用"凭据落在面板 DB"换"车友一条 URL、增删自动同步"。
        // 只存分配给车友的那些;车主自己的转发不写这一列。
        addColumnIfMissing("forward", "client_link",
                "ALTER TABLE `forward` ADD COLUMN `client_link` VARCHAR(1024) NULL COMMENT '给车友的客户端链接(进聚合订阅用)'");

        // IPv6:服务器 v6 地址 / 订阅出 v6 节点 / 双栈
        addColumnIfMissing("node", "server_ipv6",
                "ALTER TABLE `node` ADD COLUMN `server_ipv6` VARCHAR(64) NULL COMMENT '服务器IPv6地址(可选)'");
        addColumnIfMissing("node", "ipv6_sub",
                "ALTER TABLE `node` ADD COLUMN `ipv6_sub` TINYINT NOT NULL DEFAULT 0 COMMENT '订阅出IPv6节点'");
        addColumnIfMissing("node", "ipv6_dual",
                "ALTER TABLE `node` ADD COLUMN `ipv6_dual` TINYINT NOT NULL DEFAULT 0 COMMENT 'IPv6双栈'");

        // 节点管理员权限：允许非超管用户管理指定的节点（逗号分隔的 node_id 列表）
        addColumnIfMissing("user", "managed_nodes",
                "ALTER TABLE `user` ADD COLUMN `managed_nodes` VARCHAR(512) NULL COMMENT '可管理的节点ID列表(逗号分隔)'");

        ensureTables();
    }

    /** 新增功能表按需建表（IF NOT EXISTS，异常只记日志，不阻塞面板启动） */
    private void ensureTables() {
        execDdlQuietly("""
                CREATE TABLE IF NOT EXISTS relay_traffic_ratio (
                    id BIGINT NOT NULL AUTO_INCREMENT,
                    node_id BIGINT NOT NULL,
                    landing_id BIGINT NOT NULL,
                    effective_at BIGINT NOT NULL,
                    traffic_ratio DECIMAL(4,1) NULL,
                    PRIMARY KEY (id),
                    KEY idx_relay_ratio_history (node_id, landing_id, effective_at, id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        execDdlQuietly("""
                CREATE TABLE IF NOT EXISTS traffic_report_cursor (
                    node_id BIGINT NOT NULL,
                    service_name VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    stream_id CHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    last_sequence BIGINT NOT NULL,
                    PRIMARY KEY (node_id, service_name, stream_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);

        execDdlQuietly("CREATE TABLE IF NOT EXISTS `sub_access_log` ("
                + "`id` BIGINT NOT NULL AUTO_INCREMENT,"
                + "`user_id` BIGINT NOT NULL COMMENT '车友ID',"
                + "`node_id` BIGINT NOT NULL DEFAULT 0 COMMENT '线路节点ID(0=聚合订阅)',"
                + "`sub_type` VARCHAR(16) NOT NULL COMMENT 'sub / clash / quanx',"
                + "`ip` VARCHAR(64) NOT NULL COMMENT '请求来源IP',"
                + "`user_agent` VARCHAR(255) NOT NULL DEFAULT '' COMMENT '客户端UA',"
                + "`created_time` BIGINT NOT NULL COMMENT '访问时间戳(ms)',"
                + "PRIMARY KEY (`id`),"
                + "KEY `idx_sub_log_user_time` (`user_id`, `created_time`),"
                + "KEY `idx_sub_log_time` (`created_time`)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='订阅拉取记录'");

        execDdlQuietly("CREATE TABLE IF NOT EXISTS `audit_log` ("
                + "`id` BIGINT NOT NULL AUTO_INCREMENT,"
                + "`user_id` BIGINT NULL COMMENT '操作人ID',"
                + "`username` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '操作人用户名',"
                + "`role_label` VARCHAR(32) NOT NULL DEFAULT '' COMMENT '角色标识',"
                + "`action` VARCHAR(128) NOT NULL COMMENT '操作摘要',"
                + "`method` VARCHAR(160) NOT NULL COMMENT '控制器方法',"
                + "`ip` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '操作IP',"
                + "`params` VARCHAR(1000) NOT NULL DEFAULT '' COMMENT '脱敏请求参数',"
                + "`result_code` INT NOT NULL DEFAULT 0 COMMENT '返回状态码',"
                + "`created_time` BIGINT NOT NULL COMMENT '操作时间戳(ms)',"
                + "PRIMARY KEY (`id`),"
                + "KEY `idx_audit_time` (`created_time`),"
                + "KEY `idx_audit_user` (`user_id`)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='操作审计日志'");

        // 套餐小组：独立建表，兼容 MySQL 5.7。
        execDdlQuietly("""
                CREATE TABLE IF NOT EXISTS `package_group` (
                  `id` BIGINT NOT NULL AUTO_INCREMENT,
                  `name` VARCHAR(100) NOT NULL,
                  `description` VARCHAR(512) NULL,
                  `default_speed_id` BIGINT NULL,
                  `default_line_flow` BIGINT NOT NULL DEFAULT 0,
                  `default_duration_days` INT NOT NULL DEFAULT 0,
                  `sort_order` INT NOT NULL DEFAULT 0,
                  `status` INT NOT NULL DEFAULT 1,
                  `created_time` BIGINT NOT NULL,
                  `updated_time` BIGINT NOT NULL,
                  PRIMARY KEY (`id`),
                  UNIQUE KEY `uk_package_name` (`name`)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='套餐小组'
                """);

        execDdlQuietly("""
                CREATE TABLE IF NOT EXISTS `package_group_item` (
                  `id` BIGINT NOT NULL AUTO_INCREMENT,
                  `group_id` BIGINT NOT NULL,
                  `item_type` VARCHAR(20) NOT NULL DEFAULT 'line',
                  `node_id` BIGINT NOT NULL DEFAULT 0,
                  `landing_id` BIGINT NOT NULL DEFAULT 0,
                  `tunnel_id` BIGINT NOT NULL DEFAULT 0,
                  `protocol_mode` VARCHAR(16) NOT NULL DEFAULT 'all',
                  `protocols_json` VARCHAR(512) NULL,
                  `created_time` BIGINT NOT NULL,
                  PRIMARY KEY (`id`),
                  UNIQUE KEY `uk_group_target` (`group_id`, `item_type`, `node_id`, `landing_id`, `tunnel_id`),
                  KEY `idx_package_item_line` (`node_id`, `landing_id`),
                  KEY `idx_package_item_landing` (`landing_id`)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='套餐线路'
                """);

        execDdlQuietly("""
                CREATE TABLE IF NOT EXISTS `user_package_group` (
                  `id` BIGINT NOT NULL AUTO_INCREMENT,
                  `user_id` BIGINT NOT NULL,
                  `group_id` BIGINT NOT NULL,
                  `status` INT NOT NULL DEFAULT 1,
                  `exp_time` BIGINT NULL,
                  `speed_id` BIGINT NULL,
                  `line_flow` BIGINT NULL,
                  `sync_status` VARCHAR(16) NOT NULL DEFAULT 'pending',
                  `sync_error` VARCHAR(1000) NULL,
                  `synced_time` BIGINT NULL,
                  `retry_count` INT NOT NULL DEFAULT 0,
                  `retry_after` BIGINT NULL,
                  `created_time` BIGINT NOT NULL,
                  `updated_time` BIGINT NOT NULL,
                  PRIMARY KEY (`id`),
                  UNIQUE KEY `uk_user_group` (`user_id`, `group_id`),
                  KEY `idx_package_member_group` (`group_id`),
                  KEY `idx_package_member_expiry` (`status`, `exp_time`),
                  KEY `idx_package_member_retry` (`sync_status`, `retry_after`)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户套餐绑定'
                """);

        execDdlQuietly("""
                CREATE TABLE IF NOT EXISTS `package_group_line_grant` (
                  `id` BIGINT NOT NULL AUTO_INCREMENT,
                  `user_id` BIGINT NOT NULL,
                  `node_id` BIGINT NOT NULL,
                  `landing_id` BIGINT NOT NULL DEFAULT 0,
                  `source_type` VARCHAR(16) NOT NULL,
                  `user_package_id` BIGINT NOT NULL DEFAULT 0,
                  `protocols_json` VARCHAR(2048) NULL COMMENT '手工保留的入站ID列表',
                  `release_mode` VARCHAR(8) NULL COMMENT '待回收方式，供断线或重启后继续执行',
                  `released_time` BIGINT NULL COMMENT '暂停回收完成后保留来源以复用端口',
                  `retry_after` BIGINT NULL,
                  `created_time` BIGINT NOT NULL,
                  PRIMARY KEY (`id`),
                  UNIQUE KEY `uk_user_line_source` (`user_id`, `node_id`, `landing_id`, `source_type`, `user_package_id`),
                  KEY `idx_package_grant_binding` (`user_package_id`),
                  KEY `idx_package_grant_line` (`node_id`, `landing_id`),
                  KEY `idx_package_grant_landing` (`landing_id`),
                  KEY `idx_package_grant_retry` (`retry_after`)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='套餐与手工线路来源'
                """);
    }

    private void execDdlQuietly(String ddl) {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate(ddl);
        } catch (Exception e) {
            log.warn("自动建表检查失败: {}", e.getMessage());
        }
    }

    /** 列不存在才执行 ddl;任何异常都吞掉(只记日志),不能因为迁移失败导致面板起不来 */
    private void addColumnIfMissing(String table, String column, String ddl) {
        try (Connection conn = dataSource.getConnection()) {
            if (columnExists(conn, table, column)) {
                return;
            }
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(ddl);
                log.info("表结构迁移: {}.{} 已添加", table, column);
            }
        } catch (Exception e) {
            // 并发启动时另一个实例可能刚好加完(1060 Duplicate column),这属于正常情况
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains("Duplicate column") || msg.contains("1060")) {
                log.debug("表结构迁移: {}.{} 已存在,跳过", table, column);
            } else {
                log.warn("表结构迁移失败 {}.{}: {}", table, column, msg);
            }
        }
    }

    private boolean columnExists(Connection conn, String table, String column) throws Exception {
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getColumns(conn.getCatalog(), null, table, column)) {
            return rs.next();
        }
    }
}
