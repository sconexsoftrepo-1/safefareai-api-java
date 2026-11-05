package com.safefare.fleet.common.api;

/** Data plus its provenance; {@code total} is set for paged or list results. */
public record Sourced<T>(T data, Long total, DataSourceInfo info) {

    public static <T> Sourced<T> of(T data, DataSourceInfo info) {
        return new Sourced<>(data, null, info);
    }
}
