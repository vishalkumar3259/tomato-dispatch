package com.tomato.dispatch.orders.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderResponse(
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
        Instant createdAt
) {}