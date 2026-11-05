package com.safefare.fleet.sensor;

import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.sensor.BmsDtos.BmsRowDto;
import com.safefare.fleet.sensor.BmsDtos.BmsSideDto;
import com.safefare.fleet.sensor.BmsDtos.ComparisonSummaryDto;
import com.safefare.fleet.sensor.BmsDtos.DeviceBmsDto;
import com.safefare.fleet.sensor.BmsDtos.DifferenceDto;
import com.safefare.fleet.sensor.BmsDtos.SensorSideDto;
import com.safefare.fleet.sensor.BmsDtos.StopComparisonDto;
import com.safefare.fleet.sensor.BmsDtos.StopComparisonReportDto;
import com.safefare.fleet.sensor.PassengerCountService.Ledger;
import com.safefare.fleet.sensor.PassengerDtos.PassengerSummaryDto;
import com.safefare.fleet.sensor.PassengerLedger.Bms;
import com.safefare.fleet.sensor.PassengerLedger.Row;
import com.safefare.fleet.sensor.SensorRepository.DeviceRef;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Actual passenger counts (dbo.BMS, returned unchanged) and the stop-wise reconciliation of BMS and IR sensor counts.
 * A BMS row belongs to the stop visit it references (BMS.stop_id = stops.stop_id) for the same bus and tenant.
 * The counts themselves come from {@link PassengerLedger}: two independent chains, never mixed.
 */
@Service
public class BmsService {

    private static final Duration DEFAULT_RANGE = Duration.ofDays(1);
    private static final Duration MAX_RANGE = Duration.ofDays(31);
    private static final int MAX_ROWS = 1000;

    private final BmsRepository bms;
    private final SensorRepository sensors;
    private final PassengerCountService passengers;

    public BmsService(BmsRepository bms, SensorRepository sensors, PassengerCountService passengers) {
        this.bms = bms;
        this.sensors = sensors;
        this.passengers = passengers;
    }

    /** BMS rows of one bus, in visit order, exactly as stored. */
    @Transactional(readOnly = true)
    public DeviceBmsDto rows(long tenantId, long deviceId, Instant fromUtc, Instant toUtc) {
        DeviceRef device = device(tenantId, deviceId);
        TimeRanges.Range range = TimeRanges.of(fromUtc, toUtc, DEFAULT_RANGE, MAX_RANGE);
        long total = bms.countRows(tenantId, deviceId, range.from(), range.to());
        List<BmsRowDto> rows = bms.rows(tenantId, deviceId, range.from(), range.to(), MAX_ROWS);
        return new DeviceBmsDto(device.id(), device.name(), device.terminalNo(), range.from(), range.to(), (int) total,
                total > rows.size(), rows);
    }

    /** Stop visits of one bus with the BMS and sensor counts side by side, capacity checks and accuracy figures. */
    @Transactional(readOnly = true)
    public StopComparisonReportDto comparison(long tenantId, long deviceId, Instant fromUtc, Instant toUtc) {
        DeviceRef device = device(tenantId, deviceId);
        TimeRanges.Range range = TimeRanges.of(fromUtc, toUtc, DEFAULT_RANGE, MAX_RANGE);
        Ledger ledger = passengers.ledger(device, range.from(), range.to(), MAX_ROWS);

        List<StopComparisonDto> stops = new ArrayList<>(ledger.rows().size());
        int withBms = 0;
        int compared = 0;
        int exact = 0;
        int overCapacity = 0;
        int missingBms = 0;
        int missingSensor = 0;
        long absErrorSum = 0;
        Integer maxError = null;
        long bmsBoarded = 0;
        long bmsAlighted = 0;
        Long sensorBoarded = null;
        Long sensorAlighted = null;
        for (Row r : ledger.rows()) {
            Bms b = r.visit().bms();
            SensorSideDto sensor = new SensorSideDto(r.visit().countOfPeople(), r.sensorBoarded(), r.sensorAlighted(),
                    r.visit().ir().readings(), r.sensorCount());
            BmsSideDto side = b == null ? null : new BmsSideDto(b.bmsId(), b.stopSequence(), b.boarded(), b.alighted(),
                    b.reportedCount(), b.recordedAt(), b.rows(), r.actualCount());
            DifferenceDto diff = b == null ? null : new DifferenceDto(r.difference(),
                    minus(r.sensorBoarded(), b.boarded()), minus(r.sensorAlighted(), b.alighted()));
            String status = r.status().name();
            stops.add(new StopComparisonDto(r.visit().stopId(), r.visit().stopName(), r.visit().lat(), r.visit().lon(),
                    r.visit().stopVisitTime(), r.tripStartStopId(), sensor, side, diff, status, status,
                    ledger.capacity(r), r.notes()));

            if (r.actualCount() == null) {
                missingBms++;
            }
            if (r.sensorCount() == null) {
                missingSensor++;
            }
            if (r.actualOverCapacity() || r.sensorOverCapacity()) {
                overCapacity++;
            }
            if (b != null) {
                withBms++;
                bmsBoarded += b.boarded();
                bmsAlighted += b.alighted();
                if (r.sensorBoarded() != null) {
                    sensorBoarded = (sensorBoarded == null ? 0 : sensorBoarded) + r.sensorBoarded();
                }
                if (r.sensorAlighted() != null) {
                    sensorAlighted = (sensorAlighted == null ? 0 : sensorAlighted) + r.sensorAlighted();
                }
            }
            if (r.compared()) {
                compared++;
                int err = Math.abs(r.difference());
                absErrorSum += err;
                maxError = maxError == null ? err : Math.max(maxError, err);
                if (err == 0) {
                    exact++;
                }
            }
        }
        ComparisonSummaryDto summary = new ComparisonSummaryDto(stops.size(), withBms, compared, exact, compared - exact,
                overCapacity, missingBms, missingSensor,
                compared == 0 ? null : round(exact * 100.0 / compared),
                compared == 0 ? null : round((double) absErrorSum / compared), maxError,
                bmsBoarded, sensorBoarded, bmsAlighted, sensorAlighted);
        return new StopComparisonReportDto(device.id(), device.name(), device.terminalNo(), range.from(), range.to(),
                ledger.busCapacity(), ledger.capacitySource(), summary, ledger.truncated(), stops);
    }

    /** Passenger analytics of one bus over a window (fleet owner dashboard). */
    @Transactional(readOnly = true)
    public PassengerSummaryDto summary(long tenantId, long deviceId, Instant fromUtc, Instant toUtc) {
        DeviceRef device = device(tenantId, deviceId);
        TimeRanges.Range range = TimeRanges.of(fromUtc, toUtc, DEFAULT_RANGE, MAX_RANGE);
        return passengers.summary(device, range.from(), range.to(), MAX_ROWS);
    }

    private DeviceRef device(long tenantId, long deviceId) {
        return sensors.device(tenantId, deviceId).orElseThrow(() -> ApiException.notFound("Device"));
    }

    private static Integer minus(Integer sensor, Integer actual) {
        return sensor == null || actual == null ? null : sensor - actual;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
