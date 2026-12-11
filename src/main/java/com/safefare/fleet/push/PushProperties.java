package com.safefare.fleet.push;

import com.safefare.fleet.reference.Severity;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Push notifications through Firebase Cloud Messaging ({@code fleet.push.*}).
 *
 * @param enabled          send pushes at all
 * @param credentialsPath  Firebase service-account JSON; empty means GOOGLE_APPLICATION_CREDENTIALS, if set
 * @param ttl              how long FCM / APNs keep an undelivered push
 * @param alertMinSeverity alerts less severe than this (CRITICAL, MODERATE, GENERAL, NOTICE) are not pushed
 * @param threads          background send threads
 * @param queueCapacity    pending sends; further pushes are dropped while the queue is full
 */
@ConfigurationProperties(prefix = "fleet.push")
public record PushProperties(boolean enabled, String credentialsPath, Duration ttl, String alertMinSeverity,
                             Integer threads, Integer queueCapacity) {

    public PushProperties {
        ttl = ttl == null || ttl.isNegative() ? Duration.ofHours(1) : ttl;
        alertMinSeverity = alertMinSeverity == null || alertMinSeverity.isBlank()
                ? Severity.NOTICE : alertMinSeverity.trim().toUpperCase();
        threads = threads == null || threads < 1 ? 2 : threads;
        queueCapacity = queueCapacity == null || queueCapacity < 1 ? 2000 : queueCapacity;
    }

    /** The least severe level that is pushed, on the 1 (severe) .. 4 (notice) scale. */
    public int alertMaxSeverityLevel() {
        return switch (alertMinSeverity) {
            case Severity.CRITICAL -> 1;
            case Severity.MODERATE -> 2;
            case Severity.GENERAL -> 3;
            default -> 4;
        };
    }
}
