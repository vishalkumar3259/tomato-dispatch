package com.tomato.dispatch.orders;

import com.tomato.dispatch.common.GeoUtils;
import com.tomato.dispatch.orders.dto.OrderTrackingSnapshot;
import com.tomato.dispatch.orders.dto.OrderTrackingSnapshot.RiderLocation;
import com.tomato.dispatch.riders.LocationStore;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Point;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Service
public class OrderTrackingService {

    private static final Logger log = LoggerFactory.getLogger(OrderTrackingService.class);
    private static final long SSE_TIMEOUT_MS = 60_000L;

    private final JdbcClient jdbcClient;
    private final LocationStore locationStore;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();

    public OrderTrackingService(
            JdbcClient jdbcClient,
            LocationStore locationStore,
            ObjectMapper objectMapper
    ) {
        this.jdbcClient = jdbcClient;
        this.locationStore = locationStore;
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribe(UUID orderId) {
        OrderTrackingSnapshot snapshot = buildSnapshot(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emitters.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(ex -> {
            cleanup.run();
            emitter.completeWithError(ex);
        });

        try {
            emitter.send(SseEmitter.event()
                    .name("order-status")
                    .data(snapshot));
            if (isTerminal(snapshot.status())) {
                cleanup.run();
                emitter.complete();
            }
        } catch (Exception ex) {
            cleanup.run();
            emitter.completeWithError(ex);
        }

        return emitter;
    }

    public void publishOrderUpdateAfterCommit(UUID orderId) {
        if (!hasListeners(orderId)) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publishOrderUpdate(orderId);
                }
            });
        } else {
            publishOrderUpdate(orderId);
        }
    }

    public void publishOrderUpdate(UUID orderId) {
        List<SseEmitter> listeners = emitters.get(orderId);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        try {
            Optional<OrderTrackingSnapshot> snapshotOpt = buildSnapshot(orderId);
            if (snapshotOpt.isEmpty()) {
                return;
            }
            broadcast(orderId, "order-status", snapshotOpt.get());
        } catch (Exception ex) {
            log.warn("Failed to publish SSE update for order {}", orderId, ex);
        }
    }

    public void publishRiderLocation(UUID riderId, double lat, double lng) {
        if (emitters.isEmpty()) {
            return;
        }
        try {
            List<UUID> trackedOrderIds = emitters.keySet().stream().toList();
            if (trackedOrderIds.isEmpty()) {
                return;
            }
            List<UUID> activeForRider = jdbcClient.sql("""
                    SELECT id
                    FROM orders
                    WHERE rider_id = :riderId
                      AND id IN (:orderIds)
                      AND status NOT IN ('DELIVERED', 'CANCELLED')
                    """)
                    .param("riderId", riderId)
                    .param("orderIds", trackedOrderIds)
                    .query(UUID.class)
                    .list();

            for (UUID orderId : activeForRider) {
                buildSnapshot(orderId, new RiderLocation(lat, lng))
                        .ifPresent(snapshot -> broadcast(orderId, "order-status", snapshot));
            }
        } catch (Exception ex) {
            log.warn("Failed to publish rider location SSE update for rider {}", riderId, ex);
        }
    }

    public Optional<OrderTrackingSnapshot> buildSnapshot(UUID orderId) {
        return buildSnapshot(orderId, null);
    }

    private Optional<OrderTrackingSnapshot> buildSnapshot(UUID orderId, RiderLocation overrideLocation) {
        List<Map<String, Object>> rows = jdbcClient.sql("""
                SELECT o.id, o.customer_id, o.restaurant_id, o.rider_id, o.status, o.payment_status,
                       o.total, o.delivery_lat, o.delivery_lng, o.items, o.created_at, o.updated_at,
                       r.lat AS restaurant_lat, r.lng AS restaurant_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = :id
                """)
                .param("id", orderId)
                .query()
                .listOfRows();

        if (rows.isEmpty()) {
            return Optional.empty();
        }

        Map<String, Object> row = rows.get(0);
        UUID riderId = (UUID) row.get("rider_id");
        String status = (String) row.get("status");
        double deliveryLat = ((Number) row.get("delivery_lat")).doubleValue();
        double deliveryLng = ((Number) row.get("delivery_lng")).doubleValue();
        double restLat = ((Number) row.get("restaurant_lat")).doubleValue();
        double restLng = ((Number) row.get("restaurant_lng")).doubleValue();

        RiderLocation riderLocation = overrideLocation;
        if (riderLocation == null && riderId != null) {
            try {
                Optional<Point> point = locationStore.getLocation(riderId);
                if (point.isPresent()) {
                    riderLocation = new RiderLocation(point.get().getY(), point.get().getX());
                }
            } catch (Exception ex) {
                log.debug("Could not read Redis location for rider {}: {}", riderId, ex.getMessage());
            }
        }

        GeoUtils.EtaEstimate eta = GeoUtils.estimateEta(
                status,
                restLat,
                restLng,
                deliveryLat,
                deliveryLng,
                riderLocation != null ? riderLocation.lat() : null,
                riderLocation != null ? riderLocation.lng() : null
        );

        List<Object> items = parseItems(row.get("items"));
        Instant createdAt = toInstant(row.get("created_at"));
        Instant updatedAt = toInstant(row.get("updated_at"));

        return Optional.of(new OrderTrackingSnapshot(
                (UUID) row.get("id"),
                (UUID) row.get("customer_id"),
                (UUID) row.get("restaurant_id"),
                riderId,
                status,
                (String) row.get("payment_status"),
                (java.math.BigDecimal) row.get("total"),
                deliveryLat,
                deliveryLng,
                items,
                createdAt,
                eta.etaSeconds(),
                eta.etaMinutes(),
                eta.distanceKm(),
                riderLocation,
                updatedAt != null ? updatedAt : Instant.now()
        ));
    }

    private void broadcast(UUID orderId, String eventName, OrderTrackingSnapshot snapshot) {
        List<SseEmitter> listeners = emitters.get(orderId);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : listeners) {
            try {
                emitter.send(SseEmitter.event()
                        .name(eventName)
                        .data(snapshot));
                if (isTerminal(snapshot.status())) {
                    removeEmitter(orderId, emitter);
                    emitter.complete();
                }
            } catch (Exception ex) {
                removeEmitter(orderId, emitter);
            }
        }
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        List<SseEmitter> listeners = emitters.get(orderId);
        if (listeners != null) {
            listeners.remove(emitter);
            if (listeners.isEmpty()) {
                emitters.remove(orderId, listeners);
            }
        }
    }

    private boolean hasListeners(UUID orderId) {
        List<SseEmitter> listeners = emitters.get(orderId);
        return listeners != null && !listeners.isEmpty();
    }

    private boolean isTerminal(String status) {
        return "DELIVERED".equals(status) || "CANCELLED".equals(status);
    }

    private List<Object> parseItems(Object rawItems) {
        if (rawItems == null) {
            return List.of();
        }
        String json = rawItems.toString();
        if (json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Object>>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private Instant toInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant();
        }
        return null;
    }
}
