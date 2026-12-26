package com.tomato.dispatch.riders;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class RiderRepository {

    private final JdbcClient jdbc;

    public RiderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public int touchOnlineIfThrottled(UUID riderId, Instant now, Instant staleBefore) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime staleBeforeUtc = OffsetDateTime.ofInstant(staleBefore, ZoneOffset.UTC);

        return jdbc.sql("""
            UPDATE riders
            SET status = 'ONLINE', last_seen_at = :now
            WHERE id = :id
              AND (status <> 'ONLINE' OR last_seen_at IS NULL OR last_seen_at <= :staleBefore)
            """)
                .param("id", riderId)
                .param("now", new SqlParameterValue(Types.TIMESTAMP_WITH_TIMEZONE, nowUtc))
                .param("staleBefore", new SqlParameterValue(Types.TIMESTAMP_WITH_TIMEZONE, staleBeforeUtc))
                .update();
    }

    public int markOffline(UUID riderId) {
        return jdbc.sql("""
            UPDATE riders
            SET status = 'OFFLINE'
            WHERE id = :id
            """)
                .param("id", riderId)
                .update();
    }

    public int expirePendingOffersForRider(UUID riderId) {
        var expiredOrders = jdbc.sql("""
            UPDATE offers
            SET status = 'EXPIRED', responded_at = now()
            WHERE rider_id = :riderId AND status = 'PENDING'
            RETURNING order_id
            """)
                .param("riderId", riderId)
                .query(UUID.class)
                .list();

        for (UUID orderId : expiredOrders) {
            jdbc.sql("""
                INSERT INTO dispatch_jobs (order_id, status)
                SELECT :orderId, 'QUEUED'
                WHERE EXISTS (
                    SELECT 1 FROM orders
                    WHERE id = :orderId
                      AND rider_id IS NULL
                      AND status NOT IN ('CANCELLED', 'DELIVERED')
                )
                  AND NOT EXISTS (
                    SELECT 1 FROM dispatch_jobs
                    WHERE order_id = :orderId AND status IN ('QUEUED', 'RUNNING')
                )
                  AND NOT EXISTS (
                    SELECT 1 FROM offers
                    WHERE order_id = :orderId AND status IN ('PENDING', 'ACCEPTED')
                )
                """)
                    .param("orderId", orderId)
                    .update();
        }
        return expiredOrders.size();
    }
}