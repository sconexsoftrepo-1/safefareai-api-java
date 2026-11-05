package com.safefare.fleet.sensor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.sensor.SensorDtos.DeviceStopsDto;
import com.safefare.fleet.sensor.SensorDtos.IngestResultDto;
import com.safefare.fleet.sensor.SensorDtos.ReadingResultDto;
import com.safefare.fleet.sensor.SensorDtos.RecalculateResultDto;
import com.safefare.fleet.sensor.SensorDtos.SensorReadingDto;
import com.safefare.fleet.sensor.SensorDtos.SensorReadingRequest;
import com.safefare.fleet.sensor.SensorDtos.SensorTypeDto;
import com.safefare.fleet.sensor.SensorDtos.StopVisitDto;
import com.safefare.fleet.sensor.PassengerCountService.Ledger;
import com.safefare.fleet.sensor.PassengerLedger.Row;
import com.safefare.fleet.sensor.SensorRepository.DeviceRef;
import com.safefare.fleet.sensor.SensorRepository.Stored;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Bus sensor readings (dbo.sensor) and stop-wise passenger counts (dbo.stops).
 *
 * <p>Ingestion is all-or-nothing per request: every reading is validated first, then stored. A retried message
 * (same device, sensor and timestamp, same value) is reported as DUPLICATE and changes nothing; the same key with a
 * different value is a conflict (409). After storing IR readings, the stop visits around them are re-evaluated.
 */
@Service
public class SensorService {

    private static final Logger log = LoggerFactory.getLogger(SensorService.class);
    private static final Pattern WHOLE_NUMBER = Pattern.compile("^\\d{1,9}$");
    private static final Duration DEFAULT_RANGE = Duration.ofDays(1);
    private static final Duration MAX_RANGE = Duration.ofDays(31);
    private static final Duration MAX_RECALCULATE_RANGE = Duration.ofDays(7);
    private static final int MAX_VISITS = 1000;

    private final SensorRepository sensors;
    private final StopVisitRepository visits;
    private final StopVisitService stopVisits;
    private final PassengerCountProperties props;
    private final ObjectMapper json;
    private final SensorChangeNotifier changes;
    private final PassengerCountService passengers;

    public SensorService(SensorRepository sensors, StopVisitRepository visits, StopVisitService stopVisits,
                         PassengerCountProperties props, ObjectMapper json, SensorChangeNotifier changes,
                         PassengerCountService passengers) {
        this.sensors = sensors;
        this.visits = visits;
        this.stopVisits = stopVisits;
        this.props = props;
        this.json = json;
        this.changes = changes;
        this.passengers = passengers;
    }

    @Transactional(readOnly = true)
    public List<SensorTypeDto> types() {
        return sensors.types();
    }

    /**
     * Stores readings for buses of {@code tenantId}.
     *
     * @param tenantId the caller's tenant (for the Safe-Fare Admin: the selected tenant)
     */
    @Transactional
    public IngestResultDto ingest(long tenantId, List<SensorReadingRequest> readings) {
        Set<Integer> types = sensors.types().stream().map(SensorTypeDto::sensorSubId).collect(Collectors.toSet());
        Map<Long, DeviceRef> devices = sensors.devices(tenantId,
                readings.stream().map(SensorReadingRequest::deviceId).collect(Collectors.toSet()));
        Instant latestAllowed = Times.now().plus(props.maxClockSkew());

        // 1. Validate everything before writing anything.
        List<Valid> valid = new ArrayList<>(readings.size());
        for (int i = 0; i < readings.size(); i++) {
            valid.add(validate(i, readings.get(i), tenantId, types, devices, latestAllowed));
        }

        // 2. Lock the buses (ascending id, so concurrent batches never deadlock), then store; retries are duplicates.
        valid.stream().map(v -> v.device.id()).distinct().sorted().forEach(visits::lockDevice);
        List<ReadingResultDto> results = new ArrayList<>(valid.size());
        Map<Long, Instant[]> irWindows = new HashMap<>();
        List<SensorChangeNotifier.NewReading> stored = new ArrayList<>();
        int created = 0;
        for (Valid v : valid) {
            boolean inserted = insert(v);
            if (inserted) {
                created++;
                if (v.active) {
                    stored.add(new SensorChangeNotifier.NewReading(v.device, v.sensorId, v.subId, v.data, v.timestamp));
                }
                if (v.subId == SensorRepository.IR_SENSOR && v.active) {
                    irWindows.merge(v.device.id(), new Instant[] {v.timestamp, v.timestamp},
                            (a, b) -> new Instant[] {min(a[0], b[0]), max(a[1], b[1])});
                }
            }
            results.add(new ReadingResultDto(v.sensorId, v.device.id(), v.timestamp, inserted ? "CREATED" : "DUPLICATE"));
        }

        // 3. Attach new IR readings to stop visits (only where GPS shows the bus at a bound stop).
        int updated = 0;
        for (Map.Entry<Long, Instant[]> e : irWindows.entrySet()) {
            updated += stopVisits.process(e.getKey(), e.getValue()[0], e.getValue()[1]);
        }
        // 4. Alert ADMIN / FLEET OWNER users about sensors whose value changed.
        int alerts = changes.notifyChanges(tenantId, stored);
        // 5. Passenger alerts for the visits the new IR readings affect: the visit the reading falls into (up to
        //    `lookback` earlier) and the rest of its trip (the sensor chain carries forward).
        int passengerAlerts = 0;
        Map<Long, DeviceRef> byId = new HashMap<>();
        valid.forEach(v -> byId.put(v.device.id(), v.device));
        for (Map.Entry<Long, Instant[]> e : irWindows.entrySet()) {
            passengerAlerts += passengers.evaluateAlerts(byId.get(e.getKey()), e.getValue()[0].minus(props.lookback()),
                    e.getValue()[1].plus(props.tripLookback()));
        }
        log.info("Sensor readings stored: tenant={} received={} created={} duplicates={} stopVisitsUpdated={} alerts={} "
                        + "passengerAlerts={}", tenantId, readings.size(), created, readings.size() - created, updated,
                alerts, passengerAlerts);
        return new IngestResultDto(readings.size(), created, readings.size() - created, updated, alerts,
                passengerAlerts, results);
    }

    /** Stop visits of one bus, oldest first, with BMS and sensor passenger counts and the latest IR onboard value. */
    @Transactional(readOnly = true)
    public DeviceStopsDto stops(long tenantId, long deviceId, Instant fromUtc, Instant toUtc) {
        DeviceRef device = device(tenantId, deviceId);
        TimeRanges.Range range = TimeRanges.of(fromUtc, toUtc, DEFAULT_RANGE, MAX_RANGE);
        Ledger ledger = passengers.ledger(device, range.from(), range.to(), MAX_VISITS);
        List<StopVisitDto> rows = new ArrayList<>(ledger.rows().size());
        for (Row r : ledger.rows()) {
            PassengerLedger.Visit v = r.visit();
            rows.add(new StopVisitDto(v.stopId(), deviceId, v.stopName(), v.lat(), v.lon(), v.countOfPeople(),
                    v.stopVisitTime(), r.tripStartStopId(), v.bms() == null ? null : v.bms().stopSequence(),
                    r.bmsBoarded(), r.bmsAlighted(), r.actualCount(), r.sensorBoarded(), r.sensorAlighted(),
                    r.sensorCount(), r.difference(), r.busCapacity(), r.actualOverCapacity(), r.sensorOverCapacity(),
                    r.actualOverCapacityBy(), r.sensorOverCapacityBy(), r.status().name(), r.notes()));
        }
        return new DeviceStopsDto(device.id(), device.name(), device.terminalNo(), range.from(), range.to(),
                SensorDtos.ONBOARD_SNAPSHOT, sensors.latestOnboard(deviceId, null, null).orElse(null),
                ledger.busCapacity(), ledger.capacitySource(), ledger.totalVisits(), ledger.truncated(), rows);
    }

    /** Raw readings of one bus, newest first. */
    @Transactional(readOnly = true)
    public Page<SensorReadingDto> readings(long tenantId, long deviceId, Integer sensorSubId, Instant fromUtc,
                                           Instant toUtc, int pageNumber, int pageSize) {
        device(tenantId, deviceId);
        TimeRanges.Range range = TimeRanges.of(fromUtc, toUtc, DEFAULT_RANGE, MAX_RANGE);
        long total = sensors.countReadings(deviceId, sensorSubId, range.from(), range.to());
        List<SensorReadingDto> rows = sensors.readings(deviceId, sensorSubId, range.from(), range.to(),
                (pageNumber - 1) * pageSize, pageSize);
        return new PageImpl<>(rows, PageRequest.of(pageNumber - 1, pageSize), total);
    }

    /**
     * Re-evaluates stop visits of one bus over a window (after GPS backfill, late readings or a stop geofence change),
     * then records the passenger alerts of the window. Idempotent: running it again changes nothing. Source readings
     * and BMS rows are never modified; passenger counts are derived from them on every read.
     */
    @Transactional
    public RecalculateResultDto recalculate(long tenantId, long deviceId, Instant fromUtc, Instant toUtc) {
        DeviceRef device = device(tenantId, deviceId);
        TimeRanges.Range range = TimeRanges.of(fromUtc, toUtc, DEFAULT_RANGE, MAX_RECALCULATE_RANGE);
        int updated = stopVisits.process(deviceId, range.from(), range.to());
        int alerts = passengers.evaluateAlerts(device, range.from(), range.to());
        return new RecalculateResultDto(deviceId, range.from(), range.to(), updated, alerts);
    }

    private DeviceRef device(long tenantId, long deviceId) {
        return sensors.device(tenantId, deviceId).orElseThrow(() -> ApiException.notFound("Device"));
    }

    private boolean insert(Valid v) {
        boolean inserted;
        try {
            inserted = sensors.insertIfAbsent(v.device, v.sensorId, v.subId, v.timestamp, v.data, v.active);
        } catch (DuplicateKeyException e) {
            inserted = false; // a concurrent request stored the same key first
        }
        if (!inserted) {
            Stored s = sensors.find(v.device.id(), v.sensorId, v.timestamp)
                    .orElseThrow(() -> new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "Reading could not be stored; retry"));
            if (s.sensorSubId() != v.subId || !s.sensorData().equals(v.data) || s.activeStatus() != v.active) {
                throw new ApiException(ErrorCode.DUPLICATE, "A different reading is already stored for sensor '"
                        + v.sensorId + "' of device " + v.device.id() + " at " + v.timestamp);
            }
        }
        return inserted;
    }

    private Valid validate(int index, SensorReadingRequest r, long tenantId, Set<Integer> types,
                           Map<Long, DeviceRef> devices, Instant latestAllowed) {
        String at = "readings[" + index + "]";
        if (r.tenantId() != null && r.tenantId() != tenantId) {
            throw new ApiException(ErrorCode.TENANT_ACCESS_DENIED, at + ".tenantId is not the caller's tenant");
        }
        if (!types.contains(r.sensorSubId())) {
            throw new ApiException(ErrorCode.INVALID_REFERENCE, at + ".sensorSubId " + r.sensorSubId() + " is not a known sensor type");
        }
        DeviceRef device = devices.get(r.deviceId());
        if (device == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, at + ".deviceId " + r.deviceId() + " not found");
        }
        Instant ts = Times.millis(r.timestamp());
        if (ts.isAfter(latestAllowed)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, at + ".timestamp is in the future");
        }
        String data = r.sensorData().trim();
        if (r.sensorSubId() == SensorRepository.IR_SENSOR) {
            data = irData(at, data);
        }
        return new Valid(r.sensorId().trim(), r.sensorSubId(), device, ts, data,
                r.activeStatus() == null || r.activeStatus());
    }

    /**
     * An IR reading is either a whole number of people on board ("25") or a door-counter object
     * {"in": boarded, "out": alighted, "count": on board after the event}; "count" is required, "in"/"out" optional.
     * Returns one canonical form ("025" -> "25"; JSON re-written compactly) so a retry is recognized as a duplicate.
     */
    private String irData(String at, String data) {
        String rule = at + ".sensorData: an IR reading must be a whole number of people on board (0-"
                + props.maxPassengers() + ") or {\"in\":n,\"out\":n,\"count\":n}";
        if (WHOLE_NUMBER.matcher(data).matches()) {
            long n = Long.parseLong(data);
            if (n > props.maxPassengers()) {
                throw new ApiException(ErrorCode.INVALID_VALUE, rule);
            }
            return String.valueOf(n);
        }
        JsonNode node;
        try {
            node = json.readTree(data);
        } catch (JsonProcessingException e) {
            throw new ApiException(ErrorCode.INVALID_VALUE, rule);
        }
        if (node == null || !node.isObject() || !count(node.get("count"), true) || !count(node.get("in"), false)
                || !count(node.get("out"), false)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, rule);
        }
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new ApiException(ErrorCode.INVALID_VALUE, rule);
        }
    }

    /** A whole number 0..maxPassengers (absent is allowed unless required). */
    private boolean count(JsonNode v, boolean required) {
        if (v == null || v.isNull()) {
            return !required;
        }
        return v.canConvertToInt() && v.isIntegralNumber() && v.asInt() >= 0 && v.asInt() <= props.maxPassengers();
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static Instant max(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private record Valid(String sensorId, int subId, DeviceRef device, Instant timestamp, String data, boolean active) {
    }
}
