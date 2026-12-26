package com.tomato.dispatch.dispatch;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DispatchWorker {

    private static final int MAX_JOBS_PER_TICK = 10;

    private final DispatchService dispatchService;

    public DispatchWorker(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @Scheduled(fixedDelay = 1000)
    public void processNext() {
        dispatchService.expireTimedOutOffers();
        for (int i = 0; i < MAX_JOBS_PER_TICK; i++) {
            if (!dispatchService.processNextJob()) {
                break;
            }
        }
    }
}
