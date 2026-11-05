package com.safefare.fleet.common.api;

import java.time.Instant;

/**
 * Tells the client where vendor-backed data came from. Returned in {@code extend}.
 *
 * @param source         VENDOR (fresh vendor data) or LOCAL (previously synchronized data)
 * @param stale          true when the data is not confirmed fresh by the vendor
 * @param fallbackReason why local data was served (or VENDOR_EMPTY when the vendor answered with no data)
 * @param syncedAt       when the returned local data was last synchronized, if known
 * @param persisted      for VENDOR: whether the data was stored locally
 * @param message        text for the user when the vendor gave no data or was not used; null otherwise.
 *                       Also returned as the envelope {@code msg}.
 */
public record DataSourceInfo(Source source, boolean stale, FallbackReason fallbackReason, Instant syncedAt,
                             Boolean persisted, String message) {

    public static final String NO_VENDOR_DATA = "No data from vendor";

    public enum Source { VENDOR, LOCAL }

    public enum FallbackReason {
        VENDOR_EMPTY, VENDOR_NOT_CONFIGURED, VENDOR_UNREACHABLE, VENDOR_TIMEOUT,
        VENDOR_RATE_LIMITED, VENDOR_ERROR, VENDOR_INVALID_RESPONSE,
        /** The record exists only locally (no vendor id yet), so the vendor cannot be asked. */
        NOT_LINKED_TO_VENDOR
    }

    public static DataSourceInfo vendor(boolean persisted) {
        return new DataSourceInfo(Source.VENDOR, false, null, null, persisted, null);
    }

    /** The vendor answered successfully but returned no data, and nothing is stored locally either. */
    public static DataSourceInfo vendorEmpty() {
        return new DataSourceInfo(Source.VENDOR, false, FallbackReason.VENDOR_EMPTY, null, false, NO_VENDOR_DATA);
    }

    public static DataSourceInfo local(FallbackReason reason, Instant syncedAt) {
        return new DataSourceInfo(Source.LOCAL, true, reason, syncedAt, null, message(reason));
    }

    private static String message(FallbackReason reason) {
        if (reason == null) {
            return null;
        }
        return switch (reason) {
            case VENDOR_EMPTY -> NO_VENDOR_DATA + "; showing previously stored data";
            case NOT_LINKED_TO_VENDOR -> "Not linked to the vendor; showing locally stored data";
            default -> "Vendor unavailable; showing previously stored data";
        };
    }
}
