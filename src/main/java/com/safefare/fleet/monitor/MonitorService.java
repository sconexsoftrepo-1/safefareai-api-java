package com.safefare.fleet.monitor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceTargets;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.monitor.TelemetryRepository.LatestRow;
import com.safefare.fleet.monitor.TelemetryRepository.LatestView;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Live positions and status (vendor 3.1 POST /monitor/getRealTimeInfo, a read despite POST).
 * Devices are queried by device ID (terminal number, queryType "1") in batches. Every successful poll
 * upserts device_latest_state and appends located points to device_positions (duplicates ignored).
 */
@Service
public class MonitorService {

    public record DeviceStateDto(Long deviceId, Long vendorVehicleId, String name, String terminalNo, short statusCode,
                                 Instant deviceTime, Double lat, Double lon, Float speedKmh, Short directionDeg,
                                 Float altitudeM, BigDecimal mileageKm, Short positionMode, Short batteryPct,
                                 Short gsmSignal, Short networkType, String activeAlarm, boolean videoCapable,
                                 JsonNode sensors, Instant receivedAt) {
    }

    /** Status codes: 0 offline, 1 driving, 2 parked, 3 never online, 4 expired, 5 idling. */
    public record RealtimeDto(int onlineCount, int offlineCount, List<DeviceStateDto> devices) {
    }

    private static final TypeReference<VendorDtos.RealTimeInfo> REALTIME = new TypeReference<>() { };
    private static final Set<Short> ONLINE = Set.of((short) 1, (short) 2, (short) 5);
    private static final int MAX_ALARM = 200;

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final DeviceRepository devices;
    private final TelemetryRepository telemetry;
    private final VendorTimes times;
    private final VendorProperties properties;
    private final ObjectMapper mapper;

    public MonitorService(VendorClient vendor, VendorFirst vendorFirst, DeviceRepository devices,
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

    public Sourced<RealtimeDto> realtime(long tenantId, List<Long> deviceIds) {
        List<Device> targets = DeviceTargets.linked(targets(tenantId, deviceIds));
        if (targets.isEmpty()) {
            return Sourced.of(new RealtimeDto(0, 0, List.of()),
                    DataSourceInfo.local(DataSourceInfo.FallbackReason.NOT_LINKED_TO_VENDOR, null));
        }
        Map<String, Device> byTerminal = targets.stream()
                .collect(Collectors.toMap(Device::getTerminalNo, Function.identity(), (a, b) -> a, LinkedHashMap::new));
        VendorResult<VendorDtos.RealTimeInfo> result = fetch(tenantId, new ArrayList<>(byTerminal.keySet()));
        List<Long> ids = targets.stream().map(Device::getId).toList();
        return vendorFirst.read(result, info -> info.list() == null || info.list().isEmpty(),
                info -> {
                    store(tenantId, info, byTerminal);
                    return localState(tenantId, ids, info.onlineNum(), info.offlineNum());
                },
                info -> mapVendor(info, byTerminal),
                () -> {
                    RealtimeDto local = localState(tenantId, ids, null, null);
                    Instant syncedAt = local.devices().stream().map(DeviceStateDto::receivedAt)
                            .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
                    return Local.of(local, local.devices().isEmpty(), syncedAt);
                });
    }

    /** Tenant-scoped targets: the requested devices (all must exist) or every active device. */
    private List<Device> targets(long tenantId, List<Long> deviceIds) {
        if (deviceIds == null || deviceIds.isEmpty()) {
            return devices.findAllActive(tenantId);
        }
        Set<Long> unique = new HashSet<>(deviceIds);
        if (unique.size() > properties.maxQueryDevices()) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "At most " + properties.maxQueryDevices() + " devices per request");
        }
        List<Device> found = devices.findActiveByIds(tenantId, unique);
        if (found.size() != unique.size()) {
            throw ApiException.notFound("Device");
        }
        return found;
    }

    /** Batches the request; any failed batch makes the whole poll fail (no partial mix of sources). */
    private VendorResult<VendorDtos.RealTimeInfo> fetch(long tenantId, List<String> terminals) {
        int online = 0;
        int offline = 0;
        List<VendorDtos.RealTimeVehicle> all = new ArrayList<>();
        for (int i = 0; i < terminals.size(); i += properties.realtimeBatchSize()) {
            List<String> batch = terminals.subList(i, Math.min(i + properties.realtimeBatchSize(), terminals.size()));
            VendorResult<VendorDtos.RealTimeInfo> r = vendor.post(tenantId, "/monitor/getRealTimeInfo",
                    new VendorDtos.RealTimeQuery("1", batch), REALTIME);
            if (!r.isSuccess()) {
                return r;
            }
            if (r.data() != null) {
                online += r.data().onlineNum() == null ? 0 : r.data().onlineNum();
                offline += r.data().offlineNum() == null ? 0 : r.data().offlineNum();
                if (r.data().list() != null) {
                    all.addAll(r.data().list());
                }
            }
        }
        return VendorResult.success(new VendorDtos.RealTimeInfo(null, null, online, offline, all), null);
    }

    private void store(long tenantId, VendorDtos.RealTimeInfo info, Map<String, Device> byTerminal) {
        List<PositionRow> positions = new ArrayList<>();
        for (VendorDtos.RealTimeVehicle v : info.list()) {
            Device d = v.terminalNo() == null ? null : byTerminal.get(v.terminalNo());
            if (d == null) {
                continue;
            }
            LatestRow row = toLatest(tenantId, d.getId(), v);
            telemetry.upsertLatest(row);
            if (row.deviceTime() != null && row.lat() != null && row.lon() != null) {
                positions.add(new PositionRow(tenantId, d.getId(), row.deviceTime(), row.lat(), row.lon(), row.speedKmh(),
                        row.directionDeg(), row.altitudeM(), row.mileageKm(), null, row.positionMode(),
                        row.batteryPct(), false, null));
            }
        }
        telemetry.insertPositions(positions);
    }

    LatestRow toLatest(long tenantId, long deviceId, VendorDtos.RealTimeVehicle v) {
        boolean located = v.posState() != null && v.posState() > 0 && validCoordinates(v.lat(), v.lon());
        Map<String, Object> sensors = new LinkedHashMap<>();
        sensors.put("temperature", v.temperature());
        sensors.put("humidity", v.humidity());
        sensors.put("fuel", Map.of("firstOilScale", nz(v.firstOilScale()), "firstOilMete", nz(v.firstOilMete()),
                "secondOilScale", nz(v.secondOilScale()), "secondOilMete", nz(v.secondOilMete())));
        sensors.put("load", Map.of("status", nz(v.loadStatus()), "value", nz(v.loadValue()),
                "wholeWeigh", nz(v.wholeWeigh()), "loadWeigh", nz(v.loadWeigh())));
        // Raw vendor values whose documented meaning is inconsistent (see API_EN.pdf 3.1 vs examples).
        sensors.put("accState", v.accState());
        sensors.put("expired", v.expired());
        short status = v.vehicleState() != null && v.vehicleState() >= 0 && v.vehicleState() <= 5
                ? v.vehicleState().shortValue() : 3;
        return new LatestRow(deviceId, tenantId, Times.millis(times.parse(v.devTime())),
                located ? v.lat() : null, located ? v.lon() : null,
                v.speed() == null ? null : v.speed().floatValue(),
                v.direct() == null ? null : v.direct().shortValue(),
                v.high() == null ? null : v.high().floatValue(),
                v.mileage() == null ? null : BigDecimal.valueOf(v.mileage()).setScale(3, RoundingMode.HALF_UP),
                status,
                v.posState() == null ? null : v.posState().shortValue(),
                battery(v.power()),
                v.gsmSin() == null ? null : v.gsmSin().shortValue(),
                v.netModel() == null ? null : v.netModel().shortValue(),
                json(sensors),
                v.alarm() == null ? null : v.alarm().length() > MAX_ALARM ? v.alarm().substring(0, MAX_ALARM) : v.alarm(),
                v.videoType() != null && v.videoType() == 1);
    }

    private RealtimeDto localState(long tenantId, List<Long> ids, Integer vendorOnline, Integer vendorOffline) {
        List<DeviceStateDto> states = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += properties.maxQueryDevices()) {
            telemetry.latest(tenantId, ids.subList(i, Math.min(i + properties.maxQueryDevices(), ids.size())))
                    .forEach(v -> states.add(dto(v)));
        }
        int online = (int) states.stream().filter(s -> ONLINE.contains(s.statusCode())).count();
        return new RealtimeDto(vendorOnline == null ? online : vendorOnline,
                vendorOffline == null ? states.size() - online : vendorOffline, states);
    }

    private RealtimeDto mapVendor(VendorDtos.RealTimeInfo info, Map<String, Device> byTerminal) {
        List<DeviceStateDto> states = info.list().stream().map(v -> {
            Device d = v.terminalNo() == null ? null : byTerminal.get(v.terminalNo());
            LatestRow r = toLatest(0, d == null ? 0 : d.getId(), v);
            return new DeviceStateDto(d == null ? null : d.getId(), v.vehicleId(), v.plate(), v.terminalNo(),
                    r.statusCode(), r.deviceTime(), r.lat(), r.lon(), r.speedKmh(), r.directionDeg(), r.altitudeM(),
                    r.mileageKm(), r.positionMode(), r.batteryPct(), r.gsmSignal(), r.networkType(), r.activeAlarm(),
                    r.videoCapable(), tree(r.sensors()), null);
        }).toList();
        return new RealtimeDto(nz(info.onlineNum()), nz(info.offlineNum()), states);
    }

    private DeviceStateDto dto(LatestView v) {
        LatestRow s = v.state();
        return new DeviceStateDto(v.deviceId(), v.vendorVehicleId(), v.name(), v.terminalNo(), s.statusCode(),
                s.deviceTime(), s.lat(), s.lon(), s.speedKmh(), s.directionDeg(), s.altitudeM(), s.mileageKm(),
                s.positionMode(), s.batteryPct(), s.gsmSignal(), s.networkType(), s.activeAlarm(), s.videoCapable(),
                tree(s.sensors()), v.receivedAt());
    }

    static boolean validCoordinates(Double lat, Double lon) {
        return lat != null && lon != null && lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180
                && !(lat == 0 && lon == 0);
    }

    static Short battery(String power) {
        if (power == null) {
            return null;
        }
        try {
            int v = (int) Double.parseDouble(power.trim());
            return v >= 0 && v <= 100 ? (short) v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }

    private JsonNode tree(String json) {
        try {
            return json == null ? null : mapper.readTree(json);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }
}
