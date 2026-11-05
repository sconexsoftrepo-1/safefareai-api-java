package com.safefare.fleet.common.api;

import java.util.List;

/** Carried in {@code extend} of an error response. */
public record ErrorDetails(String errorCode, List<FieldErrorDto> fieldErrors, String requestId) {

    public record FieldErrorDto(String field, String message) {
    }
}
