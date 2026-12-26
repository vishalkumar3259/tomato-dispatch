package com.tomato.dispatch.orders;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.orders.dto.CreateOrderRequest;
import com.tomato.dispatch.orders.dto.OrderEventResponse;
import com.tomato.dispatch.orders.dto.OrderResponse;
import com.tomato.dispatch.orders.dto.UpdateOrderStatusRequest;
import jakarta.validation.Valid;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/orders")
public class OrdersController {

    private final OrdersService ordersService;
    private final OrderTrackingService trackingService;

    public OrdersController(OrdersService ordersService, OrderTrackingService trackingService) {
        this.ordersService = ordersService;
        this.trackingService = trackingService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public OrderResponse createOrder(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request
    ) {
        String subject = jwt.getSubject();
        if (subject == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing token subject");
        }
        UUID customerId = UUID.fromString(subject);
        String role = jwt.getClaimAsString("role");
        return ordersService.createOrder(customerId, role, idempotencyKey, request);
    }

    @GetMapping("/{id}")
    public OrderResponse getOrder(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id
    ) {
        String subject = jwt.getSubject();
        if (subject == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing token subject");
        }
        UUID callerId = UUID.fromString(subject);
        String role = jwt.getClaimAsString("role");
        return ordersService.getOrder(id, callerId, role);
    }

//    @GetMapping("/{id}")
//    public OrdersService.OrderSummary getOrder(@PathVariable UUID id, Authentication auth) {
//        UUID actorId = UUID.fromString(auth.getName());
//        boolean isAdmin = hasRole(auth, "ROLE_ADMIN");
//        boolean isRider = hasRole(auth, "ROLE_RIDER");
//        return ordersService.getOrderForActor(id, actorId, isAdmin, isRider);
//    }

    @GetMapping("/{id}/events")
    public java.util.List<OrderEventResponse> getOrderEvents(@PathVariable UUID id, Authentication auth) {
        UUID actorId = UUID.fromString(auth.getName());
        boolean isAdmin = hasRole(auth, "ROLE_ADMIN");
        boolean isRider = hasRole(auth, "ROLE_RIDER");
        return ordersService.getOrderEvents(id, actorId, isAdmin, isRider);
    }

    @PostMapping("/{id}/status")
    public OrderResponse updateStatus(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id,
            @Valid @RequestBody UpdateOrderStatusRequest request
    ) {
        String subject = jwt.getSubject();
        if (subject == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing token subject");
        }
        String targetStatus = request.status().trim().toUpperCase(Locale.ROOT);
        return ordersService.transitionStatus(
                id,
                UUID.fromString(subject),
                jwt.getClaimAsString("role"),
                targetStatus,
                request.reason()
        );
    }

    @PostMapping("/{id}/accept")
    public OrderResponse acceptOrder(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return ordersService.transitionStatus(id, UUID.fromString(jwt.getSubject()), jwt.getClaimAsString("role"), "ACCEPTED");
    }

    @PostMapping("/{id}/ready")
    public OrderResponse readyOrder(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return ordersService.transitionStatus(id, UUID.fromString(jwt.getSubject()), jwt.getClaimAsString("role"), "READY");
    }

    @PostMapping("/{id}/pickup")
    public OrderResponse pickupOrder(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return ordersService.transitionStatus(id, UUID.fromString(jwt.getSubject()), jwt.getClaimAsString("role"), "PICKED_UP");
    }

    @PostMapping("/{id}/deliver")
    public OrderResponse deliverOrder(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return ordersService.transitionStatus(id, UUID.fromString(jwt.getSubject()), jwt.getClaimAsString("role"), "DELIVERED");
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter trackOrder(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        String subject = jwt.getSubject();
        if (subject == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing token subject");
        }
        UUID callerId = UUID.fromString(subject);
        String role = jwt.getClaimAsString("role");

        // Enforce authorization before subscribing to SSE stream
        ordersService.getOrder(id, callerId, role);

        return trackingService.subscribe(id);
    }

    private boolean hasRole(Authentication auth, String role) {
        return auth.getAuthorities().stream().anyMatch(a -> role.equals(a.getAuthority()));
    }
}