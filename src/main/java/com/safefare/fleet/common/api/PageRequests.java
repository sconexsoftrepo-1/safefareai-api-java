package com.safefare.fleet.common.api;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.List;
import java.util.Map;

/** Paging follows the vendor convention: pageNumber starts at 1. */
public final class PageRequests {

    public static final String DEFAULT_PAGE_NUMBER = "1";
    public static final String DEFAULT_PAGE_SIZE = "20";
    public static final int MAX_PAGE_SIZE = 100;

    private PageRequests() {
    }

    public static Pageable of(int pageNumber, int pageSize, Sort sort) {
        return PageRequest.of(pageNumber - 1, pageSize, sort);
    }

    /**
     * Parses {@code field,asc|desc} against an allow-list mapping API field names to entity properties.
     * A null or blank value returns {@code fallback}.
     */
    public static Sort sort(String value, Map<String, String> allowed, Sort fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String[] parts = value.split(",", 2);
        String property = allowed.get(parts[0].trim());
        if (property == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "Unsupported sort field");
        }
        String direction = parts.length > 1 ? parts[1].trim().toLowerCase() : "asc";
        return switch (direction) {
            case "asc" -> Sort.by(Sort.Direction.ASC, property);
            case "desc" -> Sort.by(Sort.Direction.DESC, property);
            default -> throw new ApiException(ErrorCode.INVALID_VALUE, "Sort direction must be asc or desc");
        };
    }

    /** A page of rows fetched with OFFSET/FETCH plus a separate total count. */
    public static <T> Page<T> page(List<T> content, int pageNumber, int pageSize, long total) {
        return new PageImpl<>(content, PageRequest.of(pageNumber - 1, pageSize), total);
    }

    /** Row offset of a 1-based page, for SQL {@code OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY}. */
    public static long offset(int pageNumber, int pageSize) {
        return (long) (pageNumber - 1) * pageSize;
    }

    /** Pages an in-memory list (used for unpaged vendor lists). */
    public static <T> Page<T> slice(List<T> items, int pageNumber, int pageSize) {
        Pageable pageable = PageRequest.of(pageNumber - 1, pageSize);
        int from = (int) Math.min(pageable.getOffset(), items.size());
        int to = Math.min(from + pageSize, items.size());
        return new PageImpl<>(items.subList(from, to), pageable, items.size());
    }
}
