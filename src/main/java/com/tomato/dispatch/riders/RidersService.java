package com.tomato.dispatch.riders;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.riders.dto.RiderProfileResponse;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RidersService {

    private final JdbcClient jdbcClient;

    public RidersService(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Transactional
    public RiderProfileResponse updateAvailability(UUID riderId, String status) {
        int updated = jdbcClient.sql("""
        UPDATE riders
        SET status = :status,
            last_seen_at = NOW()
        WHERE id = :id
        """)
                .param("id", riderId)
                .param("status", status.trim().toUpperCase())
                .update();

        if (updated == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found");
        }
        return getProfile(riderId);
    }

    @Transactional
    public RiderProfileResponse recordHeartbeat(UUID riderId, double lat, double lng) {
        // No rider_locations table in Neon yet; update heartbeat + optionally emit a trace if needed.
        int updated = jdbcClient.sql("""
        UPDATE riders
        SET last_seen_at = NOW()
        WHERE id = :id
        """)
                .param("id", riderId)
                .update();

        if (updated == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found");
        }
        return getProfile(riderId);
    }

    public RiderProfileResponse getProfile(UUID riderId) {
        return jdbcClient.sql("""
        SELECT id, name, capacity, active_load, status, last_seen_at
        FROM riders
        WHERE id = :id
        """)
                .param("id", riderId)
                .query((rs, rowNum) -> new RiderProfileResponse(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        rs.getInt("capacity"),
                        rs.getInt("active_load"),
                        rs.getString("status"),
                        rs.getObject("last_seen_at", java.time.OffsetDateTime.class)
                ))
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));
    }
}