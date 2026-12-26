package com.tomato.dispatch.test;

import com.tomato.dispatch.orders.OrderTrackingService;
import com.tomato.dispatch.payments.HmacVerifier;
import com.tomato.dispatch.payments.PaymentEventRepository;
import com.tomato.dispatch.payments.PaymentService;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentWebhookTest {

    private static final String SECRET = "whsec_aiopen_r2_test";

    @Test
    void hmacVerifierAcceptsValidSignatureAndRejectsForgedTamperedOrStale() {
        HmacVerifier verifier = new HmacVerifier(SECRET);
        byte[] body = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"11111111-1111-1111-1111-111111111111\",\"amount\":500.00}}"
                .getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().getEpochSecond();

        String validHeader = verifier.signHeader(now, body);
        assertDoesNotThrow(() -> verifier.verify(validHeader, body));

        byte[] tampered = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"11111111-1111-1111-1111-111111111111\",\"amount\":1.00}}"
                .getBytes(StandardCharsets.UTF_8);
        ResponseStatusException tamperedEx = assertThrows(ResponseStatusException.class,
                () -> verifier.verify(validHeader, tampered));
        assertEquals(HttpStatus.UNAUTHORIZED, tamperedEx.getStatusCode());

        HmacVerifier wrongSecretVerifier = new HmacVerifier("wrong_secret");
        String badSig = wrongSecretVerifier.signHeader(now, body);
        assertThrows(ResponseStatusException.class, () -> verifier.verify(badSig, body));

        long staleTs = now - 600;
        String staleHeader = verifier.signHeader(staleTs, body);
        assertThrows(ResponseStatusException.class, () -> verifier.verify(staleHeader, body));

        assertThrows(ResponseStatusException.class, () -> verifier.verify(null, body));
        assertThrows(ResponseStatusException.class, () -> verifier.verify("bad-header", body));
    }

    @Test
    void paymentServiceMarksOrderPaidOnceAndRejectsReplayAndAmountMismatch() {
        HmacVerifier verifier = new HmacVerifier(SECRET);
        PaymentEventRepository repo = mock(PaymentEventRepository.class);
        OrderTrackingService tracking = mock(OrderTrackingService.class);
        PaymentService service = new PaymentService(verifier, repo, JsonMapper.shared(), tracking);

        UUID orderId = UUID.randomUUID();
        byte[] body = ("{\"id\":\"evt_100\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + orderId + "\",\"amount\":250.00}}").getBytes(StandardCharsets.UTF_8);
        String sig = verifier.signHeader(Instant.now().getEpochSecond(), body);

        when(repo.insertIfAbsent(eq("evt_100"), eq(orderId), any(BigDecimal.class))).thenReturn(1, 0);
        when(repo.findOrderTotal(orderId)).thenReturn(Optional.of(new BigDecimal("250.00")));

        Map<String, Object> first = service.handleWebhook(sig, body);
        assertEquals("paid", first.get("status"));
        assertEquals(orderId.toString(), first.get("order_id"));
        verify(repo).markOrderPaid(orderId);
        verify(tracking).publishOrderUpdateAfterCommit(orderId);

        Map<String, Object> replay = service.handleWebhook(sig, body);
        assertEquals("duplicate", replay.get("status"));

        when(repo.insertIfAbsent(eq("evt_101"), eq(orderId), any(BigDecimal.class))).thenReturn(1);
        when(repo.findOrderTotal(orderId)).thenReturn(Optional.of(new BigDecimal("999.00")));
        byte[] mismatchBody = ("{\"id\":\"evt_101\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + orderId + "\",\"amount\":250.00}}").getBytes(StandardCharsets.UTF_8);
        String mismatchSig = verifier.signHeader(Instant.now().getEpochSecond(), mismatchBody);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.handleWebhook(mismatchSig, mismatchBody));
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, ex.getStatusCode());
        verify(tracking, times(1)).publishOrderUpdateAfterCommit(orderId);
    }
}
