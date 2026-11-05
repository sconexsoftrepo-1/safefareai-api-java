package com.safefare.fleet.alarm;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * In-app notifications for new vendor alarms ({@code fleet.alarm-alerts.*}).
 *
 * @param enabled send the notifications at all
 * @param roles   role codes of the alarm's tenant that receive them (exact codes, e.g. "ADMIN", "FLEET OWNER")
 * @param maxAge  alarms older than this are stored without a notification, so opening a historical date range or
 *                restarting after an outage does not flood the inbox with old alarms
 */
@ConfigurationProperties(prefix = "fleet.alarm-alerts")
public record AlarmAlertProperties(boolean enabled, List<String> roles, Duration maxAge) {

    public AlarmAlertProperties {
        roles = roles == null ? List.of() : List.copyOf(roles);
    }
}
