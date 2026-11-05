package com.safefare.fleet.monitor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.monitor.TelemetryRepository.PositionRow;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorProperties;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorTimes;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Historical track (vendor 3.2 GET /track/getTrackList), queried by device ID (terminal number).
 * Located points are stored in device_positions keyed by (device_id, device_time); repeats are ignored.
 */
@Service
public class TrackService {

    public enum PositionFilter {
        /** vendor posStatus 0: drop points without a position fix */
        LOCATED(0),
        /** vendor posStatus 1: no position filtering */
        ALL(1),
        /** vendor posStatus 2: only points without a fix (never stored locally) */
        UNLOCATED(2);

        final int vendorValue;

        PositionFilter(int vendorValue) {
            this.vendorValue = vendorValue;
        }
    }

    public record TrackPointDto(Instant deviceTime, Double lat, Double lon, Float speedKmh, Short directionDeg,
                                BigDecimal mileageKm, Short runState, Short positionState, Short batteryPct,
                                Integer stopSeconds, Integer pointType, String alarm) {
    }

    public record TrackDto(Long deviceId, String name, String terminalNo, Instant from, Instant to, int pointCount,
                           Instant firstTime, Instant lastTime, Double relativeMileageKm, List<TrackPointDto> points) {
    }

    private static final TypeReference<VendorDtos.Track> TRACK = new TypeReference<>() { };
    private static final int MAX_LOCAL_POINTS = 50_000;

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final DeviceRepository devices;
    private final TelemetryRepository telemetry;
    private final VendorTimes times;
    private final VendorProperties properties;
    private final ObjectMapper mapper;

    public TrackService(VendorClient vendor, VendorFirst vendorFirst, DeviceRepository devices,
                        TelemetryRepository telemetry, VendorTimes times, VendorProperties properties,
                        ObjectMapper mapper) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.devices = devices;
        this.telemetry = telemetry;
        this.times = times;
        this.properties = properties;
        this.mapper = mapper;
    }

    public Sourced<TrackDto> track(long tenantId, long deviceId, Instant from, Instant to, boolean includeStops,
                                   int minStopMinutes, PositionFilter filter) {
        if (!from.isBefore(to)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "from must be before to");
        }
        if (from.plus(properties.maxTrackRange()).isBefore(to)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The time range may not exceed " + properties.maxTrackRange().toDays() + " days");
        }
        Device device = devices.findActive(tenantId, deviceId).orElseThrow(() -> ApiException.notFound("Device"));
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("beginTime", times.format(from));
        query.put("endTime", times.format(to));
        query.put("queryType", 1);
        query.put("queryParam", device.getTerminalNo());
        query.put("filterTime", minStopMinutes);
        query.put("stopStatus", includeStops ? 1 : 0);
        query.put("posStatus", filter.vendorValue);
        VendorResult<VendorDtos.Track> result = device.getVendorVehicleId() == null ? VendorResult.notLinked()
                : vendor.get(tenantId, "/track/getTrackList", query, TRACK);
        return vendorFirst.read(result, t -> t.trackList() == null || t.trackList().isEmpty(),
                t -> {
                    telemetry.insertPositions(t.trackList().stream()
                            .map(p -> toRow(tenantId, device.getId(), p)).filter(Objects::nonNull).toList());
                    return vendorTrack(device, from, to, t);
                },
                t -> vendorTrack(device, from, to, t),
                () -> {
                    List<TrackPointDto> points = filter == PositionFilter.UNLOCATED ? List.of()
                            : telemetry.positions(tenantId, device.getId(), from, to, MAX_LOCAL_POINTS).stream()
                            .map(TrackService::localPoint).toList();
                    TrackDto dto = new TrackDto(device.getId(), device.getName(), device.getTerminalNo(), from, to,
                            points.size(), points.isEmpty() ? null : points.get(0).deviceTime(),
                            points.isEmpty() ? null : points.get(points.size() - 1).deviceTime(), null, points);
                    return Local.of(dto, points.isEmpty(), null);
                });
    }

    private TrackDto vendorTrack(Device device, Instant from, Instant to, VendorDtos.Track t) {
        List<TrackPointDto> points = t.trackList().stream().map(p -> new TrackPointDto(
                Times.millis(times.parse(p.devTime())), p.lat(), p.lon(),
                p.speed() == null ? null : p.speed().floatValue(),
                p.direct() == null ? null : p.direct().shortValue(),
                mileage(p.mileage()),
                p.runState() == null ? null : p.runState().shortValue(),
                p.positionState() == null ? null : p.positionState().shortValue(),
                MonitorService.battery(p.power()),
                p.stopTime(), p.pointType(),
                p.typeAlarm() == null || p.typeAlarm().isBlank() ? null : p.typeAlarm())).toList();
        return new TrackDto(device.getId(), device.getName(), device.getTerminalNo(), from, to, points.size(),
                times.parse(t.firstTime()), times.parse(t.lastTime()), t.relativeMileage(), points);
    }

    private PositionRow toRow(long tenantId, long deviceId, VendorDtos.TrackPoint p) {
        Instant time = Times.millis(times.parse(p.devTime()));
        if (time == null || !MonitorService.validCoordinates(p.lat(), p.lon())
                || (p.positionState() != null && p.positionState() == 0)) {
            return null;
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pointType", p.pointType());
        extra.put("stopTime", p.stopTime());
        extra.put("timeSecond", p.timeSecond());
        extra.put("typeAlarm", p.typeAlarm());
        extra.put("alarmLevelInt", p.alarmLevelInt());
        extra.put("accState", p.accState());
        return new PositionRow(tenantId, deviceId, time, p.lat(), p.lon(),
                p.speed() == null ? null : p.speed().floatValue(),
                p.direct() == null ? null : p.direct().shortValue(), null, mileage(p.mileage()),
                p.runState() == null ? null : p.runState().shortValue(),
                p.positionState() == null ? null : p.positionState().shortValue(),
                MonitorService.battery(p.power()), p.returnPass() != null && p.returnPass() == 1, json(extra));
    }

    private static TrackPointDto localPoint(PositionRow r) {
        return new TrackPointDto(r.deviceTime(), r.lat(), r.lon(), r.speedKmh(), r.directionDeg(), r.mileageKm(),
                r.runState(), r.positionState(), r.batteryPct(), null, null, null);
    }

    private static BigDecimal mileage(Double km) {
        return km == null ? null : BigDecimal.valueOf(km).setScale(3, RoundingMode.HALF_UP);
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
