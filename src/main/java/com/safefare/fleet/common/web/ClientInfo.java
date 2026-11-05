package com.safefare.fleet.common.web;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Client details stored with refresh tokens and audit rows. Uses the socket address; proxies are not
 * trusted. The IP is kept as text to match the {@code varchar(45)} columns.
 */
public record ClientInfo(String ipAddress, String userAgent) {

    private static final int MAX_IP = 45;
    private static final int MAX_USER_AGENT = 300;

    public static ClientInfo from(HttpServletRequest request) {
        return new ClientInfo(truncate(request.getRemoteAddr(), MAX_IP), truncate(request.getHeader("User-Agent"), MAX_USER_AGENT));
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
