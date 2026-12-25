package com.tomato.dispatch.dispatch;

import java.util.UUID;

public record DispatchJob(long id, UUID orderId, int attempts) {}