package com.safefare.fleet.sensor;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.sensor.AlcoholDtos.AlcoholDetectionDto;
import com.safefare.fleet.sensor.AlcoholDtos.DetectionStatus;
import com.safefare.fleet.sensor.AlcoholReadingRepository.AlcoholReading;
import com.safefare.fleet.sensor.SensorRepository.DeviceRef;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/**
 * Alcohol detection of one bus from its stored Alcohol Sensor readings (dbo.sensor, sensor_sub_id 5). Read-only:
 * readings are interpreted on read and never changed.
 */
@Service
public class AlcoholDetectionService {

    private final SensorRepository sensors;
    private final AlcoholReadingRepository readings;

    public AlcoholDetectionService(SensorRepository sensors, AlcoholReadingRepository readings) {
        this.sensors = sensors;
        this.readings = readings;
    }

    /**
     * The latest active reading, optionally limited to [fromUtc, toUtc). Without bounds: the latest reading ever.
     * A device of another tenant (or a deleted one) is reported as not found.
     */
    @Transactional(readOnly = true)
    public AlcoholDetectionDto latest(long tenantId, long deviceId, Instant fromUtc, Instant toUtc) {
        Instant from = Times.millis(fromUtc);
        Instant to = Times.millis(toUtc);
        if (from != null && to != null && !from.isBefore(to)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "fromUtc must be before toUtc");
        }
        DeviceRef device = sensors.device(tenantId, deviceId).orElseThrow(() -> ApiException.notFound("Device"));
        Optional<AlcoholReading> reading = readings.latest(device.tenantId(), device.id(), from, to);
        if (reading.isEmpty()) {
            return new AlcoholDetectionDto(device.id(), null, null, null, DetectionStatus.NO_READING.alcoholDetected(),
                    DetectionStatus.NO_READING, null);
        }
        AlcoholReading r = reading.get();
        DetectionStatus status = DetectionStatus.of(r.sensorData());
        return new AlcoholDetectionDto(device.id(), r.sensorId(), r.sensorName(), r.sensorData(),
                status.alcoholDetected(), status, r.timestamp());
    }
}
