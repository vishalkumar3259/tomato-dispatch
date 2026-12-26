package com.tomato.dispatch.riders;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.orders.OrderTrackingService;
import com.tomato.dispatch.riders.dto.RiderProfileResponse;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RidersService {

    private final JdbcClient jdbcClient;
    private final LocationStore locationStore;
    private final OrderTrackingService trackingService;

    public RidersService(
            JdbcClient jdbcClient,
            LocationStore locationStore,
            OrderTrackingService trackingService
    ) {
        this.jdbcClient = jdbcClient;
        this.locationStore = locationStore;
        this.trackingService = trackingService;
    }

    @Transactional
    public RiderProfileResponse updateAvailability(UUID riderId, String status) {
        String normalized = status.trim().toUpperCase();
        int updated = jdbcClient.sql("""
        UPDATE riders
        SET status = :status,
            last_seen_at = NOW()
        WHERE id = :id
        """)
                .param("id", riderId)
                .param("status", normalized)
                .update();

        if (updated == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found");
        }
        if ("OFFLINE".equals(normalized)) {
            locationStore.removeRiders(Set.of(riderId.toString()));
        }
        return getProfile(riderId);
    }

    @Transactional
    public RiderProfileResponse recordHeartbeat(UUID riderId, double lat, double lng) {
        long nowMillis = locationStore.currentMillis();
        locationStore.recordPing(riderId, lat, lng, nowMillis);

        int updated = jdbcClient.sql("""
        UPDATE riders
        SET status = 'ONLINE',
            last_seen_at = NOW()
        WHERE id = :id
        """)
                .param("id", riderId)
                .update();

        if (updated == 0) {
            locationStore.removeRiders(Set.of(riderId.toString()));
            throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found");
        }
        trackingService.publishRiderLocation(riderId, lat, lng);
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