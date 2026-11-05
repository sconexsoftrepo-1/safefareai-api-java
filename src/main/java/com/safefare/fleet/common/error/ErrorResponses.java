package com.safefare.fleet.common.error;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.ErrorDetails;
import com.safefare.fleet.common.web.RequestCorrelationFilter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class ErrorResponses {

    private ErrorResponses() {
    }

    public static ApiResponse<Void> body(ErrorCode code, String message, List<ErrorDetails.FieldErrorDto> fieldErrors) {
        ErrorDetails details = new ErrorDetails(code.name(), fieldErrors, RequestCorrelationFilter.currentRequestId());
        return ApiResponse.error(code.status().value(), message, details);
    }

    public static ResponseEntity<ApiResponse<Void>> entity(ErrorCode code, String message) {
        return entity(code, message, List.of());
    }

    public static ResponseEntity<ApiResponse<Void>> entity(ErrorCode code, String message,
                                                           List<ErrorDetails.FieldErrorDto> fieldErrors) {
        return ResponseEntity.status(code.status()).body(body(code, message, fieldErrors));
    }

    /** Used by security handlers that run outside Spring MVC. */
    public static void write(ObjectMapper mapper, HttpServletResponse response, ErrorCode code, String message)
            throws IOException {
        response.setStatus(code.status().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        mapper.writeValue(response.getOutputStream(), body(code, message, List.of()));
    }
}
