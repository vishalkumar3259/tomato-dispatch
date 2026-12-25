package com.tomato.dispatch.dispatch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public class DispatchRepository {

    private final JdbcTemplate jdbc;

    public DispatchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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

    public Optional<UUID> findFirstOnlineRider() {
        return jdbc.query("""
            SELECT id FROM riders
            WHERE status = 'ONLINE'
            ORDER BY active_load ASC, id ASC
            LIMIT 1
            """,
                (rs, rowNum) -> rs.getObject("id", UUID.class)
        ).stream().findFirst();
    }

    public void createOffer(UUID orderId, UUID riderId, int ttlSeconds) {
        jdbc.update("""
            INSERT INTO offers (order_id, rider_id, status, expires_at)
            VALUES (?, ?, 'PENDING', NOW() + make_interval(secs => ?))
            """,
                orderId, riderId, ttlSeconds
        );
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