package com.safefare.fleet.sensor;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Sensor-change alerts ({@code fleet.sensor-alerts.*}): when a new reading of a bus sensor differs from that
 * sensor's previous reading, users of the bus's tenant with one of {@code roles} get an in-app notification
 * (type SENSOR) with the previous and the new value.
 *
 * @param enabled     send the alerts at all
 * @param roles       role codes that receive them (exact codes, e.g. "ADMIN", "FLEET OWNER")
 * @param sensorTypes sensor types (sensor_sub_id) that raise alerts
 */
@ConfigurationProperties(prefix = "fleet.sensor-alerts")
public record SensorAlertProperties(boolean enabled, List<String> roles, List<Integer> sensorTypes) {

    public SensorAlertProperties {
        roles = roles == null ? List.of() : List.copyOf(roles);
        sensorTypes = sensorTypes == null ? List.of() : List.copyOf(sensorTypes);
    }
}
