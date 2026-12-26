package com.tomato.dispatch.dispatch;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class DispatchRepository {

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;

    public DispatchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.namedJdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    public record OrderDispatchInfo(UUID orderId, UUID riderId, String status, double restaurantLat, double restaurantLng) {}

    public int expireTimedOutOffersAndRequeue() {
        List<UUID> expiredOrders = jdbc.query("""
            UPDATE offers
            SET status = 'EXPIRED', responded_at = NOW()
            WHERE status = 'PENDING' AND expires_at <= NOW()
            RETURNING order_id
            """,
                (rs, rowNum) -> rs.getObject("order_id", UUID.class)
        );

        for (UUID orderId : expiredOrders) {
            jdbc.update("""
                INSERT INTO dispatch_jobs (order_id, status)
                SELECT ?, 'QUEUED'
                WHERE EXISTS (
                    SELECT 1 FROM orders
                    WHERE id = ?
                      AND rider_id IS NULL
                      AND status NOT IN ('CANCELLED', 'DELIVERED')
                )
                  AND NOT EXISTS (
                    SELECT 1 FROM dispatch_jobs
                    WHERE order_id = ? AND status IN ('QUEUED', 'RUNNING')
                )
                  AND NOT EXISTS (
                    SELECT 1 FROM offers
                    WHERE order_id = ? AND status IN ('PENDING', 'ACCEPTED')
                )
                """,
                    orderId, orderId, orderId, orderId
            );
        }
        return expiredOrders.size();
    }

    public Optional<DispatchJob> claimNextQueued() {
        return jdbc.query("""
            UPDATE dispatch_jobs
            SET status = 'RUNNING', attempts = attempts + 1
            WHERE id = (
                SELECT id FROM dispatch_jobs
                WHERE status = 'QUEUED' AND run_at <= NOW()
                ORDER BY run_at ASC, id ASC
                FOR UPDATE SKIP LOCKED
                LIMIT 1
            )
            RETURNING id, order_id, attempts
            """,
                (rs, rowNum) -> new DispatchJob(
                        rs.getLong("id"),
                        rs.getObject("order_id", UUID.class),
                        rs.getInt("attempts")
                )
        ).stream().findFirst();
    }

    public Optional<OrderDispatchInfo> findOrderDispatchInfo(UUID orderId) {
        return jdbc.query("""
            SELECT o.id, o.rider_id, o.status, r.lat AS restaurant_lat, r.lng AS restaurant_lng
            FROM orders o
            JOIN restaurants r ON r.id = o.restaurant_id
            WHERE o.id = ?
            """,
                (rs, rowNum) -> new OrderDispatchInfo(
                        rs.getObject("id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("status"),
                        rs.getDouble("restaurant_lat"),
                        rs.getDouble("restaurant_lng")
                ),
                orderId
        ).stream().findFirst();
    }

    public boolean hasActiveOffer(UUID orderId) {
        Integer count = jdbc.queryForObject("""
            SELECT COUNT(*) FROM offers
            WHERE order_id = ? AND status IN ('PENDING', 'ACCEPTED')
            """,
                Integer.class,
                orderId
        );
        return count != null && count > 0;
    }

    public Set<UUID> findPreviouslyOfferedRiderIds(UUID orderId) {
        List<UUID> ids = jdbc.query("""
            SELECT DISTINCT rider_id FROM offers
            WHERE order_id = ? AND status IN ('EXPIRED', 'DECLINED', 'CANCELLED')
            """,
                (rs, rowNum) -> rs.getObject("rider_id", UUID.class),
                orderId
        );
        return new HashSet<>(ids);
    }

    public Optional<UUID> pickFirstEligibleFromOrderedCandidates(List<UUID> orderedCandidates, Set<UUID> excludedIds) {
        if (orderedCandidates == null || orderedCandidates.isEmpty()) {
            return Optional.empty();
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("ids", orderedCandidates);

        List<UUID> eligible = namedJdbc.query("""
            SELECT id FROM riders
            WHERE id IN (:ids)
              AND status = 'ONLINE'
              AND active_load < capacity
            """,
                params,
                (rs, rowNum) -> rs.getObject("id", UUID.class)
        );
        Set<UUID> eligibleSet = new HashSet<>(eligible);

        for (UUID candidate : orderedCandidates) {
            if (eligibleSet.contains(candidate) && !excludedIds.contains(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    public Optional<UUID> findFirstOnlineRider(Set<UUID> excludedIds) {
        if (excludedIds == null || excludedIds.isEmpty()) {
            return jdbc.query("""
                SELECT id FROM riders
                WHERE status = 'ONLINE'
                  AND active_load < capacity
                ORDER BY active_load ASC, id ASC
                LIMIT 1
                """,
                    (rs, rowNum) -> rs.getObject("id", UUID.class)
            ).stream().findFirst();
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("excluded", excludedIds);
        return namedJdbc.query("""
            SELECT id FROM riders
            WHERE status = 'ONLINE'
              AND active_load < capacity
              AND id NOT IN (:excluded)
            ORDER BY active_load ASC, id ASC
            LIMIT 1
            """,
                params,
                (rs, rowNum) -> rs.getObject("id", UUID.class)
        ).stream().findFirst();
    }

    public Optional<UUID> findFirstOnlineRider() {
        return findFirstOnlineRider(Collections.emptySet());
    }

    public int createOffer(UUID orderId, UUID riderId, int ttlSeconds) {
        int inserted = jdbc.update("""
            INSERT INTO offers (order_id, rider_id, status, expires_at)
            VALUES (?, ?, 'PENDING', NOW() + make_interval(secs => ?))
            ON CONFLICT (order_id) WHERE status IN ('PENDING', 'ACCEPTED') DO NOTHING
            """,
                orderId, riderId, ttlSeconds
        );
        if (inserted > 0) {
            jdbc.update("""
                INSERT INTO order_events (order_id, type, data)
                VALUES (?, 'OFFER_CREATED', jsonb_build_object('rider_id', ?::text, 'ttl_seconds', ?))
                """,
                    orderId, riderId.toString(), ttlSeconds
            );
        }
        return inserted;
    }

    public void markDone(long jobId) {
        jdbc.update("UPDATE dispatch_jobs SET status = 'DONE' WHERE id = ?", jobId);
    }

    public void requeue(long jobId, int delaySeconds) {
        jdbc.update("""
            UPDATE dispatch_jobs
            SET status = 'QUEUED', run_at = NOW() + make_interval(secs => ?)
            WHERE id = ?
            """,
                delaySeconds, jobId
        );
    }
}
