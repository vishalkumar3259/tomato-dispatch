package com.tomato.dispatch.riders;

import java.util.Set;
import java.util.UUID;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class OfflineSweeper {

    private static final long STALE_WINDOW_MS = 60_000L;

    private final LocationStore locationStore;
    private final RiderRepository riderRepository;

    public OfflineSweeper(LocationStore locationStore, RiderRepository riderRepository) {
        this.locationStore = locationStore;
        this.riderRepository = riderRepository;
    }

    @Scheduled(fixedDelay = 5_000L)
    @Transactional
    public void sweepOfflineRiders() {
        long cutoff = locationStore.currentMillis() - STALE_WINDOW_MS;
        Set<String> staleIds = locationStore.findStaleRiders(cutoff);
        if (staleIds == null || staleIds.isEmpty()) {
            return;
        }

        locationStore.removeRiders(staleIds);

        for (String rawId : staleIds) {
            UUID riderId = UUID.fromString(rawId);
            riderRepository.markOffline(riderId);
            riderRepository.expirePendingOffersForRider(riderId);
        }
    }
}