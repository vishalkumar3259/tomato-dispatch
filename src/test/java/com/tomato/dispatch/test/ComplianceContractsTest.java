package com.tomato.dispatch.test;

import com.tomato.dispatch.auth.JwtService;
import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.common.GeoUtils;
import com.tomato.dispatch.eval.EvalService;
import com.tomato.dispatch.eval.dto.EvalActorsRequest;
import com.tomato.dispatch.eval.dto.EvalActorsRequest.NearPoint;
import com.tomato.dispatch.riders.LocationStore;
import com.tomato.dispatch.support.SupportChatService;
import com.tomato.dispatch.support.SupportChatService.DelayClassification;
import com.tomato.dispatch.support.SupportChatService.OrderData;
import com.tomato.dispatch.support.SupportChatService.RiderData;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ComplianceContractsTest {

    @Test
    void geoUtilsComputesZeroEtaForTerminalStatesAndPositiveEtaWhenActive() {
        double km = GeoUtils.haversineKm(12.9716, 77.5946, 12.9816, 77.6046);
        assertTrue(km > 1.0 && km < 2.0);

        GeoUtils.EtaEstimate delivered = GeoUtils.estimateEta("DELIVERED", 12.97, 77.59, 12.99, 77.61, 12.98, 77.60);
        assertEquals(0, delivered.etaSeconds());
        assertEquals(0, delivered.etaMinutes());

        GeoUtils.EtaEstimate pickedUp = GeoUtils.estimateEta("PICKED_UP", 12.97, 77.59, 12.99, 77.61, 12.98, 77.60);
        assertTrue(pickedUp.etaSeconds() > 0);
        assertTrue(pickedUp.distanceKm() > 0);
    }

    @Test
    void supportDelayClassifierCoversKeyOpsScenarios() {
        Instant now = Instant.now();
        UUID id = UUID.randomUUID();
        UUID cust = UUID.randomUUID();
        UUID rest = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();

        OrderData unpaid = new OrderData(id, cust, rest, null, "PLACED", "PENDING",
                new BigDecimal("100"), 12.97, 77.59, now.minusSeconds(300), null, null, null, null, null, now);
        DelayClassification awaitingPay = SupportChatService.classifyDelay(unpaid, List.of(), null, now);
        assertEquals("AWAITING_PAYMENT", awaitingPay.code());

        OrderData paidSlow = new OrderData(id, cust, rest, null, "PLACED", "PAID",
                new BigDecimal("100"), 12.97, 77.59, now.minusSeconds(240), null, null, null, null, null, now);
        assertEquals("RESTAURANT_CONFIRMATION_DELAY",
                SupportChatService.classifyDelay(paidSlow, List.of(), null, now).code());

        OrderData prepSlow = new OrderData(id, cust, rest, riderId, "ACCEPTED", "PAID",
                new BigDecimal("100"), 12.97, 77.59, now.minusSeconds(1500), now.minusSeconds(1200), null, null, null, null, now);
        RiderData onlineRider = new RiderData(riderId, "ONLINE", now, 12.97, 77.59);
        assertEquals("KITCHEN_PREP_DELAY",
                SupportChatService.classifyDelay(prepSlow, List.of(), onlineRider, now).code());

        OrderData offlineAssigned = new OrderData(id, cust, rest, riderId, "READY", "PAID",
                new BigDecimal("100"), 12.97, 77.59, now.minusSeconds(600), null, now.minusSeconds(120), null, null, null, now);
        RiderData offlineRider = new RiderData(riderId, "OFFLINE", now.minusSeconds(90), null, null);
        assertEquals("RIDER_OFFLINE",
                SupportChatService.classifyDelay(offlineAssigned, List.of(), offlineRider, now).code());

        OrderData expiredOffers = new OrderData(id, cust, rest, null, "READY", "PAID",
                new BigDecimal("100"), 12.97, 77.59, now.minusSeconds(300), null, now.minusSeconds(180), null, null, null, now);
        assertEquals("RIDER_OFFER_TIMEOUT",
                SupportChatService.classifyDelay(expiredOffers, List.of(Map.of("status", "EXPIRED")), null, now).code());

        OrderData transitSlow = new OrderData(id, cust, rest, riderId, "PICKED_UP", "PAID",
                new BigDecimal("100"), 12.97, 77.59, now.minusSeconds(3000), null, null, now.minusSeconds(2100), null, null, now);
        assertEquals("TRANSIT_DELAY",
                SupportChatService.classifyDelay(transitSlow, List.of(), onlineRider, now).code());

        OrderData cancelled = new OrderData(id, cust, rest, null, "CANCELLED", "PENDING",
                new BigDecimal("100"), 12.97, 77.59, now.minusSeconds(300), null, null, null, null, now.minusSeconds(60), now);
        assertEquals("CANCELLED",
                SupportChatService.classifyDelay(cancelled, List.of(), null, now).code());
    }

    @Test
    void evalServiceRejectsRequestsWhenEvalModeDisabled() {
        EvalService service = new EvalService(
                false,
                mock(JdbcClient.class),
                mock(PasswordEncoder.class),
                mock(JwtService.class),
                mock(LocationStore.class)
        );
        EvalActorsRequest req = new EvalActorsRequest(1, 1, 1, new NearPoint(12.97, 77.59), 2);
        ApiException ex = assertThrows(ApiException.class, () -> service.createActors(req));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    @Test
    void supportServiceUsesGemini35DefaultAndFallsBackWithDelayReason() {
        assertEquals("gemini-3.5-flash-lite", SupportChatService.DEFAULT_GEMINI_MODEL);

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        LocationStore locationStore = mock(LocationStore.class);
        // Blank API key forces deterministic DB fallback (same path used on 404/network/quota errors)
        SupportChatService service = new SupportChatService(
                jdbc,
                locationStore,
                "",
                SupportChatService.DEFAULT_GEMINI_MODEL
        );

        UUID orderId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        Instant now = Instant.now();

        Map<String, Object> orderRow = new java.util.HashMap<>();
        orderRow.put("id", orderId);
        orderRow.put("customer_id", customerId);
        orderRow.put("restaurant_id", restaurantId);
        orderRow.put("rider_id", null);
        orderRow.put("status", "PLACED");
        orderRow.put("payment_status", "PENDING");
        orderRow.put("total", new BigDecimal("199.00"));
        orderRow.put("delivery_lat", 12.98);
        orderRow.put("delivery_lng", 77.60);
        orderRow.put("created_at", now.minusSeconds(180));
        orderRow.put("accepted_at", null);
        orderRow.put("ready_at", null);
        orderRow.put("picked_up_at", null);
        orderRow.put("delivered_at", null);
        orderRow.put("cancelled_at", null);
        orderRow.put("updated_at", now);

        when(jdbc.queryForList(contains("FROM orders"), any(UUID.class))).thenReturn(List.of(orderRow));
        when(jdbc.queryForList(contains("FROM order_events"), any(UUID.class))).thenReturn(List.of());
        when(jdbc.queryForList(contains("FROM offers"), any(UUID.class))).thenReturn(List.of());
        when(jdbc.queryForList(contains("FROM restaurants"), any(UUID.class)))
                .thenReturn(List.of(Map.of("lat", 12.97, "lng", 77.59)));

        Map<String, Object> result = service.reply(orderId.toString(), "Why is my order pending?", customerId, "CUSTOMER");
        assertEquals(true, result.get("grounded"));
        assertEquals("fallback", result.get("source"));
        assertEquals("PLACED", result.get("status"));
        assertNotNull(result.get("delay_reason"));
        @SuppressWarnings("unchecked")
        Map<String, Object> delayClass = (Map<String, Object>) result.get("delay_classification");
        assertEquals("AWAITING_PAYMENT", delayClass.get("code"));
        assertEquals(result.get("delay_reason"), delayClass.get("reason"));
    }
}
