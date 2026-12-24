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
        return jdbc.sql("""
            UPDATE offers
            SET status = 'EXPIRED', responded_at = now()
            WHERE rider_id = :riderId AND status = 'PENDING'
            """)
                .param("riderId", riderId)
                .update();
    }
}