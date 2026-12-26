package com.tomato.dispatch.dispatch;

import com.tomato.dispatch.dispatch.DispatchRepository.OrderDispatchInfo;
import com.tomato.dispatch.riders.LocationStore;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DispatchService {

    public static final int OFFER_TTL_SECONDS = 30;
    private static final double SEARCH_RADIUS_KM = 25.0;
    private static final int GEO_LIMIT = 50;
    private static final int REQUEUE_DELAY_SECONDS = 5;

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final DispatchRepository repository;
    private final LocationStore locationStore;

    public DispatchService(DispatchRepository repository, LocationStore locationStore) {
        this.repository = repository;
        this.locationStore = locationStore;
    }

    @Transactional
    public int expireTimedOutOffers() {
        return repository.expireTimedOutOffersAndRequeue();
    }

    @Transactional
    public boolean processNextJob() {
        Optional<DispatchJob> claimed = repository.claimNextQueued();
        if (claimed.isEmpty()) {
            return false;
        }

        DispatchJob job = claimed.get();
        Optional<OrderDispatchInfo> infoOpt = repository.findOrderDispatchInfo(job.orderId());
        if (infoOpt.isEmpty()) {
            repository.markDone(job.id());
            return true;
        }

        OrderDispatchInfo info = infoOpt.get();
        if (info.riderId() != null
                || "CANCELLED".equals(info.status())
                || "DELIVERED".equals(info.status())
                || repository.hasActiveOffer(job.orderId())) {
            repository.markDone(job.id());
            return true;
        }

        Set<UUID> previouslyOffered = repository.findPreviouslyOfferedRiderIds(job.orderId());
        Optional<UUID> riderId = selectNearestEligibleRider(info, previouslyOffered);

        // If every nearby rider previously expired/declined, allow retry on next available online rider
        if (riderId.isEmpty() && !previouslyOffered.isEmpty()) {
            riderId = selectNearestEligibleRider(info, Collections.emptySet());
        }

        if (riderId.isEmpty()) {
            repository.requeue(job.id(), REQUEUE_DELAY_SECONDS);
            return true;
        }

        int created = repository.createOffer(job.orderId(), riderId.get(), OFFER_TTL_SECONDS);
        if (created == 0) {
            log.debug("Skipped duplicate offer creation for order {}", job.orderId());
        }
        repository.markDone(job.id());
        return true;
    }

    private Optional<UUID> selectNearestEligibleRider(OrderDispatchInfo info, Set<UUID> excludedIds) {
        try {
            List<UUID> geoCandidates = locationStore.nearest(
                    info.restaurantLat(),
                    info.restaurantLng(),
                    SEARCH_RADIUS_KM,
                    GEO_LIMIT
            );
            Optional<UUID> nearest = repository.pickFirstEligibleFromOrderedCandidates(geoCandidates, excludedIds);
            if (nearest.isPresent()) {
                return nearest;
            }
        } catch (Exception ex) {
            log.warn("Redis GEO lookup unavailable; falling back to DB rider selection: {}", ex.getMessage());
        }
        return repository.findFirstOnlineRider(excludedIds);
    }
}
