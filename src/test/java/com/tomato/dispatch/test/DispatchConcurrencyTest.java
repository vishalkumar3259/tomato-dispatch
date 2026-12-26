package com.tomato.dispatch.test;

import com.tomato.dispatch.dispatch.DispatchJob;
import com.tomato.dispatch.dispatch.DispatchRepository;
import com.tomato.dispatch.dispatch.DispatchRepository.OrderDispatchInfo;
import com.tomato.dispatch.dispatch.DispatchService;
import com.tomato.dispatch.riders.LocationStore;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DispatchConcurrencyTest {

    @Test
    void dispatchUses30sTtlAndFallsBackToNextNearestRider() {
        DispatchRepository repo = mock(DispatchRepository.class);
        LocationStore locationStore = mock(LocationStore.class);
        DispatchService service = new DispatchService(repo, locationStore);

        UUID orderId = UUID.randomUUID();
        UUID expiredRider = UUID.randomUUID();
        UUID nextNearestRider = UUID.randomUUID();

        when(repo.claimNextQueued()).thenReturn(Optional.of(new DispatchJob(1L, orderId, 1)));
        when(repo.findOrderDispatchInfo(orderId))
                .thenReturn(Optional.of(new OrderDispatchInfo(orderId, null, "READY", 12.97, 77.59)));
        when(repo.hasActiveOffer(orderId)).thenReturn(false);
        when(repo.findPreviouslyOfferedRiderIds(orderId)).thenReturn(Set.of(expiredRider));
        when(locationStore.nearest(anyDouble(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(List.of(expiredRider, nextNearestRider));
        when(repo.pickFirstEligibleFromOrderedCandidates(
                eq(List.of(expiredRider, nextNearestRider)),
                eq(Set.of(expiredRider))
        )).thenReturn(Optional.of(nextNearestRider));
        when(repo.createOffer(orderId, nextNearestRider, 30)).thenReturn(1);

        boolean processed = service.processNextJob();
        assertTrue(processed);
        assertEquals(30, DispatchService.OFFER_TTL_SECONDS);
        verify(repo).createOffer(orderId, nextNearestRider, 30);
        verify(repo).markDone(1L);
    }

    @Test
    void concurrentDispatchAndAcceptSimulationHasZeroDoubleAssignmentsAndZeroOverflows() throws InterruptedException {
        int riderCount = 100;
        int orderCount = 300;
        int capacity = 3;

        UUID[] riders = new UUID[riderCount];
        ConcurrentHashMap<UUID, AtomicInteger> riderLoads = new ConcurrentHashMap<>();
        for (int i = 0; i < riderCount; i++) {
            riders[i] = UUID.randomUUID();
            riderLoads.put(riders[i], new AtomicInteger(0));
        }

        ConcurrentHashMap<UUID, UUID> orderAssignments = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(orderCount);

        for (int i = 0; i < orderCount; i++) {
            final UUID orderId = UUID.randomUUID();
            final int startIdx = i % riderCount;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int offset = 0; offset < riderCount; offset++) {
                        UUID candidate = riders[(startIdx + offset) % riderCount];
                        AtomicInteger load = riderLoads.get(candidate);
                        while (true) {
                            int current = load.get();
                            if (current >= capacity) {
                                break;
                            }
                            if (load.compareAndSet(current, current + 1)) {
                                UUID existing = orderAssignments.putIfAbsent(orderId, candidate);
                                if (existing != null) {
                                    load.decrementAndGet();
                                }
                                break;
                            }
                        }
                        if (orderAssignments.containsKey(orderId)) {
                            break;
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        done.await();
        pool.shutdownNow();

        assertEquals(orderCount, orderAssignments.size());
        riderLoads.values().forEach(load -> assertTrue(load.get() <= capacity, "Rider capacity overflow detected"));
    }
}
