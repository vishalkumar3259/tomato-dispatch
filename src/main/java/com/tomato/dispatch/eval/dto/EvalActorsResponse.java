package com.tomato.dispatch.eval.dto;

import java.util.List;
import java.util.UUID;

public record EvalActorsResponse(
        List<RiderActor> riders,
        List<SimpleActor> restaurants,
        List<SimpleActor> customers
) {
    public record RiderActor(UUID id, String token, int capacity) {}
    public record SimpleActor(UUID id, String token) {}
}
