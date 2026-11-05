package com.safefare.fleet.common.api;

import org.springframework.data.domain.Page;

import java.util.List;

/**
 * Response envelope shared by every endpoint. Mirrors the vendor convention
 * {code, msg, data, total, extend}; {@code code} always equals the HTTP status.
 * For vendor-backed reads, {@code extend} carries a {@link DataSourceInfo}.
 */
public record ApiResponse<T>(int code, String msg, T data, Long total, Object extend) {

    public static final String SUCCESS = "Success";

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(200, SUCCESS, data, null, null);
    }

    public static <T> ApiResponse<T> ok(T data, Long total, Object extend) {
        return new ApiResponse<>(200, SUCCESS, data, total, extend);
    }

    public static <T> ApiResponse<T> created(T data) {
        return new ApiResponse<>(201, SUCCESS, data, null, null);
    }

    public static <T> ApiResponse<T> accepted(T data, Object extend) {
        return new ApiResponse<>(202, "Accepted", data, null, extend);
    }

    public static <T> ApiResponse<List<T>> list(List<T> data) {
        return new ApiResponse<>(200, SUCCESS, data, (long) data.size(), null);
    }

    public static <T> ApiResponse<List<T>> page(Page<T> page) {
        return new ApiResponse<>(200, SUCCESS, page.getContent(), page.getTotalElements(), null);
    }

    /** {@code msg} is the data-source message (e.g. "No data from vendor") when there is one. */
    public static <T> ApiResponse<T> sourced(Sourced<T> sourced) {
        return new ApiResponse<>(200, message(sourced.info()), sourced.data(), sourced.total(), sourced.info());
    }

    public static <T> ApiResponse<List<T>> sourcedPage(Sourced<Page<T>> sourced) {
        Page<T> page = sourced.data();
        return new ApiResponse<>(200, message(sourced.info()), page.getContent(), page.getTotalElements(), sourced.info());
    }

    private static String message(DataSourceInfo info) {
        return info == null || info.message() == null ? SUCCESS : info.message();
    }

    public static ApiResponse<Void> error(int status, String msg, ErrorDetails details) {
        return new ApiResponse<>(status, msg, null, null, details);
    }
}