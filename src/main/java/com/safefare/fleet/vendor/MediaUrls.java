package com.safefare.fleet.vendor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * Turns the attachment paths the vendor sends (e.g. /workoss/adas/.../a.jpg) into links a browser can open. Applied
 * when building responses only: dbo.alarm_media keeps the vendor's value, because that value is also what stops the
 * same attachment being stored twice.
 */
@Component
public class MediaUrls {

    private static final Pattern ABSOLUTE = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://.*");

    private final String baseUrl;

    public MediaUrls(@Value("${fleet.vendor.media-base-url}") String baseUrl) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
    }

    /** The full link; a value that already has a scheme is returned unchanged, a blank one as null. */
    public String resolve(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String value = url.trim();
        if (baseUrl.isEmpty() || ABSOLUTE.matcher(value).matches()) {
            return value;
        }
        return baseUrl + (value.startsWith("/") ? value : "/" + value);
    }
}
