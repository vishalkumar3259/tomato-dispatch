package com.tomato.dispatch.eval.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record EvalActorsRequest(
        @Min(0) int riders,
        @Min(0) int restaurants,
        @Min(0) int customers,
        @NotNull @Valid NearPoint near
) {
    public record NearPoint(
            double lat,
            double lng
    ) {}
}