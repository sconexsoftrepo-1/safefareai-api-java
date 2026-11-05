package com.safefare.fleet.common.error;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Request validation failed"),
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Malformed request"),
    INVALID_VALUE(HttpStatus.BAD_REQUEST, "Invalid value"),
    INVALID_REFERENCE(HttpStatus.BAD_REQUEST, "Referenced record does not exist"),
    CONTACT_REQUIRED(HttpStatus.BAD_REQUEST, "Email or phone is required"),
    PASSWORD_POLICY(HttpStatus.BAD_REQUEST, "Password does not meet the password policy"),
    CURRENT_PASSWORD_INCORRECT(HttpStatus.BAD_REQUEST, "Current password is incorrect"),
    INVALID_PARENT(HttpStatus.BAD_REQUEST, "Invalid parent"),
    VENDOR_REQUEST_REJECTED(HttpStatus.BAD_REQUEST, "The vendor rejected the request parameters"),
    TENANT_REQUIRED(HttpStatus.BAD_REQUEST, "Select a tenant (X-Tenant-Id header) for this operation"),
    INVALID_TENANT(HttpStatus.BAD_REQUEST, "The selected tenant does not exist or is not active"),

    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "Authentication required"),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Invalid credentials"),
    INVALID_TOKEN(HttpStatus.UNAUTHORIZED, "Invalid or expired token"),

    FORBIDDEN(HttpStatus.FORBIDDEN, "Access denied"),
    TENANT_ACCESS_DENIED(HttpStatus.FORBIDDEN, "You cannot access another tenant's data"),
    VENDOR_PERMISSION_DENIED(HttpStatus.FORBIDDEN, "The vendor denied access to this resource"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed"),

    DUPLICATE(HttpStatus.CONFLICT, "Duplicate record"),
    EMAIL_TAKEN(HttpStatus.CONFLICT, "Email is already in use"),
    PHONE_TAKEN(HttpStatus.CONFLICT, "Phone is already in use"),
    TENANT_CODE_TAKEN(HttpStatus.CONFLICT, "Tenant code is already in use"),
    ROLE_CODE_TAKEN(HttpStatus.CONFLICT, "Role code is already in use"),
    MENU_KEY_TAKEN(HttpStatus.CONFLICT, "Menu key is already in use"),
    IC_CARD_TAKEN(HttpStatus.CONFLICT, "IC card number is already in use"),
    TERMINAL_NO_TAKEN(HttpStatus.CONFLICT, "Device ID (terminal number) is already in use"),
    ROLE_IN_USE(HttpStatus.CONFLICT, "Role is assigned to users"),
    PROTECTED_ROLE(HttpStatus.CONFLICT, "This role cannot be changed or deleted"),
    PLATFORM_PERMISSION(HttpStatus.CONFLICT, "Platform permissions cannot be assigned to tenant roles"),
    PERMISSION_CODE_TAKEN(HttpStatus.CONFLICT, "Permission code is already in use"),
    USER_HAS_SUBUSERS(HttpStatus.CONFLICT, "User has active sub-users"),
    MENU_HAS_CHILDREN(HttpStatus.CONFLICT, "Menu item has child items"),
    GROUP_HAS_DEVICES(HttpStatus.CONFLICT, "Group contains devices; deleting it also deletes them at the vendor"),
    CHARGEABLE_CHANGE(HttpStatus.CONFLICT, "Changing the device type may deduct vendor coins; confirmation required"),
    RESOURCE_IN_USE(HttpStatus.CONFLICT, "Record is referenced by other data"),
    OPERATION_NOT_ALLOWED(HttpStatus.CONFLICT, "Operation not allowed"),
    CONFIRMATION_REQUIRED(HttpStatus.CONFLICT,
            "This operation is irreversible, affects a vehicle or costs vendor coins; repeat it with confirm=true"),

    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected server error"),
    VENDOR_AUTH_FAILED(HttpStatus.BAD_GATEWAY, "The vendor rejected the platform credentials"),
    VENDOR_RESPONSE_INVALID(HttpStatus.BAD_GATEWAY, "The vendor returned an unexpected response"),
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Service temporarily unavailable"),
    VENDOR_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "The vendor is unavailable; no change was made"),
    VENDOR_NOT_CONFIGURED(HttpStatus.SERVICE_UNAVAILABLE, "Vendor access is not configured for this tenant; no change was made"),
    DATA_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "The vendor is unavailable and no locally stored data exists"),
    VENDOR_OUTCOME_UNKNOWN(HttpStatus.GATEWAY_TIMEOUT,
            "The vendor did not confirm the outcome; check the current state before retrying");

    private final HttpStatus status;
    private final String defaultMessage;

    ErrorCode(HttpStatus status, String defaultMessage) {
        this.status = status;
        this.defaultMessage = defaultMessage;
    }

    public HttpStatus status() {
        return status;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
