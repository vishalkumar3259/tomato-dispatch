package com.tomato.dispatch.orders.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderTrackingSnapshot(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        String status,
        String paymentStatus,
        BigDecimal total,
        double deliveryLat,
        double deliveryLng,
        List<Object> items,
        Instant createdAt,
        int etaSeconds,
        int etaMinutes,
        double distanceKm,
        RiderLocation riderLocation,
        Instant updatedAt
) {
    public record RiderLocation(double lat, double lng) {}
}
