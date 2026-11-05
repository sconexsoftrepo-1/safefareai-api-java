package com.safefare.fleet.vendor;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;

/** Maps non-successful vendor outcomes to client-facing errors. Vendor messages are never exposed. */
public final class VendorErrors {

    private VendorErrors() {
    }

    /** For reads whose failure does not allow a local fallback. */
    public static ApiException forRead(VendorResult<?> r) {
        return switch (r.status()) {
            case BAD_REQUEST -> new ApiException(ErrorCode.VENDOR_REQUEST_REJECTED);
            case PERMISSION_DENIED -> new ApiException(ErrorCode.VENDOR_PERMISSION_DENIED);
            case AUTH_FAILED -> new ApiException(ErrorCode.VENDOR_AUTH_FAILED);
            case HTTP_CLIENT_ERROR -> httpClientError(r.httpStatus());
            case UNKNOWN_CODE, INVALID_RESPONSE -> new ApiException(ErrorCode.VENDOR_RESPONSE_INVALID);
            default -> new ApiException(ErrorCode.DATA_UNAVAILABLE);
        };
    }

    /**
     * For writes. Distinguishes "certainly not applied" (VENDOR_UNAVAILABLE / NOT_CONFIGURED / rejected)
     * from "may have been applied" (VENDOR_OUTCOME_UNKNOWN), so the client never blindly retries.
     */
    public static ApiException forWrite(VendorResult<?> r) {
        return switch (r.status()) {
            case NOT_CONFIGURED -> new ApiException(ErrorCode.VENDOR_NOT_CONFIGURED);
            case NOT_LINKED -> new ApiException(ErrorCode.OPERATION_NOT_ALLOWED,
                    "This record is not linked to the vendor; no change was made");
            case NETWORK_ERROR -> r.maybeSent()
                    ? new ApiException(ErrorCode.VENDOR_OUTCOME_UNKNOWN)
                    : new ApiException(ErrorCode.VENDOR_UNAVAILABLE);
            case TIMEOUT, VENDOR_TIMEOUT, HTTP_SERVER_ERROR, INVALID_RESPONSE, UNKNOWN_CODE ->
                    new ApiException(ErrorCode.VENDOR_OUTCOME_UNKNOWN);
            case RATE_LIMITED, VENDOR_FAILURE -> new ApiException(ErrorCode.VENDOR_UNAVAILABLE);
            case BAD_REQUEST -> new ApiException(ErrorCode.VENDOR_REQUEST_REJECTED);
            case PERMISSION_DENIED -> new ApiException(ErrorCode.VENDOR_PERMISSION_DENIED);
            case AUTH_FAILED -> new ApiException(ErrorCode.VENDOR_AUTH_FAILED);
            case HTTP_CLIENT_ERROR -> httpClientError(r.httpStatus());
            case SUCCESS -> throw new IllegalArgumentException("Not a failure");
        };
    }

    private static ApiException httpClientError(Integer status) {
        if (status != null && (status == 401 || status == 403)) {
            return new ApiException(ErrorCode.VENDOR_AUTH_FAILED);
        }
        if (status != null && status == 404) {
            return new ApiException(ErrorCode.NOT_FOUND, "The vendor reported that the resource does not exist");
        }
        return new ApiException(ErrorCode.VENDOR_REQUEST_REJECTED);
    }
}
