package com.tomato.dispatch.support;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.common.GeoUtils;
import com.tomato.dispatch.riders.LocationStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Point;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class SupportChatService {

    public static final String DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite";

    private static final Logger log = LoggerFactory.getLogger(SupportChatService.class);
    private static final int MAX_TOOL_ROUNDS = 3;

    private final JdbcTemplate jdbcTemplate;
    private final LocationStore locationStore;
    private final JsonMapper jsonMapper;
    private final HttpClient httpClient;
    private final String apiKey;
    private final String model;

    public SupportChatService(
            JdbcTemplate jdbcTemplate,
            LocationStore locationStore,
            @Value("${app.gemini-api-key:${GEMINI_API_KEY:}}") String apiKey,
            @Value("${app.gemini-model:${GEMINI_MODEL:gemini-3.5-flash-lite}}") String model
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.locationStore = locationStore;
        this.jsonMapper = JsonMapper.shared();
        this.apiKey = apiKey;
        this.model = model;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public Map<String, Object> reply(String orderIdRaw, String message) {
        return reply(orderIdRaw, message, null, "ADMIN");
    }

    public Map<String, Object> reply(String orderIdRaw, String message, UUID callerId, String role) {
        List<String> toolsCalled = new ArrayList<>();

        if (orderIdRaw == null || orderIdRaw.isBlank()) {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("reply", "Please provide an order_id so I can check your live order status, timeline events, rider location, and delay classification.");
            response.put("order_id", null);
            response.put("status", null);
            response.put("eta_seconds", null);
            response.put("delay_reason", "No order_id was provided in the request.");
            response.put("delay_classification", Map.of(
                    "code", "NO_ORDER_ID",
                    "reason", "No order_id was provided in the request.",
                    "elapsed_seconds", 0L,
                    "ops_action", "Ask the caller for a valid order_id."
            ));
            response.put("tools_called", toolsCalled);
            response.put("grounded", true);
            response.put("source", "fallback");
            return response;
        }

        UUID orderId;
        try {
            orderId = UUID.fromString(orderIdRaw.trim());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ORDER_ID", "Invalid order_id UUID format");
        }

        // Tool 1: Load authorized order snapshot from DB
        OrderData order = toolGetOrder(orderId);
        toolsCalled.add("get_order_status");

        // Enforce order ownership/role check strictly
        if (callerId != null) {
            boolean allowed = "ADMIN".equals(role)
                    || callerId.equals(order.customerId())
                    || callerId.equals(order.restaurantId())
                    || (order.riderId() != null && callerId.equals(order.riderId()));
            if (!allowed) {
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed to query this order");
            }
        }

        // Execute supporting grounded tools deterministically for fallback and metadata
        List<Map<String, Object>> events = toolGetOrderEvents(orderId);
        toolsCalled.add("get_order_events");

        List<Map<String, Object>> offers = toolGetOffers(orderId);
        toolsCalled.add("get_offers");

        RiderData rider = toolGetRiderAndLocation(order.riderId());
        if (order.riderId() != null) {
            toolsCalled.add("get_rider_location");
        }

        RestaurantData restaurant = toolGetRestaurant(order.restaurantId());
        GeoUtils.EtaEstimate eta = GeoUtils.estimateEta(
                order.status(),
                restaurant.lat(),
                restaurant.lng(),
                order.deliveryLat(),
                order.deliveryLng(),
                rider != null ? rider.lat() : null,
                rider != null ? rider.lng() : null
        );

        DelayClassification delay = classifyDelay(order, offers, rider, Instant.now());
        toolsCalled.add("classify_delay");

        String fallbackReply = buildFallbackReply(order, eta, rider, delay, events.size());

        String finalReply = fallbackReply;
        String source = "fallback";

        if (apiKey != null && !apiKey.isBlank()) {
            try {
                Optional<String> geminiReply = callGeminiWithTools(
                        orderId,
                        message,
                        order,
                        events,
                        offers,
                        rider,
                        eta,
                        delay,
                        toolsCalled
                );
                if (geminiReply.isPresent() && !geminiReply.get().isBlank()) {
                    finalReply = geminiReply.get().trim();
                    source = "gemini";
                }
            } catch (Exception ex) {
                log.warn("Support Gemini tool-call failed for order {}; using grounded fallback", orderId, ex);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reply", finalReply);
        result.put("order_id", order.id().toString());
        result.put("status", order.status());
        result.put("payment_status", order.paymentStatus());
        result.put("eta_seconds", eta.etaSeconds());
        result.put("eta_minutes", eta.etaMinutes());
        result.put("delay_reason", delay.reason());
        result.put("delay_classification", delay.toMap());
        result.put("tools_called", toolsCalled.stream().distinct().toList());
        result.put("grounded", true);
        result.put("source", source);
        return result;
    }

    private Optional<String> callGeminiWithTools(
            UUID orderId,
            String message,
            OrderData order,
            List<Map<String, Object>> events,
            List<Map<String, Object>> offers,
            RiderData rider,
            GeoUtils.EtaEstimate eta,
            DelayClassification delay,
            List<String> toolsCalled
    ) throws Exception {
        String systemPrompt = "You are Tomato Dispatch AI Support. "
                + "Answer STRICTLY using tool outputs from the database and Redis. "
                + "Never invent an order status, ETA, rider name, location, or refund. "
                + "Always mention the current status, ETA when active, and the delay classification reason if delayed. "
                + "Authorized order_id: " + orderId;

        List<Map<String, Object>> contents = new ArrayList<>();
        contents.add(Map.of(
                "role", "user",
                "parts", List.of(Map.of("text", message))
        ));

        List<Map<String, Object>> functionDeclarations = List.of(
                Map.of(
                        "name", "get_order_status",
                        "description", "Fetch current order status, payment status, total, and rider assignment from PostgreSQL.",
                        "parameters", Map.of("type", "OBJECT", "properties", Map.of())
                ),
                Map.of(
                        "name", "get_order_events",
                        "description", "Fetch chronological order timeline events from PostgreSQL.",
                        "parameters", Map.of("type", "OBJECT", "properties", Map.of())
                ),
                Map.of(
                        "name", "get_rider_location",
                        "description", "Fetch assigned rider status and live coordinates from Redis GEO.",
                        "parameters", Map.of("type", "OBJECT", "properties", Map.of())
                ),
                Map.of(
                        "name", "classify_delay",
                        "description", "Run ops delay classifier using order timestamps, offers, and rider liveness.",
                        "parameters", Map.of("type", "OBJECT", "properties", Map.of())
                )
        );

        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";

        for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
            Map<String, Object> requestBody = new LinkedHashMap<>();
            requestBody.put("system_instruction", Map.of("parts", List.of(Map.of("text", systemPrompt))));
            requestBody.put("contents", contents);
            requestBody.put("tools", List.of(Map.of("function_declarations", functionDeclarations)));

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(requestBody)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Gemini support non-200: status={}, body={}", response.statusCode(), response.body());
                return Optional.empty();
            }

            JsonNode root = jsonMapper.readTree(response.body());
            JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
            if (!parts.isArray() || parts.isEmpty()) {
                return Optional.empty();
            }

            List<Map<String, Object>> modelParts = new ArrayList<>();
            List<Map<String, Object>> responseParts = new ArrayList<>();
            StringBuilder textOut = new StringBuilder();

            for (JsonNode part : parts) {
                if (part.has("functionCall")) {
                    String fnName = part.path("functionCall").path("name").asString("");
                    modelParts.add(Map.of("functionCall", Map.of("name", fnName, "args", Map.of())));
                    Map<String, Object> toolResult = executeTool(fnName, order, events, offers, rider, eta, delay);
                    toolsCalled.add(fnName);
                    responseParts.add(Map.of(
                            "functionResponse", Map.of(
                                    "name", fnName,
                                    "response", toolResult
                            )
                    ));
                } else if (part.has("text")) {
                    textOut.append(part.path("text").asString(""));
                }
            }

            if (responseParts.isEmpty()) {
                return textOut.isEmpty() ? Optional.empty() : Optional.of(textOut.toString());
            }

            contents.add(Map.of("role", "model", "parts", modelParts));
            contents.add(Map.of("role", "user", "parts", responseParts));
        }

        return Optional.empty();
    }

    private Map<String, Object> executeTool(
            String fnName,
            OrderData order,
            List<Map<String, Object>> events,
            List<Map<String, Object>> offers,
            RiderData rider,
            GeoUtils.EtaEstimate eta,
            DelayClassification delay
    ) {
        return switch (fnName) {
            case "get_order_status" -> Map.of(
                    "order_id", order.id().toString(),
                    "status", order.status(),
                    "payment_status", order.paymentStatus(),
                    "total", order.total().toString(),
                    "rider_id", order.riderId() != null ? order.riderId().toString() : "unassigned",
                    "eta_seconds", eta.etaSeconds(),
                    "eta_minutes", eta.etaMinutes()
            );
            case "get_order_events" -> Map.of("events", events, "offers_count", offers.size());
            case "get_rider_location" -> rider == null
                    ? Map.of("assigned", false)
                    : Map.of(
                            "assigned", true,
                            "rider_id", rider.id().toString(),
                            "status", rider.status(),
                            "lat", rider.lat() != null ? rider.lat() : "unknown",
                            "lng", rider.lng() != null ? rider.lng() : "unknown"
                    );
            case "classify_delay" -> delay.toMap();
            default -> Map.of("error", "Unknown tool: " + fnName);
        };
    }

    private OrderData toolGetOrder(UUID orderId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                """
                SELECT id, customer_id, restaurant_id, rider_id, status, payment_status, total,
                       delivery_lat, delivery_lng, created_at, accepted_at, ready_at,
                       picked_up_at, delivered_at, cancelled_at, updated_at
                FROM orders
                WHERE id = ?
                """,
                orderId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Order not found");
        }
        Map<String, Object> r = rows.get(0);
        return new OrderData(
                (UUID) r.get("id"),
                (UUID) r.get("customer_id"),
                (UUID) r.get("restaurant_id"),
                (UUID) r.get("rider_id"),
                (String) r.get("status"),
                (String) r.get("payment_status"),
                r.get("total"),
                ((Number) r.get("delivery_lat")).doubleValue(),
                ((Number) r.get("delivery_lng")).doubleValue(),
                toInstant(r.get("created_at")),
                toInstant(r.get("accepted_at")),
                toInstant(r.get("ready_at")),
                toInstant(r.get("picked_up_at")),
                toInstant(r.get("delivered_at")),
                toInstant(r.get("cancelled_at")),
                toInstant(r.get("updated_at"))
        );
    }

    private List<Map<String, Object>> toolGetOrderEvents(UUID orderId) {
        return jdbcTemplate.queryForList(
                """
                SELECT id, type, data::text AS data, created_at
                FROM order_events
                WHERE order_id = ?
                ORDER BY id ASC
                """,
                orderId
        ).stream().map(row -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", row.get("id"));
            m.put("type", row.get("type"));
            m.put("data", row.get("data"));
            m.put("created_at", String.valueOf(row.get("created_at")));
            return m;
        }).toList();
    }

    private List<Map<String, Object>> toolGetOffers(UUID orderId) {
        return jdbcTemplate.queryForList(
                """
                SELECT id, rider_id, status, created_at, expires_at, responded_at
                FROM offers
                WHERE order_id = ?
                ORDER BY created_at DESC
                """,
                orderId
        );
    }

    private RestaurantData toolGetRestaurant(UUID restaurantId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT lat, lng FROM restaurants WHERE id = ?",
                restaurantId
        );
        if (rows.isEmpty()) {
            return new RestaurantData(0.0, 0.0);
        }
        Map<String, Object> r = rows.get(0);
        return new RestaurantData(
                ((Number) r.get("lat")).doubleValue(),
                ((Number) r.get("lng")).doubleValue()
        );
    }

    private RiderData toolGetRiderAndLocation(UUID riderId) {
        if (riderId == null) {
            return null;
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, status, last_seen_at FROM riders WHERE id = ?",
                riderId
        );
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        Double lat = null;
        Double lng = null;
        try {
            Optional<Point> point = locationStore.getLocation(riderId);
            if (point.isPresent()) {
                lat = point.get().getY();
                lng = point.get().getX();
            }
        } catch (Exception ex) {
            log.debug("Redis location lookup failed for rider {}: {}", riderId, ex.getMessage());
        }
        return new RiderData(
                (UUID) r.get("id"),
                (String) r.get("status"),
                toInstant(r.get("last_seen_at")),
                lat,
                lng
        );
    }

    public static DelayClassification classifyDelay(
            OrderData order,
            List<Map<String, Object>> offers,
            RiderData rider,
            Instant now
    ) {
        String status = order.status();
        if ("CANCELLED".equals(status)) {
            return new DelayClassification(
                    "CANCELLED",
                    "Order was cancelled; no active fulfillment in progress.",
                    elapsedSeconds(order.cancelledAt(), now),
                    "No ops action needed unless refund verification is requested."
            );
        }
        if ("DELIVERED".equals(status)) {
            return new DelayClassification(
                    "DELIVERED",
                    "Order has already been delivered.",
                    elapsedSeconds(order.deliveredAt(), now),
                    "Close ticket unless customer reports a post-delivery issue."
            );
        }

        if (rider != null && "OFFLINE".equals(rider.status())) {
            return new DelayClassification(
                    "RIDER_OFFLINE",
                    "Assigned rider is currently OFFLINE (no location ping within 60s).",
                    elapsedSeconds(rider.lastSeenAt() != null ? rider.lastSeenAt() : order.updatedAt(), now),
                    "Check rider connectivity or reassign order to next nearest online rider."
            );
        }

        long expiredOffers = offers.stream().filter(o -> "EXPIRED".equals(o.get("status"))).count();
        boolean hasPendingOffer = offers.stream().anyMatch(o -> "PENDING".equals(o.get("status")));

        if ("PLACED".equals(status)) {
            long waited = elapsedSeconds(order.createdAt(), now);
            if (!"PAID".equals(order.paymentStatus())) {
                return new DelayClassification(
                        "AWAITING_PAYMENT",
                        "Payment is still PENDING; restaurant cannot accept until payment webhook succeeds.",
                        waited,
                        "Monitor payment webhook confirmation or prompt customer to complete payment."
                );
            }
            if (waited > 180L) {
                return new DelayClassification(
                        "RESTAURANT_CONFIRMATION_DELAY",
                        "Order is PAID but waiting over 3 minutes for restaurant acceptance.",
                        waited,
                        "Ping restaurant terminal to accept or prepare order."
                );
            }
        }

        if ("ACCEPTED".equals(status)) {
            long waited = elapsedSeconds(order.acceptedAt() != null ? order.acceptedAt() : order.updatedAt(), now);
            if (waited > 900L) {
                return new DelayClassification(
                        "KITCHEN_PREP_DELAY",
                        "Kitchen preparation exceeded 15 minutes since acceptance.",
                        waited,
                        "Contact restaurant kitchen for updated prep time and notify customer."
                );
            }
        }

        if (order.riderId() == null) {
            long waited = elapsedSeconds(order.readyAt() != null ? order.readyAt() : order.createdAt(), now);
            if (expiredOffers > 0) {
                return new DelayClassification(
                        "RIDER_OFFER_TIMEOUT",
                        "Previous rider offer(s) timed out (" + expiredOffers + " expired); dispatch is retrying next nearest rider.",
                        waited,
                        "Verify nearby online rider supply and monitor fallback offer acceptance."
                );
            }
            if (!hasPendingOffer && waited > 120L) {
                return new DelayClassification(
                        "NO_RIDER_AVAILABLE",
                        "No rider has been assigned yet and there is no active pending offer.",
                        waited,
                        "Expand dispatch radius or onboard nearby online riders."
                );
            }
        }

        if ("READY".equals(status)) {
            long waited = elapsedSeconds(order.readyAt() != null ? order.readyAt() : order.updatedAt(), now);
            if (waited > 600L) {
                return new DelayClassification(
                        "PICKUP_DELAY",
                        "Order has been READY for over 10 minutes awaiting rider pickup.",
                        waited,
                        "Contact assigned rider for arrival confirmation."
                );
            }
        }

        if ("PICKED_UP".equals(status)) {
            long waited = elapsedSeconds(order.pickedUpAt() != null ? order.pickedUpAt() : order.updatedAt(), now);
            if (waited > 1800L) {
                return new DelayClassification(
                        "TRANSIT_DELAY",
                        "Order has been in transit for over 30 minutes since pickup.",
                        waited,
                        "Check rider GPS location and traffic/route issues."
                );
            }
        }

        return new DelayClassification(
                "ON_TRACK",
                "Order is progressing normally within expected SLA thresholds.",
                elapsedSeconds(order.createdAt(), now),
                "No escalation required."
        );
    }

    private String buildFallbackReply(
            OrderData order,
            GeoUtils.EtaEstimate eta,
            RiderData rider,
            DelayClassification delay,
            int eventCount
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(order.id())
                .append(" is currently ").append(order.status())
                .append(" (payment: ").append(order.paymentStatus())
                .append(", total: ").append(order.total()).append(").");

        if (rider != null) {
            sb.append(" Assigned rider ").append(rider.id())
                    .append(" is ").append(rider.status());
            if (rider.lat() != null && rider.lng() != null) {
                sb.append(" at (")
                        .append(GeoUtils.roundTwoDecimals(rider.lat()))
                        .append(", ")
                        .append(GeoUtils.roundTwoDecimals(rider.lng()))
                        .append(")");
            }
            sb.append(".");
        } else {
            sb.append(" No rider is assigned yet.");
        }

        if (eta.etaSeconds() > 0) {
            sb.append(" Estimated ETA: ").append(eta.etaMinutes()).append(" min.");
        }

        sb.append(" Delay classification: ").append(delay.code())
                .append(" — ").append(delay.reason())
                .append(" (events recorded: ").append(eventCount).append(").");
        return sb.toString();
    }

    private static long elapsedSeconds(Instant from, Instant now) {
        if (from == null || now == null) {
            return 0L;
        }
        return Math.max(0L, Duration.between(from, now).getSeconds());
    }

    private static Instant toInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        return null;
    }

    public record OrderData(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            String status,
            String paymentStatus,
            Object total,
            double deliveryLat,
            double deliveryLng,
            Instant createdAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt,
            Instant updatedAt
    ) {}

    public record RestaurantData(double lat, double lng) {}

    public record RiderData(UUID id, String status, Instant lastSeenAt, Double lat, Double lng) {}

    public record DelayClassification(String code, String reason, long elapsedSeconds, String opsAction) {
        public Map<String, Object> toMap() {
            return Map.of(
                    "code", code,
                    "reason", reason,
                    "elapsed_seconds", elapsedSeconds,
                    "ops_action", opsAction
            );
        }
    }
}
