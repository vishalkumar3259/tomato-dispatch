package com.tomato.dispatch.orders.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record OrderEventResponse(
        long id,
        UUID orderId,
        String type,
        String data,
        OffsetDateTime createdAt
) {}