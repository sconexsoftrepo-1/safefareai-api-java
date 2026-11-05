package com.safefare.fleet.sensor;

import com.safefare.fleet.sensor.AlcoholDtos.DetectionStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Exact-value interpretation of alcohol sensor_data (no database). */
class AlcoholDetectionStatusTest {

    @ParameterizedTest
    @ValueSource(strings = {"1", " 1 ", "\t1\n"})
    void oneIsDetected(String value) {
        assertThat(DetectionStatus.of(value)).isEqualTo(DetectionStatus.DETECTED);
        assertThat(DetectionStatus.of(value).alcoholDetected()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", " 0 "})
    void zeroIsNotDetected(String value) {
        assertThat(DetectionStatus.of(value)).isEqualTo(DetectionStatus.NOT_DETECTED);
        assertThat(DetectionStatus.of(value).alcoholDetected()).isFalse();
    }

    /** No numeric parsing and no range comparison: only the exact strings "0" and "1" are valid. */
    @ParameterizedTest
    @ValueSource(strings = {"2", "-1", "", "   ", "01", "1.0", "0.0", "+1", "-0", "true", "DETECTED", "1 1", "１"})
    void anythingElseIsInvalid(String value) {
        assertThat(DetectionStatus.of(value)).isEqualTo(DetectionStatus.INVALID_READING);
        assertThat(DetectionStatus.of(value).alcoholDetected()).isNull();
    }

    @Test
    void missingValueIsInvalidAndNoReadingIsUnknown() {
        assertThat(DetectionStatus.of(null)).isEqualTo(DetectionStatus.INVALID_READING);
        assertThat(DetectionStatus.NO_READING.alcoholDetected()).isNull();
    }
}
