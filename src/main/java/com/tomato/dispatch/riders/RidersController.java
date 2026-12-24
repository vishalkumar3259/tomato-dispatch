package com.tomato.dispatch.riders;

import com.tomato.dispatch.riders.dto.AvailabilityRequest;
import com.tomato.dispatch.riders.dto.LocationRequest;
import com.tomato.dispatch.riders.dto.RiderProfileResponse;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/riders/me")
@PreAuthorize("hasRole('RIDER')")
public class RidersController {

    private final RidersService ridersService;

    public RidersController(RidersService ridersService) {
        this.ridersService = ridersService;
    }

    @GetMapping
    public RiderProfileResponse me(Authentication auth) {
        return ridersService.getProfile(UUID.fromString(auth.getName()));
    }

    @PostMapping("/availability")
    public RiderProfileResponse updateAvailability(
            Authentication auth,
            @Valid @RequestBody AvailabilityRequest request
    ) {
        return ridersService.updateAvailability(UUID.fromString(auth.getName()), request.status());
    }

    @PostMapping("/location")
    public RiderProfileResponse updateLocation(
            Authentication auth,
            @Valid @RequestBody LocationRequest request
    ) {
        return ridersService.recordHeartbeat(UUID.fromString(auth.getName()), request.lat(), request.lng());
    }
}