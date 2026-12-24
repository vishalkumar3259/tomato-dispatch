package com.tomato.dispatch.payments.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;

public record PaymentWebhookPayload(
        String id,
        String type,
        Data data
) {
    public record Data(
            @JsonProperty("orderId")
            @JsonAlias({"order_id", "orderId"})
            String orderId,
            BigDecimal amount
    ) {}
}