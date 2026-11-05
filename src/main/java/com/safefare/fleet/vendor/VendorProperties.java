package com.safefare.fleet.vendor;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** GPSTrackTech integration settings (API_EN.pdf "Request Common Parameters"). */
@ConfigurationProperties(prefix = "fleet.vendor")
public record VendorProperties(boolean enabled, String apiVersion, String language, Duration connectTimeout,
                               Duration readTimeout, String timeZone, int realtimeBatchSize,
                               Duration maxTrackRange, int maxQueryDevices) {
}
