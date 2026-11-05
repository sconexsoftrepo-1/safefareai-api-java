package com.safefare.fleet.vendor;

/**
 * @param data          converted {@code data} of the envelope (only for SUCCESS; may be null)
 * @param total         envelope {@code total} (report-type endpoints)
 * @param httpStatus    HTTP status, null when no response was received
 * @param vendorCode    envelope {@code code}, null when no envelope was parsed
 * @param vendorMessage envelope {@code msg}; for logs only, never returned to clients
 * @param maybeSent     false only when the request certainly did not reach the vendor
 */
public record VendorResult<T>(VendorStatus status, T data, Long total, Integer httpStatus, Integer vendorCode,
                              String vendorMessage, boolean maybeSent) {

    public static <T> VendorResult<T> notConfigured() {
        return new VendorResult<>(VendorStatus.NOT_CONFIGURED, null, null, null, null, null, false);
    }

    public static <T> VendorResult<T> notLinked() {
        return new VendorResult<>(VendorStatus.NOT_LINKED, null, null, null, null, null, false);
    }

    public static <T> VendorResult<T> success(T data, Long total) {
        return new VendorResult<>(VendorStatus.SUCCESS, data, total, 200, 200, "Success", true);
    }

    public static <T> VendorResult<T> failure(VendorStatus status, Integer httpStatus, Integer vendorCode,
                                              String message, boolean maybeSent) {
        return new VendorResult<>(status, null, null, httpStatus, vendorCode, message, maybeSent);
    }

    public boolean isSuccess() {
        return status == VendorStatus.SUCCESS;
    }
}
