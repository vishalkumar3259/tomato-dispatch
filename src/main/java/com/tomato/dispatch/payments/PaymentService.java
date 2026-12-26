package com.tomato.dispatch.payments;

import com.tomato.dispatch.orders.OrderTrackingService;
import com.tomato.dispatch.payments.dto.PaymentWebhookPayload;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final HmacVerifier hmacVerifier;
    private final PaymentEventRepository paymentEvents;
    private final JsonMapper jsonMapper;
    private final OrderTrackingService trackingService;

    public PaymentService(
            HmacVerifier hmacVerifier,
            PaymentEventRepository paymentEvents,
            JsonMapper jsonMapper,
            OrderTrackingService trackingService
    ) {
        this.hmacVerifier = hmacVerifier;
        this.paymentEvents = paymentEvents;
        this.jsonMapper = jsonMapper;
        this.trackingService = trackingService;
    }

    @Transactional
    public Map<String, Object> handleWebhook(String signatureHeader, byte[] rawBody) {
        hmacVerifier.verify(signatureHeader, rawBody);

        PaymentWebhookPayload payload;
        try {
            payload = jsonMapper.readValue(rawBody, PaymentWebhookPayload.class);
            log.info("Parsed webhook payload: id={}, type={}, data={}",
                    payload.id(), payload.type(), payload.data());
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed webhook JSON");
        }

        if (!"payment.succeeded".equals(payload.type())) {
            return Map.of("status", "ignored");
        }

        if (payload.id() == null || payload.id().isBlank()
                || payload.data() == null
                || payload.data().orderId() == null
                || payload.data().amount() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing webhook fields");
        }

        UUID orderId;
        try {
            orderId = UUID.fromString(payload.data().orderId());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid order_id UUID");
        }

        int inserted = paymentEvents.insertIfAbsent(payload.id(), orderId, payload.data().amount());
        if (inserted == 0) {
            return Map.of("status", "duplicate");
        }

        BigDecimal expectedTotal = paymentEvents.findOrderTotal(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found"));

        if (payload.data().amount().compareTo(expectedTotal) != 0) {
            log.warn("Payment amount mismatch for order {}: paid={}, expected={}",
                    orderId, payload.data().amount(), expectedTotal);
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Payment amount mismatch");
        }

        paymentEvents.markOrderPaid(orderId);
        trackingService.publishOrderUpdateAfterCommit(orderId);
        return Map.of("status", "paid", "order_id", orderId.toString());
    }
}