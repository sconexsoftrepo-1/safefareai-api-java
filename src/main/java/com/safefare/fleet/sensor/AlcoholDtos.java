package com.safefare.fleet.sensor;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;

/** Response body of the alcohol detection API. All times are ISO-8601 UTC. */
public final class AlcoholDtos {

    private AlcoholDtos() {
    }

    /**
     * How a stored alcohol reading is read. Only the exact values "1" and "0" (surrounding whitespace ignored) are
     * valid; anything else is INVALID_READING, and no active reading at all is NO_READING. Neither is ever
     * NOT_DETECTED.
     */
    public enum DetectionStatus {
        DETECTED(Boolean.TRUE),
        NOT_DETECTED(Boolean.FALSE),
        INVALID_READING(null),
        NO_READING(null);

        private final Boolean alcoholDetected;

        DetectionStatus(Boolean alcoholDetected) {
            this.alcoholDetected = alcoholDetected;
        }

        public Boolean alcoholDetected() {
            return alcoholDetected;
        }

        /** Exact string match on the trimmed value: no numeric parsing, no range comparison. */
        public static DetectionStatus of(String sensorData) {
            if (sensorData == null) {
                return INVALID_READING;
            }
            return switch (sensorData.strip()) {
                case "1" -> DETECTED;
                case "0" -> NOT_DETECTED;
                default -> INVALID_READING;
            };
        }
    }

    @Schema(description = "Alcohol detection result of one bus: the latest active Alcohol Sensor reading (type 5)")
    public record AlcoholDetectionDto(
            @Schema(description = "dbo.devices.id of the bus") long deviceId,
            @Schema(description = "Physical sensor that sent the reading; null when NO_READING", nullable = true)
            String sensorId,
            @Schema(description = "Sensor type name (Alcohol Sensor); null when NO_READING", nullable = true)
            String sensorName,
            @Schema(description = "Value exactly as stored (not trimmed or changed); null when NO_READING", nullable = true)
            String sensorData,
            @Schema(description = "true = DETECTED, false = NOT_DETECTED, null = INVALID_READING or NO_READING",
                    nullable = true)
            Boolean alcoholDetected,
            @Schema(description = "\"1\" DETECTED, \"0\" NOT_DETECTED, any other or empty value INVALID_READING, "
                    + "no active reading NO_READING")
            DetectionStatus detectionStatus,
            @Schema(description = "Reading time (UTC); null when NO_READING", nullable = true)
            Instant timestamp) {
    }
}
