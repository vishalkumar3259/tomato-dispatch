package com.tomato.dispatch.riders.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record RiderProfileResponse(
        UUID id,
        String name,
        int capacity,
        int activeLoad,
        String status,
        OffsetDateTime lastSeenAt
) {}