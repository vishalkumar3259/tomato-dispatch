package com.tomato.dispatch.dispatch;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Component
public class DispatchWorker {

    private final DispatchRepository repository;

    public DispatchWorker(DispatchRepository repository) {
        this.repository = repository;
    }

    @Scheduled(fixedDelay = 3000)
    @Transactional
    public void processNext() {
        Optional<DispatchJob> claimed = repository.claimNextQueued();
        if (claimed.isEmpty()) {
            return;
        }

        DispatchJob job = claimed.get();
        Optional<UUID> riderId = repository.findFirstOnlineRider();

        if (riderId.isEmpty()) {
            repository.requeue(job.id(), 10);
            return;
        }

        repository.createOffer(job.orderId(), riderId.get(), 45);
        repository.markDone(job.id());
    }
}