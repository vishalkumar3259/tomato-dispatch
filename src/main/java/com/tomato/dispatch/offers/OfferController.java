package com.tomato.dispatch.offers;

import com.tomato.dispatch.common.ApiError;
import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.orders.OrderTrackingService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OfferController {

    private final JdbcTemplate jdbc;
    private final OrderTrackingService trackingService;

    public OfferController(JdbcTemplate jdbc, OrderTrackingService trackingService) {
        this.jdbc = jdbc;
        this.trackingService = trackingService;
    }

    @GetMapping("/api/riders/{riderId}/offers")
    public ResponseEntity<?> listOffers(
            @PathVariable UUID riderId,
            Authentication auth
    ) {
        UUID callerId = UUID.fromString(auth.getName());
        if (!callerId.equals(riderId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiError.of("FORBIDDEN", "Cannot view offers for another rider"));
        }

        List<Map<String, Object>> offers = jdbc.query(
                """
                SELECT id AS offer_id, order_id, status, expires_at
                FROM offers
                WHERE rider_id = ? AND status = 'PENDING' AND expires_at > NOW()
                ORDER BY expires_at ASC
                """,
                (rs, rowNum) -> Map.of(
                        "offer_id", rs.getObject("offer_id", UUID.class),
                        "order_id", rs.getObject("order_id", UUID.class),
                        "status", rs.getString("status"),
                        "expires_at", rs.getTimestamp("expires_at").toInstant().toString()
                ),
                riderId
        );

        return ResponseEntity.ok(Map.of("offers", offers));
    }

    @PostMapping("/api/offers/{offerId}/accept")
    @Transactional
    public ResponseEntity<?> accept(
            @PathVariable UUID offerId,
            Authentication auth
    ) {
        UUID riderId = UUID.fromString(auth.getName());
        return acceptOffer(riderId, offerId);
    }

    @PostMapping("/api/riders/{riderId}/offers/{offerId}/accept")
    @Transactional
    public ResponseEntity<?> acceptNested(
            @PathVariable UUID riderId,
            @PathVariable UUID offerId,
            Authentication auth
    ) {
        UUID callerId = UUID.fromString(auth.getName());
        if (!callerId.equals(riderId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiError.of("FORBIDDEN", "Rider token does not match path riderId"));
        }
        return acceptOffer(riderId, offerId);
    }

    private ResponseEntity<?> acceptOffer(UUID riderId, UUID offerId) {
        var rows = jdbc.queryForList(
                """
                SELECT id, order_id, rider_id, status
                FROM offers
                WHERE id = ?
                """,
                offerId
        );
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found");
        }

        Map<String, Object> offer = rows.get(0);
        UUID offerRiderId = (UUID) offer.get("rider_id");
        if (!riderId.equals(offerRiderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer belongs to another rider");
        }

        if (!"PENDING".equals(offer.get("status"))) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING", "Offer is not PENDING");
        }

        UUID orderId = (UUID) offer.get("order_id");

        // 1. Atomic offer transition guarded by status and 30s expiry
        int updatedOffers = jdbc.update(
                """
                UPDATE offers
                SET status = 'ACCEPTED', responded_at = NOW()
                WHERE id = ? AND rider_id = ? AND status = 'PENDING' AND expires_at > NOW()
                """,
                offerId,
                riderId
        );
        if (updatedOffers == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED",
                    "Offer expired, already handled, or not assigned to rider");
        }

        // 2. Atomic order assignment guard (prevents double assignment)
        int updatedOrders = jdbc.update(
                """
                UPDATE orders
                SET rider_id = ?, updated_at = NOW()
                WHERE id = ? AND rider_id IS NULL AND status NOT IN ('CANCELLED', 'DELIVERED')
                """,
                riderId,
                orderId
        );
        if (updatedOrders == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED",
                    "Order already assigned to another rider or no longer assignable");
        }

        // 3. Atomic rider capacity guard (prevents capacity overflow, returns 409 never 500)
        int updatedRiders = jdbc.update(
                """
                UPDATE riders
                SET active_load = COALESCE(active_load, 0) + 1
                WHERE id = ? AND COALESCE(active_load, 0) < capacity
                """,
                riderId
        );
        if (updatedRiders == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "RIDER_AT_CAPACITY",
                    "Rider has reached maximum concurrent delivery capacity");
        }

        // 4. Record audit event
        jdbc.update(
                """
                INSERT INTO order_events (order_id, type, data)
                VALUES (?, 'OFFER_ACCEPTED', jsonb_build_object('offer_id', ?::text, 'rider_id', ?::text, 'status', 'ACCEPTED'))
                """,
                orderId,
                offerId.toString(),
                riderId.toString()
        );

        trackingService.publishOrderUpdateAfterCommit(orderId);

        return ResponseEntity.ok(
                Map.of(
                        "offer_id", offerId,
                        "order_id", orderId,
                        "rider_id", riderId,
                        "status", "ACCEPTED"
                )
        );
    }
}
