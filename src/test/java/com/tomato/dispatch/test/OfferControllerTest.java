package com.tomato.dispatch.test;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.offers.OfferController;
import com.tomato.dispatch.orders.OrderTrackingService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OfferControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void listOffersReturnsRequiredSnakeCaseContract() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        OrderTrackingService tracking = mock(OrderTrackingService.class);
        OfferController controller = new OfferController(jdbc, tracking);

        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        Authentication auth = new UsernamePasswordAuthenticationToken(riderId.toString(), null, List.of());

        when(jdbc.query(anyString(), any(RowMapper.class), any(UUID.class))).thenReturn(List.of(Map.of(
                "offer_id", offerId,
                "order_id", orderId,
                "status", "PENDING",
                "expires_at", Timestamp.from(Instant.now().plusSeconds(30)).toInstant().toString()
        )));

        ResponseEntity<?> response = controller.listOffers(riderId, auth);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertTrue(body.containsKey("offers"));
        List<Map<String, Object>> offers = (List<Map<String, Object>>) body.get("offers");
        assertEquals(offerId, offers.get(0).get("offer_id"));
        assertEquals(orderId, offers.get(0).get("order_id"));
    }

    @Test
    void acceptReturnsSnakeCaseAndLogsEventWhenGuardsPass() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        OrderTrackingService tracking = mock(OrderTrackingService.class);
        OfferController controller = new OfferController(jdbc, tracking);

        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        Authentication auth = new UsernamePasswordAuthenticationToken(riderId.toString(), null, List.of());

        when(jdbc.queryForList(anyString(), any(UUID.class))).thenReturn(List.of(Map.of(
                "id", offerId,
                "order_id", orderId,
                "rider_id", riderId,
                "status", "PENDING"
        )));
        when(jdbc.update(contains("UPDATE offers"), eq(offerId), eq(riderId))).thenReturn(1);
        when(jdbc.update(contains("UPDATE orders"), eq(riderId), eq(orderId))).thenReturn(1);
        when(jdbc.update(contains("UPDATE riders"), eq(riderId))).thenReturn(1);
        when(jdbc.update(contains("INSERT INTO order_events"), eq(orderId), eq(offerId.toString()), eq(riderId.toString()))).thenReturn(1);

        ResponseEntity<?> response = controller.acceptNested(riderId, offerId, auth);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(offerId, body.get("offer_id"));
        assertEquals(orderId, body.get("order_id"));
        assertEquals(riderId, body.get("rider_id"));
        assertEquals("ACCEPTED", body.get("status"));
        verify(tracking).publishOrderUpdateAfterCommit(orderId);
    }

    @Test
    void acceptRejectsExpiredOfferWith409() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        OrderTrackingService tracking = mock(OrderTrackingService.class);
        OfferController controller = new OfferController(jdbc, tracking);

        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        Authentication auth = new UsernamePasswordAuthenticationToken(riderId.toString(), null, List.of());

        when(jdbc.queryForList(anyString(), any(UUID.class))).thenReturn(List.of(Map.of(
                "id", offerId,
                "order_id", orderId,
                "rider_id", riderId,
                "status", "PENDING"
        )));
        when(jdbc.update(contains("UPDATE offers"), eq(offerId), eq(riderId))).thenReturn(0);

        ApiException ex = assertThrows(ApiException.class, () -> controller.acceptNested(riderId, offerId, auth));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("OFFER_EXPIRED", ex.getCode());
    }

    @Test
    void acceptRejectsCapacityOverflowWith409Never500() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        OrderTrackingService tracking = mock(OrderTrackingService.class);
        OfferController controller = new OfferController(jdbc, tracking);

        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        Authentication auth = new UsernamePasswordAuthenticationToken(riderId.toString(), null, List.of());

        when(jdbc.queryForList(anyString(), any(UUID.class))).thenReturn(List.of(Map.of(
                "id", offerId,
                "order_id", orderId,
                "rider_id", riderId,
                "status", "PENDING"
        )));
        when(jdbc.update(contains("UPDATE offers"), eq(offerId), eq(riderId))).thenReturn(1);
        when(jdbc.update(contains("UPDATE orders"), eq(riderId), eq(orderId))).thenReturn(1);
        when(jdbc.update(contains("UPDATE riders"), eq(riderId))).thenReturn(0);

        ApiException ex = assertThrows(ApiException.class, () -> controller.acceptNested(riderId, offerId, auth));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("RIDER_AT_CAPACITY", ex.getCode());
    }

    @Test
    void acceptRejectsAlreadyAssignedOrderWith409() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        OrderTrackingService tracking = mock(OrderTrackingService.class);
        OfferController controller = new OfferController(jdbc, tracking);

        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        Authentication auth = new UsernamePasswordAuthenticationToken(riderId.toString(), null, List.of());

        when(jdbc.queryForList(anyString(), any(UUID.class))).thenReturn(List.of(Map.of(
                "id", offerId,
                "order_id", orderId,
                "rider_id", riderId,
                "status", "PENDING"
        )));
        when(jdbc.update(contains("UPDATE offers"), eq(offerId), eq(riderId))).thenReturn(1);
        when(jdbc.update(contains("UPDATE orders"), eq(riderId), eq(orderId))).thenReturn(0);

        ApiException ex = assertThrows(ApiException.class, () -> controller.acceptNested(riderId, offerId, auth));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("ORDER_ALREADY_ASSIGNED", ex.getCode());
    }

    @Test
    void acceptRejectsMismatchedRiderWith403() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        OrderTrackingService tracking = mock(OrderTrackingService.class);
        OfferController controller = new OfferController(jdbc, tracking);

        UUID pathRiderId = UUID.randomUUID();
        UUID tokenRiderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        Authentication auth = new UsernamePasswordAuthenticationToken(tokenRiderId.toString(), null, List.of());

        ResponseEntity<?> response = controller.acceptNested(pathRiderId, offerId, auth);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }
}
