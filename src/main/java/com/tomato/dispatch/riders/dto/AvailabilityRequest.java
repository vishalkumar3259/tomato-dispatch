package com.tomato.dispatch.riders.dto;

import jakarta.validation.constraints.NotBlank;

public record AvailabilityRequest(
        @NotBlank String status // e.g. ONLINE, OFFLINE
) {}