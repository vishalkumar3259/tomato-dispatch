package com.tomato.dispatch.offers;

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

    public OfferController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/riders/{riderId}/offers")
    public ResponseEntity<?> listOffers(
            @PathVariable UUID riderId,
            Authentication auth
    ) {
        UUID callerId = UUID.fromString(auth.getName());
        if (!callerId.equals(riderId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "Cannot view offers for another rider"));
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
                    .body(Map.of("error", "Rider token does not match path riderId"));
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
            return ResponseEntity.notFound().build();
        }

        Map<String, Object> offer = rows.get(0);
        if (!"PENDING".equals(offer.get("status"))) {
            return ResponseEntity.status(409)
                    .body(Map.of("error", "Offer is not PENDING"));
        }

        UUID offerRiderId = (UUID) offer.get("rider_id");
        if (!riderId.equals(offerRiderId)) {
            return ResponseEntity.status(403)
                    .body(Map.of("error", "Offer belongs to another rider"));
        }

        UUID orderId = (UUID) offer.get("order_id");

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
            return ResponseEntity.status(409)
                    .body(Map.of("error", "Offer expired, already handled, or not assigned to rider"));
        }

        int updatedOrders = jdbc.update(
                """
                UPDATE orders
                SET rider_id = ?
                WHERE id = ? AND rider_id IS NULL
                """,
                riderId,
                orderId
        );
        if (updatedOrders == 0) {
            throw new IllegalStateException("Order already assigned to another rider");
        }

        jdbc.update(
                """
                UPDATE riders
                SET active_load = COALESCE(active_load, 0) + 1
                WHERE id = ?
                """,
                riderId
        );

        return ResponseEntity.ok(
                Map.of(
                        "offerId", offerId,
                        "orderId", orderId,
                        "riderId", riderId,
                        "status", "ACCEPTED"
                )
        );
    }
}
