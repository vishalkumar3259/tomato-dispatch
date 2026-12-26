package com.tomato.dispatch.riders;

import com.tomato.dispatch.orders.OrderTrackingService;
import com.tomato.dispatch.riders.dto.LocationPingRequest;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/riders")
public class LocationController {

    private final LocationStore locationStore;
    private final RiderRepository riderRepository;
    private final OrderTrackingService trackingService;

    public LocationController(
            LocationStore locationStore,
            RiderRepository riderRepository,
            OrderTrackingService trackingService
    ) {
        this.locationStore = locationStore;
        this.riderRepository = riderRepository;
        this.trackingService = trackingService;
    }

    @PostMapping("/{id}/location")
    public ResponseEntity<Map<String, Object>> pingLocation(
            @PathVariable UUID id,
            @Valid @RequestBody LocationPingRequest request,
            Authentication auth
    ) {
        authorizeRiderOrAdmin(id, auth);

        long nowMillis = locationStore.currentMillis();
        locationStore.recordPing(id, request.lat(), request.lng(), nowMillis);

        Instant now = Instant.ofEpochMilli(nowMillis);
        riderRepository.touchOnlineIfThrottled(id, now, now.minusSeconds(30));
        trackingService.publishRiderLocation(id, request.lat(), request.lng());

        return ResponseEntity.ok(Map.of(
                "rider_id", id.toString(),
                "status", "ONLINE",
                "recorded_at_ms", nowMillis
        ));
    }

    private void authorizeRiderOrAdmin(UUID riderId, Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unauthorized");
        }
        boolean isAdmin = auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(a -> a.equals("ROLE_ADMIN") || a.equals("ADMIN"));
        if (isAdmin) {
            return;
        }
        boolean isRider = auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(a -> a.equals("ROLE_RIDER") || a.equals("RIDER"));
        if (!isRider || !riderId.toString().equals(auth.getName())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Forbidden");
        }
    }
}