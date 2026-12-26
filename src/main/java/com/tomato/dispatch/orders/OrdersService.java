package com.tomato.dispatch.orders;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.orders.dto.CreateOrderRequest;
import com.tomato.dispatch.orders.dto.OrderEventResponse;
import com.tomato.dispatch.orders.dto.OrderResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Service
public class OrdersService {

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;
    private final OrderTrackingService trackingService;

    public OrdersService(
            JdbcClient jdbcClient,
            ObjectMapper objectMapper,
            OrderTrackingService trackingService
    ) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
        this.trackingService = trackingService;
    }

    @Transactional
    public OrderResponse createOrder(
            UUID customerId,
            String role,
            String idempotencyKey,
            CreateOrderRequest request
    ) {
        if (!"CUSTOMER".equals(role)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only customers can create orders");
        }

        String normalizedKey = (idempotencyKey == null || idempotencyKey.isBlank())
                ? null
                : idempotencyKey.trim();

        String itemsJson = toJson(request.items());
        String requestHash = sha256(
                request.restaurantId() + "|" + request.total() + "|" +
                        request.deliveryLat() + "|" + request.deliveryLng() + "|" + itemsJson
        );

        // 1. Check idempotency key before inserting
        if (normalizedKey != null) {
            Optional<IdemRecord> existing = findIdemKey(customerId, normalizedKey);
            if (existing.isPresent()) {
                if (!existing.get().requestHash().equals(requestHash)) {
                    throw new ApiException(
                            HttpStatus.CONFLICT,
                            "IDEMPOTENCY_CONFLICT",
                            "Idempotency-Key was already used with a different request payload"
                    );
                }
                return fetchOrderById(existing.get().orderId());
            }
        }

        // 2. Verify restaurant exists
        boolean restaurantExists = jdbcClient.sql("SELECT COUNT(*) FROM restaurants WHERE id = :id")
                .param("id", request.restaurantId())
                .query(Long.class)
                .single() > 0;
        if (!restaurantExists) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Restaurant not found");
        }

        // 3. Resolve delivery coordinates (fallback to customer's stored lat/lng)
        double deliveryLat;
        double deliveryLng;
        if (request.deliveryLat() != null && request.deliveryLng() != null) {
            deliveryLat = request.deliveryLat();
            deliveryLng = request.deliveryLng();
        } else {
            LatLng fallback = jdbcClient.sql("SELECT lat, lng FROM customers WHERE id = :id")
                    .param("id", customerId)
                    .query((rs, rowNum) -> new LatLng(rs.getDouble("lat"), rs.getDouble("lng")))
                    .optional()
                    .orElseThrow(() -> new ApiException(
                            HttpStatus.NOT_FOUND,
                            "NOT_FOUND",
                            "Customer profile not found"
                    ));
            deliveryLat = fallback.lat();
            deliveryLng = fallback.lng();
        }

        // 4. Insert order
        UUID orderId = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total, delivery_lat, delivery_lng, items)
                VALUES (:id, :customerId, :restaurantId, 'PLACED', 'PENDING', :total, :deliveryLat, :deliveryLng, CAST(:items AS jsonb))
                """)
                .param("id", orderId)
                .param("customerId", customerId)
                .param("restaurantId", request.restaurantId())
                .param("total", request.total())
                .param("deliveryLat", deliveryLat)
                .param("deliveryLng", deliveryLng)
                .param("items", itemsJson)
                .update();

        // 5. Save idempotency key (handles concurrent duplicate retries)
        if (normalizedKey != null) {
            try {
                jdbcClient.sql("""
                        INSERT INTO idempotency_keys (customer_id, idem_key, request_hash, order_id)
                        VALUES (:customerId, :idemKey, :requestHash, :orderId)
                        """)
                        .param("customerId", customerId)
                        .param("idemKey", normalizedKey)
                        .param("requestHash", requestHash)
                        .param("orderId", orderId)
                        .update();
            } catch (DuplicateKeyException ex) {
                Optional<IdemRecord> raced = findIdemKey(customerId, normalizedKey);
                if (raced.isPresent()) {
                    if (!raced.get().requestHash().equals(requestHash)) {
                        throw new ApiException(
                                HttpStatus.CONFLICT,
                                "IDEMPOTENCY_CONFLICT",
                                "Idempotency-Key was already used with a different request payload"
                        );
                    }
                    return fetchOrderById(raced.get().orderId());
                }
                throw ex;
            }
        }

        // 6. Log initial order event
        jdbcClient.sql("""
        INSERT INTO order_events (order_id, type, data)
        VALUES (:orderId, 'ORDER_PLACED', CAST(:payload AS jsonb))
        """)
                .param("orderId", orderId)
                .param("payload", toJson(java.util.Map.of("status", "PLACED")))
                .update();

        // 7. Enqueue dispatch job
        jdbcClient.sql("""
        INSERT INTO dispatch_jobs (order_id, status)
        VALUES (:orderId, 'QUEUED')
        """)
                .param("orderId", orderId)
                .update();

        return fetchOrderById(orderId);
    }

    public OrderResponse getOrder(UUID orderId, UUID callerId, String role) {
        OrderResponse order = fetchOrderById(orderId);

        boolean allowed = callerId.equals(order.customerId())
                || callerId.equals(order.restaurantId())
                || (order.riderId() != null && callerId.equals(order.riderId()))
                || "ADMIN".equals(role);

        if (!allowed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed to view this order");
        }
        return order;
    }

    private Optional<IdemRecord> findIdemKey(UUID customerId, String idemKey) {
        return jdbcClient.sql("""
                SELECT request_hash, order_id
                FROM idempotency_keys
                WHERE customer_id = :customerId AND idem_key = :idemKey
                """)
                .param("customerId", customerId)
                .param("idemKey", idemKey)
                .query((rs, rowNum) -> new IdemRecord(
                        rs.getString("request_hash"),
                        rs.getObject("order_id", UUID.class)
                ))
                .optional();
    }

    private OrderResponse fetchOrderById(UUID orderId) {
        return jdbcClient.sql("""
                SELECT id, customer_id, restaurant_id, rider_id, status, payment_status,
                       total, delivery_lat, delivery_lng, items, created_at
                FROM orders
                WHERE id = :id
                """)
                .param("id", orderId)
                .query(this::mapOrder)
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Order not found"));
    }

    private OrderResponse mapOrder(ResultSet rs, int rowNum) throws SQLException {
        String itemsJson = rs.getString("items");
        List<Object> items = fromJsonList(itemsJson);
        Timestamp createdTs = rs.getTimestamp("created_at");
        Instant createdAt = createdTs != null ? createdTs.toInstant() : null;
        BigDecimal total = rs.getBigDecimal("total");

        return new OrderResponse(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("rider_id", UUID.class),
                rs.getString("status"),
                rs.getString("payment_status"),
                total,
                rs.getDouble("delivery_lat"),
                rs.getDouble("delivery_lng"),
                items,
                createdAt
        );
    }

    private String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    private List<Object> fromJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return objectMapper.readValue(json, new TypeReference<List<Object>>() {});
    }

    private String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private record IdemRecord(String requestHash, UUID orderId) {}
    private record LatLng(double lat, double lng) {}

    public record OrderSummary(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            String status,
            String paymentStatus,
            java.math.BigDecimal total,
            double deliveryLat,
            double deliveryLng,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {}

    public OrderSummary getOrderForActor(UUID orderId, UUID actorId, boolean isAdmin, boolean isRider) {
        OrderSummary order = jdbcClient.sql("""
      SELECT id, customer_id, restaurant_id, rider_id, status, payment_status,
             total, delivery_lat, delivery_lng, created_at, updated_at
      FROM orders
      WHERE id = :id
      """)
                .param("id", orderId)
                .query((rs, rowNum) -> new OrderSummary(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("status"),
                        rs.getString("payment_status"),
                        rs.getBigDecimal("total"),
                        rs.getDouble("delivery_lat"),
                        rs.getDouble("delivery_lng"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)
                ))
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        boolean allowed = isAdmin
                || actorId.equals(order.customerId())
                || (isRider && actorId.equals(order.riderId()));

        if (!allowed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed to view this order");
        }
        return order;
    }

    public java.util.List<OrderEventResponse> getOrderEvents(
            UUID orderId, UUID actorId, boolean isAdmin, boolean isRider
    ) {
        getOrderForActor(orderId, actorId, isAdmin, isRider);

        return jdbcClient.sql("""
      SELECT id, order_id, type, data::text AS data, created_at
      FROM order_events
      WHERE order_id = :orderId
      ORDER BY id ASC
      """)
                .param("orderId", orderId)
                .query((rs, rowNum) -> new OrderEventResponse(
                        rs.getLong("id"),
                        rs.getObject("order_id", UUID.class),
                        rs.getString("type"),
                        rs.getString("data"),
                        rs.getObject("created_at", OffsetDateTime.class)
                ))
                .list();
    }

    @Transactional
    public OrderResponse transitionStatus(UUID orderId, UUID actorId, String role, String targetStatus) {
        return transitionStatus(orderId, actorId, role, targetStatus, null);
    }

    @Transactional
    public OrderResponse transitionStatus(
            UUID orderId,
            UUID actorId,
            String role,
            String targetStatus,
            String reason
    ) {
        OrderResponse current = fetchOrderById(orderId);
        String from = current.status();

        boolean isAdmin = "ADMIN".equals(role);
        boolean isCustomer = "CUSTOMER".equals(role) && actorId.equals(current.customerId());
        boolean isRestaurant = "RESTAURANT".equals(role) && actorId.equals(current.restaurantId());
        boolean isRider = "RIDER".equals(role) && current.riderId() != null && actorId.equals(current.riderId());

        String timestampColumn;
        switch (targetStatus) {
            case "ACCEPTED" -> {
                if (!"PLACED".equals(from)) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                            "Cannot transition order from " + from + " to ACCEPTED");
                }
                if (!"PAID".equals(current.paymentStatus())) {
                    throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_REQUIRED",
                            "Order cannot be accepted before payment succeeds");
                }
                if (!isRestaurant && !isAdmin) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Only restaurant owner or admin can accept order");
                }
                timestampColumn = "accepted_at";
            }
            case "READY" -> {
                if (!"ACCEPTED".equals(from)) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                            "Cannot transition order from " + from + " to READY");
                }
                if (!isRestaurant && !isAdmin) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Only restaurant owner or admin can mark order ready");
                }
                timestampColumn = "ready_at";
            }
            case "PICKED_UP" -> {
                if (!"READY".equals(from)) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                            "Cannot transition order from " + from + " to PICKED_UP");
                }
                if (!isRider && !isAdmin) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Only assigned rider or admin can pick up order");
                }
                timestampColumn = "picked_up_at";
            }
            case "DELIVERED" -> {
                if (!"PICKED_UP".equals(from)) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                            "Cannot transition order from " + from + " to DELIVERED");
                }
                if (!isRider && !isAdmin) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Only assigned rider or admin can deliver order");
                }
                timestampColumn = "delivered_at";
            }
            case "CANCELLED" -> {
                boolean allowedState = "PLACED".equals(from)
                        || "ACCEPTED".equals(from)
                        || ("READY".equals(from) && isAdmin);
                if (!allowedState) {
                    throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                            "Cannot cancel order in status " + from);
                }
                boolean allowedActor = isAdmin
                        || (isCustomer && "PLACED".equals(from))
                        || (isRestaurant && ("PLACED".equals(from) || "ACCEPTED".equals(from)));
                if (!allowedActor) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Not allowed to cancel this order in status " + from);
                }
                timestampColumn = "cancelled_at";
            }
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS",
                    "Unsupported order status: " + targetStatus);
        }

        int updated = jdbcClient.sql("""
            UPDATE orders
            SET status = :status, %s = NOW(), updated_at = NOW()
            WHERE id = :id AND status = :fromStatus
            """.formatted(timestampColumn))
                .param("status", targetStatus)
                .param("id", orderId)
                .param("fromStatus", from)
                .update();

        if (updated == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "Order status changed concurrently; please retry");
        }

        java.util.Map<String, Object> eventPayload = new java.util.LinkedHashMap<>();
        eventPayload.put("from", from);
        eventPayload.put("to", targetStatus);
        eventPayload.put("actor_id", actorId.toString());
        if (reason != null && !reason.isBlank()) {
            eventPayload.put("reason", reason.trim());
        }

        jdbcClient.sql("""
            INSERT INTO order_events (order_id, type, data)
            VALUES (:orderId, :type, CAST(:payload AS jsonb))
            """)
                .param("orderId", orderId)
                .param("type", "ORDER_" + targetStatus)
                .param("payload", toJson(eventPayload))
                .update();

        if ("READY".equals(targetStatus) && current.riderId() == null) {
            jdbcClient.sql("""
                INSERT INTO dispatch_jobs (order_id, status)
                SELECT :orderId, 'QUEUED'
                WHERE NOT EXISTS (
                    SELECT 1 FROM dispatch_jobs
                    WHERE order_id = :orderId AND status IN ('QUEUED', 'RUNNING')
                )
                """)
                    .param("orderId", orderId)
                    .update();
        }

        if ("DELIVERED".equals(targetStatus) && current.riderId() != null) {
            jdbcClient.sql("""
                UPDATE riders
                SET active_load = GREATEST(active_load - 1, 0)
                WHERE id = :riderId
                """)
                    .param("riderId", current.riderId())
                    .update();
        }

        if ("CANCELLED".equals(targetStatus)) {
            jdbcClient.sql("""
                UPDATE offers
                SET status = 'CANCELLED', responded_at = NOW()
                WHERE order_id = :orderId AND status = 'PENDING'
                """)
                    .param("orderId", orderId)
                    .update();

            jdbcClient.sql("""
                UPDATE dispatch_jobs
                SET status = 'DONE'
                WHERE order_id = :orderId AND status = 'QUEUED'
                """)
                    .param("orderId", orderId)
                    .update();

            if (current.riderId() != null) {
                jdbcClient.sql("""
                    UPDATE riders
                    SET active_load = GREATEST(active_load - 1, 0)
                    WHERE id = :riderId
                    """)
                        .param("riderId", current.riderId())
                        .update();
            }
        }

        trackingService.publishOrderUpdateAfterCommit(orderId);
        return fetchOrderById(orderId);
    }
}