package com.tomato.dispatch.support;

import com.tomato.dispatch.orders.OrdersService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class SupportChatService {

    private static final Logger log = LoggerFactory.getLogger(SupportChatService.class);

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final HttpClient httpClient;
    private final String apiKey;
    private final String model;

    public SupportChatService(
            JdbcTemplate jdbcTemplate,
            @Value("${GEMINI_API_KEY:}") String apiKey,
            @Value("${GEMINI_MODEL:gemini-2.5-flash-lite}") String model
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = JsonMapper.shared();
        this.apiKey = apiKey;
        this.model = model;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public Map<String, Object> reply(String orderId, String message) {
        OrderSnapshot snapshot = loadOrderSnapshot(orderId);
        String fallback = buildFallback(orderId, snapshot);

        if (apiKey == null || apiKey.isBlank()) {
            log.warn("Support chat fallback: GEMINI_API_KEY is blank");
            return Map.of("reply", fallback, "grounded", true, "source", "fallback");
        }

        try {
            String prompt = "You are Tomato Dispatch support. Answer strictly using ONLY the provided order context. "
                    + "Never invent a status, ETA, rider name, or refund.\n\n"
                    + snapshot.contextText() + "\n\n"
                    + "Customer Question: " + message;

            String body = jsonMapper.writeValueAsString(Map.of(
                    "contents", List.of(Map.of(
                            "role", "user",
                            "parts", List.of(Map.of("text", prompt))
                    ))
            ));

            String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Support chat Gemini non-200: status={}, body={}", response.statusCode(), response.body());
                return Map.of("reply", fallback, "grounded", true, "source", "fallback");
            }

            JsonNode root = jsonMapper.readTree(response.body());
            String text = root.path("candidates")
                    .path(0)
                    .path("content")
                    .path("parts")
                    .path(0)
                    .path("text")
                    .asString("");

            if (text.isBlank()) {
                log.warn("Support chat Gemini returned blank text");
                return Map.of("reply", fallback, "grounded", true, "source", "fallback");
            }

            return Map.of(
                    "reply", text.trim(),
                    "grounded", true,
                    "source", "gemini"
            );
        } catch (Exception e) {
            log.warn("Support chat Gemini call failed", e);
            return Map.of("reply", fallback, "grounded", true, "source", "fallback");
        }
    }

    private OrderSnapshot loadOrderSnapshot(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            return new OrderSnapshot(false, "Order Context: No order ID supplied.");
        }
        try {
            UUID uuid = UUID.fromString(orderId.trim());
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    """
                    SELECT id, status, payment_status, total, rider_id
                    FROM orders
                    WHERE id = ?
                    """,
                    uuid
            );
            if (rows.isEmpty()) {
                return new OrderSnapshot(false, "Order Context: Order " + uuid + " not found.");
            }
            Map<String, Object> row = rows.get(0);
            String ctx = "Order ID: " + row.get("id")
                    + "\nStatus: " + row.get("status")
                    + "\nPayment Status: " + row.get("payment_status")
                    + "\nTotal: " + row.get("total")
                    + "\nRider ID: " + row.get("rider_id");
            return new OrderSnapshot(true, ctx);
        } catch (IllegalArgumentException e) {
            return new OrderSnapshot(false, "Order Context: Invalid order ID format (" + orderId.trim() + ").");
        } catch (Exception e) {
            log.warn("Failed to load order context for {}", orderId, e);
            return new OrderSnapshot(false, "Order Context: Unable to query order " + orderId.trim() + ".");
        }
    }

    private String buildFallback(String orderId, OrderSnapshot snapshot) {
        if (orderId == null || orderId.isBlank()) {
            return "Please provide an order ID so I can check your order status.";
        }
        if (snapshot.found()) {
            return "Here is the current update for your order — "
                    + snapshot.contextText().replace("\n", ", ") + ".";
        }
        return "Order reference: " + orderId + ". Status is temporarily unavailable; please check your order tracking screen.";
    }

    private record OrderSnapshot(boolean found, String contextText) {}
}