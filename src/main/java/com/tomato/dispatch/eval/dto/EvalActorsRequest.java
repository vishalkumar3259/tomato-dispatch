package com.tomato.dispatch.eval.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record EvalActorsRequest(
        @Min(0) int riders,
        @Min(0) int restaurants,
        @Min(0) int customers,
        @NotNull @Valid NearPoint near,
        @JsonProperty("rider_capacity")
        @JsonAlias({"rider_capacity", "riderCapacity"})
        @Min(1) Integer riderCapacity
) {
    public record NearPoint(
            double lat,
            double lng
    ) {}
}
