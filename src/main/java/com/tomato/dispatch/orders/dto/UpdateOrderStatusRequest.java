package com.tomato.dispatch.orders.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;

public record UpdateOrderStatusRequest(
        @NotBlank
        @JsonAlias({"status", "target_status", "new_status"})
        String status,
        String reason
) {}
