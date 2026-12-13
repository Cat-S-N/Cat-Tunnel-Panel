package com.admin.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;

@Component
public class RelayTrafficStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public RelayTrafficStore(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    public record LineRatio(long nodeId, long landingId, BigDecimal trafficRatio) {}

    public List<LineRatio> overrides() {
        return jdbc.query("""
                SELECT r.node_id, r.landing_id, r.traffic_ratio
                FROM relay_traffic_ratio r
                JOIN (SELECT DISTINCT node_id, landing_id FROM inbound WHERE landing_id IS NOT NULL) i
                  ON i.node_id = r.node_id AND i.landing_id = r.landing_id
                WHERE r.id = (SELECT h.id FROM relay_traffic_ratio h
                              WHERE h.node_id = r.node_id AND h.landing_id = r.landing_id
                              ORDER BY h.effective_at DESC, h.id DESC LIMIT 1)
                  AND r.traffic_ratio IS NOT NULL
                """, (rs, row) -> new LineRatio(rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3)));
    }

    public boolean change(long nodeId, long landingId, BigDecimal ratio) {
        return jdbc.update("""
                INSERT INTO relay_traffic_ratio (node_id, landing_id, effective_at, traffic_ratio)
                SELECT ?, ?, UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000, ?
                WHERE EXISTS (SELECT 1 FROM inbound WHERE node_id = ? AND landing_id = ?)
                """, nodeId, landingId, ratio, nodeId, landingId) == 1;
    }

    /**
     * Resolve via the protocol credential, never via the shared tunnel ID. Multiple
     * distinct groups on one forward are corrupt ownership and inherit tunnel billing.
     */
    public BigDecimal overrideAt(long forwardId, int userId, long nodeId, long startedAt) {
        List<Long> landings = jdbc.query("""
                SELECT DISTINCT i.landing_id
                FROM inbound_user iu JOIN inbound i ON i.id = iu.inbound_id
                WHERE iu.gost_forward_id = ? AND iu.user_id = ? AND i.node_id = ?
                LIMIT 2
                """, (rs, row) -> rs.getObject(1, Long.class), forwardId, userId, nodeId);
        if (landings.size() != 1 || landings.get(0) == null) {
            return null;
        }
        return jdbc.query("""
                SELECT traffic_ratio FROM relay_traffic_ratio
                WHERE node_id = ? AND landing_id = ? AND effective_at <= ?
                ORDER BY effective_at DESC, id DESC LIMIT 1
                """, rs -> rs.next() ? rs.getBigDecimal(1) : null, nodeId, landings.get(0), startedAt);
    }

    /**
     * A reporter keeps one immutable, in-flight sample per service generation.
     * A higher first sequence is valid after switching from a legacy panel.
     */
    public boolean bookSample(long nodeId, String service, String stream, long sequence, Runnable book) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            jdbc.update("""
                    INSERT INTO traffic_report_cursor (node_id, service_name, stream_id, last_sequence)
                    VALUES (?, ?, ?, 0) ON DUPLICATE KEY UPDATE last_sequence = last_sequence
                    """, nodeId, service, stream);
            int advanced = jdbc.update("""
                    UPDATE traffic_report_cursor SET last_sequence = ?
                    WHERE node_id = ? AND service_name = ? AND stream_id = ? AND last_sequence < ?
                    """, sequence, nodeId, service, stream, sequence);
            if (advanced == 0) {
                return false;
            }
            book.run();
            return true;
        }));
    }
}
