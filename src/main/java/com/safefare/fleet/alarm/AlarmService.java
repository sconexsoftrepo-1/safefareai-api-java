package com.safefare.fleet.alarm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.alarm.AlarmMediaRepository.MediaLinks;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.asset.DeviceTargets;
import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.alarm.AlarmNotifier.NewAlarm;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.reference.AlarmType;
import com.safefare.fleet.reference.AlarmTypeRepository;
import com.safefare.fleet.reference.ReferenceService;
import com.safefare.fleet.reference.Severity;
import com.safefare.fleet.vendor.MediaUrls;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorProperties;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorTimes;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Alarm reads: 5.1 POST /alarm/recentlyAdasList (active safety / AI events, stable alarmId) and
 * 5.8 POST /alarm/getAlarmInfo (routine alarms, no vendor id). Both are reads despite POST.
 * Routine alarms get a deterministic synthetic id; they are stored only when the device, the alarm type
 * (matched by label) and the start time can be resolved unambiguously, otherwise they are returned
 * without being stored.
 */
@Service
public class AlarmService {

    public enum Kind {
        /** Video, ADAS, DSM and BSD alarm categories. */
        AI(Set.of((short) 1, (short) 2, (short) 4, (short) 5)),
        /** General alarm category. */
        ROUTINE(Set.of(AlarmType.CATEGORY_GENERAL));

        final Set<Short> categories;

        Kind(Set<Short> categories) {
            this.categories = categories;
        }
    }

    public record AlarmDto(Long id, String vendorAlarmId, Long deviceId, String terminalNo, String deviceName,
                           Integer alarmTypeId, String alarmName, Instant alarmTime, String vendorAlarmTime,
                           Instant endedAt, Short severity,
                           @io.swagger.v3.oas.annotations.media.Schema(description = "Name of severity: 1 CRITICAL, 2 MODERATE, 3 GENERAL, 4 NOTICE; null when severity is null",
                                   allowableValues = {"CRITICAL", "MODERATE", "GENERAL", "NOTICE"}) String severityName,
                           Float speedKmh, Double lat, Double lon,
                           Integer durationSeconds, String videoUrl, String imageUrl, String handlingStatus) {

        /** severityName is derived from severity. */
        public AlarmDto(Long id, String vendorAlarmId, Long deviceId, String terminalNo, String deviceName,
                        Integer alarmTypeId, String alarmName, Instant alarmTime, String vendorAlarmTime,
                        Instant endedAt, Short severity, Float speedKmh, Double lat, Double lon,
                        Integer durationSeconds, String videoUrl, String imageUrl, String handlingStatus) {
            this(id, vendorAlarmId, deviceId, terminalNo, deviceName, alarmTypeId, alarmName, alarmTime, vendorAlarmTime,
                    endedAt, severity, Severity.name(severity), speedKmh, lat, lon, durationSeconds, videoUrl, imageUrl,
                    handlingStatus);
        }
    }

    public record AlarmQuery(Kind kind, Instant from, Instant to, List<Integer> alarmTypeIds, List<Long> deviceIds,
                             int pageNumber, int pageSize) {
    }

    private static final TypeReference<List<VendorDtos.AdasAlarm>> ADAS = new TypeReference<>() { };
    private static final TypeReference<List<VendorDtos.RoutineAlarm>> ROUTINE = new TypeReference<>() { };
    private static final Duration MAX_RANGE = Duration.ofDays(31);
    private static final Pattern SECONDS = Pattern.compile("^(\\d+)\\s*s$");

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final AlarmRepository alarms;
    private final AlarmMediaRepository media;
    private final AlarmTypeRepository alarmTypes;
    private final DeviceRepository devices;
    private final ReferenceService reference;
    private final VendorTimes times;
    private final VendorProperties properties;
    private final ObjectMapper mapper;
    private final AlarmNotifier notifier;
    private final MediaUrls urls;

    public AlarmService(VendorClient vendor, VendorFirst vendorFirst, AlarmRepository alarms, AlarmMediaRepository media,
                        AlarmTypeRepository alarmTypes, DeviceRepository devices, ReferenceService reference,
                        VendorTimes times, VendorProperties properties, ObjectMapper mapper, AlarmNotifier notifier,
                        MediaUrls urls) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.alarms = alarms;
        this.media = media;
        this.alarmTypes = alarmTypes;
        this.devices = devices;
        this.reference = reference;
        this.times = times;
        this.properties = properties;
        this.mapper = mapper;
        this.notifier = notifier;
        this.urls = urls;
    }

    public Sourced<Page<AlarmDto>> search(long tenantId, AlarmQuery q) {
        if (!q.from().isBefore(q.to())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "from must be before to");
        }
        if (q.from().plus(MAX_RANGE).isBefore(q.to())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The time range may not exceed 31 days");
        }
        List<Device> targets = DeviceTargets.linked(targets(tenantId, q.deviceIds()));
        if (targets.isEmpty()) {
            return Sourced.of(Page.empty(PageRequest.of(q.pageNumber() - 1, q.pageSize())),
                    DataSourceInfo.local(DataSourceInfo.FallbackReason.NOT_LINKED_TO_VENDOR, null));
        }
        reference.ensureAlarmTypes(tenantId);
        List<Integer> typeIds = q.alarmTypeIds() == null || q.alarmTypeIds().isEmpty()
                ? reference.activeAlarmTypeIds(q.kind().categories) : q.alarmTypeIds();
        Map<String, Device> byTerminal = targets.stream()
                .collect(Collectors.toMap(Device::getTerminalNo, Function.identity(), (a, b) -> a));
        VendorDtos.AlarmQuery body = new VendorDtos.AlarmQuery(typeIds, q.pageNumber(), q.pageSize(),
                new ArrayList<>(byTerminal.keySet()), 1, times.format(q.from()), times.format(q.to()));
        PageRequest pageRequest = PageRequest.of(q.pageNumber() - 1, q.pageSize());
        boolean explicitDevices = q.deviceIds() != null && !q.deviceIds().isEmpty();
        boolean explicitTypes = q.alarmTypeIds() != null && !q.alarmTypeIds().isEmpty();
        Supplier<Local<Page<AlarmDto>>> local = () -> {
            Page<AlarmDto> page = localSearch(tenantId, q, explicitTypes, explicitDevices, byTerminal);
            return Local.of(page, page.isEmpty(), null);
        };

        if (q.kind() == Kind.AI) {
            VendorResult<List<VendorDtos.AdasAlarm>> result = typeIds.isEmpty() ? VendorResult.notLinked()
                    : vendor.post(tenantId, "/alarm/recentlyAdasList", body, ADAS);
            long total = result.total() == null ? 0 : result.total();
            return vendorFirst.read(result, List::isEmpty,
                    data -> {
                        List<NewAlarm> created = new ArrayList<>();
                        Page<AlarmDto> page = new PageImpl<>(data.stream().map(a -> storeAdas(tenantId, a, byTerminal, created)).toList(),
                                pageRequest, Math.max(total, data.size()));
                        notifier.notifyNew(tenantId, Kind.AI, created);
                        return page;
                    },
                    data -> new PageImpl<>(data.stream().map(a -> adasDto(null, a, byTerminal.get(a.deviceId()))).toList(),
                            pageRequest, Math.max(total, data.size())),
                    local);
        }
        VendorResult<List<VendorDtos.RoutineAlarm>> result = typeIds.isEmpty() ? VendorResult.notLinked()
                : vendor.post(tenantId, "/alarm/getAlarmInfo", body, ROUTINE);
        long total = result.total() == null ? 0 : result.total();
        return vendorFirst.read(result, List::isEmpty,
                data -> {
                    Map<String, AlarmType> byLabel = routineTypesByLabel();
                    List<NewAlarm> created = new ArrayList<>();
                    Page<AlarmDto> page = new PageImpl<>(data.stream().map(a -> storeRoutine(tenantId, a, byTerminal, byLabel, created)).toList(),
                            pageRequest, Math.max(total, data.size()));
                    notifier.notifyNew(tenantId, Kind.ROUTINE, created);
                    return page;
                },
                data -> new PageImpl<>(data.stream().map(a -> routineDto(null, a, byTerminal.get(a.deviceId()), null)).toList(),
                        pageRequest, Math.max(total, data.size())),
                local);
    }

    /**
     * 5.4 POST /alarm/recentlyList: routine alarms of the last 24 hours (no time range). Stored like 5.8
     * results; the local fallback covers the same 24 hours.
     */
    public Sourced<Page<AlarmDto>> recent(long tenantId, List<Integer> alarmTypeIds, List<Long> deviceIds,
                                          int pageNumber, int pageSize) {
        Instant to = Times.now();
        AlarmQuery q = new AlarmQuery(Kind.ROUTINE, to.minus(Duration.ofHours(24)), to, alarmTypeIds, deviceIds,
                pageNumber, pageSize);
        List<Device> targets = DeviceTargets.linked(targets(tenantId, deviceIds));
        if (targets.isEmpty()) {
            return Sourced.of(Page.empty(PageRequest.of(pageNumber - 1, pageSize)),
                    DataSourceInfo.local(DataSourceInfo.FallbackReason.NOT_LINKED_TO_VENDOR, null));
        }
        reference.ensureAlarmTypes(tenantId);
        List<Integer> typeIds = alarmTypeIds == null || alarmTypeIds.isEmpty()
                ? reference.activeAlarmTypeIds(Kind.ROUTINE.categories) : alarmTypeIds;
        Map<String, Device> byTerminal = targets.stream()
                .collect(Collectors.toMap(Device::getTerminalNo, Function.identity(), (a, b) -> a));
        VendorDtos.AlarmQuery body = new VendorDtos.AlarmQuery(typeIds, pageNumber, pageSize,
                new ArrayList<>(byTerminal.keySet()), 1, null, null);
        PageRequest pageRequest = PageRequest.of(pageNumber - 1, pageSize);
        boolean explicitDevices = deviceIds != null && !deviceIds.isEmpty();
        boolean explicitTypes = alarmTypeIds != null && !alarmTypeIds.isEmpty();
        VendorResult<List<VendorDtos.RoutineAlarm>> result = typeIds.isEmpty() ? VendorResult.notLinked()
                : vendor.post(tenantId, "/alarm/recentlyList", body, ROUTINE);
        long total = result.total() == null ? 0 : result.total();
        return vendorFirst.read(result, List::isEmpty,
                data -> {
                    Map<String, AlarmType> byLabel = routineTypesByLabel();
                    List<NewAlarm> created = new ArrayList<>();
                    Page<AlarmDto> page = new PageImpl<>(data.stream().map(a -> storeRoutine(tenantId, a, byTerminal, byLabel, created)).toList(),
                            pageRequest, Math.max(total, data.size()));
                    notifier.notifyNew(tenantId, Kind.ROUTINE, created);
                    return page;
                },
                data -> new PageImpl<>(data.stream().map(a -> routineDto(null, a, byTerminal.get(a.deviceId()), null)).toList(),
                        pageRequest, Math.max(total, data.size())),
                () -> {
                    Page<AlarmDto> page = localSearch(tenantId, q, explicitTypes, explicitDevices, byTerminal);
                    return Local.of(page, page.isEmpty(), null);
                });
    }

    private List<Device> targets(long tenantId, List<Long> deviceIds) {
        if (deviceIds == null || deviceIds.isEmpty()) {
            List<Device> all = devices.findAllActive(tenantId);
            if (all.size() > properties.maxQueryDevices()) {
                throw new ApiException(ErrorCode.INVALID_VALUE,
                        "Select at most " + properties.maxQueryDevices() + " devices (deviceIds)");
            }
            return all;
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

    // ---- 5.1 AI events ------------------------------------------------------------------------------

    private AlarmDto storeAdas(long tenantId, VendorDtos.AdasAlarm a, Map<String, Device> byTerminal, List<NewAlarm> created) {
        Device device = a.deviceId() == null ? null : byTerminal.get(a.deviceId());
        Instant time = Times.millis(times.parse(a.alarmTime()));
        AlarmType type = a.alarmType() == null ? null : alarmTypes.findById(a.alarmType()).orElse(null);
        if (device == null || time == null || type == null || a.alarmId() == null || a.alarmId().length() > 40) {
            return adasDto(null, a, device);
        }
        Alarm alarm = alarms.findByTenantIdAndVendorAlarmIdAndAlarmTime(tenantId, a.alarmId(), time).orElseGet(() -> {
            Alarm fresh = new Alarm(tenantId, device.getId(), type.getId(), a.alarmId(), time, Times.now());
            fresh.setSeverity(type.getDefaultSeverity());
            return fresh;
        });
        boolean inserted = alarm.getId() == null;
        alarm.setSpeedKmh(parseFloat(a.speed()));
        alarm.setLat(parseDouble(a.lat()));
        alarm.setLon(parseDouble(a.lon()));
        alarm.setDurationSeconds(seconds(a.duration()));
        boolean hasMedia = notBlank(a.aviPath()) || notBlank(a.imagePath());
        if (!hasMedia && "PENDING".equals(alarm.getMediaStatus())) {
            alarm.setMediaStatus("NONE");
        }
        alarm.setRawPayload(json(a));
        alarms.save(alarm);
        if (inserted) {
            created.add(newAlarm(alarm, device, type, a.alarmName(), a.alarmTime()));
        }
        media.addLink(tenantId, alarm.getId(), time, "VIDEO", blankToNull(a.aviPath()));
        media.addLink(tenantId, alarm.getId(), time, "IMAGE", blankToNull(a.imagePath()));
        return adasDto(alarm, a, device);
    }

    private static NewAlarm newAlarm(Alarm alarm, Device device, AlarmType type, String name, String vendorTime) {
        return new NewAlarm(alarm.getId(), device.getId(), device.getName(), device.getTerminalNo(), type.getId(),
                notBlank(name) ? name : type.getLabel(), alarm.getAlarmTime(), vendorTime, alarm.getSeverity());
    }

    private AlarmDto adasDto(Alarm stored, VendorDtos.AdasAlarm a, Device device) {
        return new AlarmDto(stored == null ? null : stored.getId(), a.alarmId(), device == null ? null : device.getId(),
                a.deviceId(), a.deviceName(), a.alarmType(), a.alarmName(), Times.millis(times.parse(a.alarmTime())),
                a.alarmTime(), null, stored == null ? null : stored.getSeverity(), parseFloat(a.speed()),
                parseDouble(a.lat()), parseDouble(a.lon()), seconds(a.duration()), urls.resolve(a.aviPath()),
                urls.resolve(a.imagePath()), stored == null ? null : stored.getHandlingStatus());
    }

    // ---- 5.8 routine alarms -------------------------------------------------------------------------

    private AlarmDto storeRoutine(long tenantId, VendorDtos.RoutineAlarm a, Map<String, Device> byTerminal,
                                  Map<String, AlarmType> byLabel, List<NewAlarm> created) {
        Device device = a.deviceId() == null ? null : byTerminal.get(a.deviceId());
        Instant time = Times.millis(times.parse(a.startTime()));
        AlarmType type = a.alarmType() == null ? null : byLabel.get(a.alarmType().trim().toLowerCase());
        if (device == null || time == null || type == null) {
            return routineDto(null, a, device, type);
        }
        String key = syntheticId(a.deviceId(), a.alarmType(), a.startTime());
        Alarm alarm = alarms.findByTenantIdAndVendorAlarmIdAndAlarmTime(tenantId, key, time).orElseGet(() -> {
            Alarm fresh = new Alarm(tenantId, device.getId(), type.getId(), key, time, Times.now());
            fresh.setSeverity(type.getDefaultSeverity());
            fresh.setMediaStatus("NONE");
            return fresh;
        });
        boolean inserted = alarm.getId() == null;
        double[] lonLat = lonLat(a.lonAndLat());
        alarm.setSpeedKmh(parseFloat(a.speed()));
        if (lonLat != null) {
            alarm.setLon(lonLat[0]);
            alarm.setLat(lonLat[1]);
        }
        Instant ended = Times.millis(times.parse(a.endTime()));
        if (ended != null && !ended.isBefore(time)) {
            alarm.setEndedAt(ended);
        }
        alarm.setDurationSeconds(seconds(a.timeOfDuration()));
        alarm.setRawPayload(json(a));
        alarms.save(alarm);
        if (inserted) {
            created.add(newAlarm(alarm, device, type, a.alarmType().trim(), a.startTime()));
        }
        return routineDto(alarm, a, device, type);
    }

    private AlarmDto routineDto(Alarm stored, VendorDtos.RoutineAlarm a, Device device, AlarmType type) {
        double[] lonLat = lonLat(a.lonAndLat());
        return new AlarmDto(stored == null ? null : stored.getId(), stored == null ? null : stored.getVendorAlarmId(),
                device == null ? null : device.getId(), a.deviceId(), a.deviceName(), type == null ? null : type.getId(),
                a.alarmType(), Times.millis(times.parse(a.startTime())), a.startTime(),
                stored == null ? null : stored.getEndedAt(), stored == null ? null : stored.getSeverity(),
                parseFloat(a.speed()), lonLat == null ? null : lonLat[1], lonLat == null ? null : lonLat[0],
                seconds(a.timeOfDuration()), null, null, stored == null ? null : stored.getHandlingStatus());
    }

    /** Labels are matched case-insensitively; a label shared by several types is ambiguous and not used. */
    private Map<String, AlarmType> routineTypesByLabel() {
        Map<String, List<AlarmType>> grouped = alarmTypes.search(AlarmType.CATEGORY_GENERAL, null).stream()
                .collect(Collectors.groupingBy(t -> t.getLabel().trim().toLowerCase()));
        return grouped.entrySet().stream().filter(e -> e.getValue().size() == 1)
                .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().get(0)));
    }

    static String syntheticId(String terminalNo, String label, String startTime) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((terminalNo + "|" + label + "|" + startTime).getBytes(StandardCharsets.UTF_8));
            return "R" + HexFormat.of().formatHex(digest).substring(0, 39);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- local fallback -----------------------------------------------------------------------------

    private Page<AlarmDto> localSearch(long tenantId, AlarmQuery q, boolean explicitTypes, boolean explicitDevices,
                                       Map<String, Device> byTerminal) {
        List<Integer> typeIds = explicitTypes ? q.alarmTypeIds() : List.of(-1);
        List<Long> deviceIds = explicitDevices ? q.deviceIds() : List.of(-1L);
        Page<Alarm> page = alarms.search(tenantId, q.from(), q.to(), q.kind().categories, !explicitTypes, typeIds,
                !explicitDevices, deviceIds,
                PageRequests.of(q.pageNumber(), q.pageSize(), Sort.by(Sort.Direction.DESC, "alarmTime")));
        Map<Long, Device> byId = byTerminal.values().stream().collect(Collectors.toMap(Device::getId, d -> d, (a, b) -> a));
        Map<Integer, AlarmType> types = alarmTypes.findAllById(page.stream().map(Alarm::getAlarmTypeId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(AlarmType::getId, t -> t));
        Map<Long, MediaLinks> links = media.links(tenantId, page.stream().map(Alarm::getId).toList());
        return page.map(a -> {
            Device d = byId.get(a.getDeviceId());
            AlarmType t = types.get(a.getAlarmTypeId());
            MediaLinks m = links.getOrDefault(a.getId(), new MediaLinks(null, null));
            return new AlarmDto(a.getId(), a.getVendorAlarmId(), a.getDeviceId(), d == null ? null : d.getTerminalNo(),
                    d == null ? null : d.getName(), a.getAlarmTypeId(), t == null ? null : t.getLabel(), a.getAlarmTime(),
                    null, a.getEndedAt(), a.getSeverity(), a.getSpeedKmh(), a.getLat(), a.getLon(),
                    a.getDurationSeconds(), m.videoUrl(), m.imageUrl(), a.getHandlingStatus());
        });
    }

    // ---- parsing helpers ----------------------------------------------------------------------------

    static Integer seconds(String value) {
        if (value == null) {
            return null;
        }
        Matcher m = SECONDS.matcher(value.trim());
        return m.matches() ? Integer.valueOf(m.group(1)) : null;
    }

    static double[] lonLat(String value) {
        if (value == null || !value.contains(",")) {
            return null;
        }
        String[] parts = value.split(",", 2);
        Double lon = parseDouble(parts[0]);
        Double lat = parseDouble(parts[1]);
        return lon == null || lat == null || lat < -90 || lat > 90 || lon < -180 || lon > 180 ? null : new double[]{lon, lat};
    }

    static Double parseDouble(String value) {
        try {
            return value == null || value.isBlank() ? null : Double.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Float parseFloat(String value) {
        Double d = parseDouble(value);
        return d == null ? null : d.floatValue();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String blankToNull(String s) {
        return notBlank(s) ? s : null;
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
