package com.tomato.dispatch.test;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaymentWebhookTest {

    private static final String SECRET = "whsec_aiopen_r2_test";

    @Test
    void acceptsValidSignatureAndRejectsReplay() {
        String payload = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"ord_1\",\"amount\":500}}";
        long timestamp = Instant.now().getEpochSecond();
        String sig = sign(SECRET, timestamp + "." + payload);
        Set<String> seenEvents = ConcurrentHashMap.newKeySet();

        assertEquals("PROCESSED", handleWebhook("evt_1", timestamp, sig, payload, seenEvents));
        assertEquals("DUPLICATE", handleWebhook("evt_1", timestamp, sig, payload, seenEvents));
    }

    @Test
    void rejectsTamperedPayloadOrBadSecret() {
        String payload = "{\"id\":\"evt_2\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"ord_2\",\"amount\":500}}";
        long timestamp = Instant.now().getEpochSecond();
        String sig = sign("wrong_secret", timestamp + "." + payload);
        Set<String> seenEvents = ConcurrentHashMap.newKeySet();

        assertThrows(SecurityException.class, () -> handleWebhook("evt_2", timestamp, sig, payload, seenEvents));
    }

    private String handleWebhook(String eventId, long timestamp, String sig, String payload, Set<String> seenEvents) {
        String expected = sign(SECRET, timestamp + "." + payload);
        if (!expected.equals(sig)) {
            throw new SecurityException("Invalid signature");
        }
        if (!seenEvents.add(eventId)) {
            return "DUPLICATE";
        }
        return "PROCESSED";
    }

    private String sign(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}