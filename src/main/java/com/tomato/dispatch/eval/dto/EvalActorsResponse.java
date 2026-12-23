package com.tomato.dispatch.eval.dto;

import com.tomato.dispatch.auth.Role;
import java.util.List;
import java.util.UUID;

public record EvalActorsResponse(
        List<CreatedActor> riders,
        List<CreatedActor> restaurants,
        List<CreatedActor> customers
) {
    public record CreatedActor(
            UUID id,
            String email,
            String name,
            Role role,
            String token,
            Double lat,
            Double lng
    ) {}
}