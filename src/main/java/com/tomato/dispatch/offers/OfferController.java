package com.tomato.dispatch.offers;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/offers")
public class OfferController {

    private final JdbcTemplate jdbc;

    public OfferController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostMapping("/{offerId}/accept")
    @Transactional
    public ResponseEntity<?> accept(
            @PathVariable UUID offerId,
            Authentication auth
    ) {
        UUID riderId = UUID.fromString(auth.getName());

        var rows = jdbc.queryForList("""
            SELECT id, order_id, rider_id, status
            FROM offers
            WHERE id = ?
            """, offerId);

        if (rows.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        Map<String, Object> offer = rows.get(0);
        if (!"PENDING".equals(offer.get("status"))) {
            return ResponseEntity.badRequest().body(Map.of("error", "Offer is not PENDING"));
        }

        UUID offerRiderId = (UUID) offer.get("rider_id");
        if (!riderId.equals(offerRiderId)) {
            return ResponseEntity.status(403).body(Map.of("error", "Offer belongs to another rider"));
        }

        UUID orderId = (UUID) offer.get("order_id");

        jdbc.update("""
            UPDATE offers
            SET status = 'ACCEPTED', responded_at = NOW()
            WHERE id = ?
            """, offerId);

        jdbc.update("""
            UPDATE orders
            SET rider_id = ?
            WHERE id = ?
            """, riderId, orderId);

        jdbc.update("""
            UPDATE riders
            SET active_load = COALESCE(active_load, 0) + 1
            WHERE id = ?
            """, riderId);

        return ResponseEntity.ok(Map.of(
                "offerId", offerId,
                "orderId", orderId,
                "riderId", riderId,
                "status", "ACCEPTED"
        ));
    }
}