package com.tomato.dispatch.payments;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class HmacVerifier {

    private static final long MAX_AGE_SECONDS = 300L;
    private final String secret;

    public HmacVerifier(@Value("${app.webhook-secret:whsec_aiopen_r2_test}") String secret) {
        this.secret = secret;
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank() || rawBody == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing or invalid X-Signature");
        }

        long timestamp = 0L;
        String expectedHex = null;

        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                try {
                    timestamp = Long.parseLong(trimmed.substring(2));
                } catch (NumberFormatException ex) {
                    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid signature timestamp");
                }
            } else if (trimmed.startsWith("v1=")) {
                expectedHex = trimmed.substring(3).trim();
            }
        }

        if (timestamp <= 0L || expectedHex == null || expectedHex.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Malformed X-Signature header");
        }

        long nowSeconds = Instant.now().getEpochSecond();
        if (Math.abs(nowSeconds - timestamp) > MAX_AGE_SECONDS) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Webhook timestamp outside allowed window");
        }

        String signedPayload = timestamp + "." + new String(rawBody, StandardCharsets.UTF_8);
        byte[] computed = hmacSha256(secret, signedPayload);
        byte[] provided;
        try {
            provided = HexFormat.of().parseHex(expectedHex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid hex signature");
        }

        if (!MessageDigest.isEqual(computed, provided)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Signature mismatch");
        }
    }

    public String signHeader(long timestampSeconds, byte[] rawBody) {
        String signedPayload = timestampSeconds + "." + new String(rawBody, StandardCharsets.UTF_8);
        String hex = HexFormat.of().formatHex(hmacSha256(secret, signedPayload));
        return "t=" + timestampSeconds + ",v1=" + hex;
    }

    private byte[] hmacSha256(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }
}