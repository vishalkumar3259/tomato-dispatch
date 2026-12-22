package com.tomato.dispatch.common;

import java.util.List;

public record ApiError(ErrorBody error) {
    public record ErrorBody(String code, String message, List<String> details) {}

    public static ApiError of(String code, String message) {
        return new ApiError(new ErrorBody(code, message, List.of()));
    }

    public static ApiError of(String code, String message, List<String> details) {
        return new ApiError(new ErrorBody(code, message, details));
    }
}
