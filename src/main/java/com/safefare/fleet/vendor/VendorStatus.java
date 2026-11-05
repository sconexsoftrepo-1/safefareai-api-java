package com.safefare.fleet.vendor;

import com.safefare.fleet.common.api.DataSourceInfo.FallbackReason;

/**
 * Outcome of one vendor call. HTTP success and application success are distinguished: the vendor
 * envelope {@code code} (API_EN.pdf "Response code") decides the latter.
 */
public enum VendorStatus {
    /** HTTP 2xx and {@code code = 200}. */
    SUCCESS(false, null),
    /** No active vendor account or secret for the tenant. Nothing was sent. */
    NOT_CONFIGURED(true, FallbackReason.VENDOR_NOT_CONFIGURED),
    /** The local record has no vendor id, so there is nothing to ask the vendor. Nothing was sent. */
    NOT_LINKED(true, FallbackReason.NOT_LINKED_TO_VENDOR),
    /** Connection could not be established (or failed mid-exchange, see {@link VendorResult#maybeSent()}). */
    NETWORK_ERROR(true, FallbackReason.VENDOR_UNREACHABLE),
    /** No response within the read timeout; the request may have been processed. */
    TIMEOUT(true, FallbackReason.VENDOR_TIMEOUT),
    /** HTTP 5xx. */
    HTTP_SERVER_ERROR(true, FallbackReason.VENDOR_ERROR),
    /** HTTP 4xx: request semantics are preserved; never falls back. */
    HTTP_CLIENT_ERROR(false, null),
    /** Response body is not the documented JSON envelope. */
    INVALID_RESPONSE(true, FallbackReason.VENDOR_INVALID_RESPONSE),
    /** code 500 "Server request failed". */
    VENDOR_FAILURE(true, FallbackReason.VENDOR_ERROR),
    /** code 503 "Request too frequently". */
    RATE_LIMITED(true, FallbackReason.VENDOR_RATE_LIMITED),
    /** code 505 "Response timeout". */
    VENDOR_TIMEOUT(true, FallbackReason.VENDOR_TIMEOUT),
    /** code 400 "Request parameter error". */
    BAD_REQUEST(false, null),
    /** code 504 "Missing or invalid secret key". */
    AUTH_FAILED(false, null),
    /** code 401 "No permissions". */
    PERMISSION_DENIED(false, null),
    /** Any other, undocumented code. */
    UNKNOWN_CODE(false, null);

    private final boolean fallbackAllowed;
    private final FallbackReason fallbackReason;

    VendorStatus(boolean fallbackAllowed, FallbackReason fallbackReason) {
        this.fallbackAllowed = fallbackAllowed;
        this.fallbackReason = fallbackReason;
    }

    /** Transient failures only: local data may be served for reads. */
    public boolean fallbackAllowed() {
        return fallbackAllowed;
    }

    public FallbackReason fallbackReason() {
        return fallbackReason;
    }
}
