package com.tomato.dispatch.orders.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public record CreateOrderRequest(
        @NotNull UUID restaurantId,
        @NotNull @DecimalMin(value = "0.00", inclusive = true) BigDecimal total,
        Double deliveryLat,
        Double deliveryLng,
        @NotEmpty List<OrderItemRequest> items
) {
    public record OrderItemRequest(
            String name,
            int qty,
            BigDecimal price
    ) {}
}