package com.safefare.fleet.report;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceTargets;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.report.ReportRepository.ActivityRow;
import com.safefare.fleet.report.ReportRepository.MediaRow;
import com.safefare.fleet.report.ReportRepository.MileageRow;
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
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Vehicle reports: 5.2 parking, 5.5 driving time, 5.6 mileage, 5.3 multimedia. All are POST reads that
 * address devices by terminal number (queryType 1). Rows are stored when the device is known and the
 * row's key fields parse; otherwise they are returned without being stored.
 */
@Service
public class ReportService {

    public enum ActivityKind {
        PARKING("/parkingReport/list"), DRIVING("/drivingReport/list");

        final String path;

        ActivityKind(String path) {
            this.path = path;
        }
    }

    public record ActivityDto(Long id, Long deviceId, String terminalNo, String deviceName, String deviceType,
                              Instant startTime, Instant endTime, Integer durationSeconds, String durationText) {
    }

    public record MileageDto(Long id, Long deviceId, String terminalNo, String deviceName, LocalDate periodStart,
                             LocalDate periodEnd, BigDecimal distanceKm, BigDecimal startMileageKm,
                             BigDecimal endMileageKm, String plateColor) {
    }

    public record MediaDto(Long id, Long deviceId, String terminalNo, String deviceName, Integer channel, int mediaType,
                           Integer triggerType, String operatorUser, Instant capturedAt, Double lat, Double lon,
                           Instant startTime, Instant endTime, String filePath, String previewUrl) {
    }

    static final Duration MAX_RANGE = Duration.ofDays(31);
    private static final Pattern DURATION_PART = Pattern.compile("(\\d+)\\s*(days?|d|hours?|h|minutes?|mins?|m|seconds?|secs?|s)",
            Pattern.CASE_INSENSITIVE);
    private static final TypeReference<List<VendorDtos.ActivityPeriod>> ACTIVITY = new TypeReference<>() { };
    private static final TypeReference<List<VendorDtos.MileageRow>> MILEAGE = new TypeReference<>() { };
    private static final TypeReference<List<VendorDtos.MediaItem>> MEDIA = new TypeReference<>() { };

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final ReportRepository reports;
    private final DeviceTargets targets;
    private final VendorTimes times;
    private final VendorProperties properties;

    public ReportService(VendorClient vendor, VendorFirst vendorFirst, ReportRepository reports, DeviceTargets targets,
                         VendorTimes times, VendorProperties properties) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.reports = reports;
        this.targets = targets;
        this.times = times;
        this.properties = properties;
    }

    /** 5.2 POST /parkingReport/list, 5.5 POST /drivingReport/list. */
    public Sourced<Page<ActivityDto>> activity(long tenantId, ActivityKind kind, Instant from, Instant to,
                                               List<Long> deviceIds, int pageNumber, int pageSize) {
        checkRange(from, to);
        List<Device> selected = targets.resolveOrAll(tenantId, deviceIds, properties.maxQueryDevices());
        List<Long> ids = selected.stream().map(Device::getId).toList();
        Map<String, Device> byTerminal = byTerminal(selected);
        VendorResult<List<VendorDtos.ActivityPeriod>> result = byTerminal.isEmpty() ? VendorResult.notLinked()
                : vendor.post(tenantId, kind.path, query(from, to, pageNumber, pageSize, byTerminal, null), ACTIVITY);
        PageRequest page = PageRequest.of(pageNumber - 1, pageSize);
        long total = result.total() == null ? 0 : result.total();
        return vendorFirst.read(result, List::isEmpty,
                data -> new PageImpl<>(data.stream().map(a -> storeActivity(tenantId, kind, a, byTerminal)).toList(),
                        page, Math.max(total, data.size())),
                data -> new PageImpl<>(data.stream().map(a -> activityDto(null, a, byTerminal.get(a.deviceId()))).toList(),
                        page, Math.max(total, data.size())),
                () -> {
                    Page<ActivityDto> local = reports.activities(tenantId, kind.name(), ids, from, to, pageNumber, pageSize)
                            .map(ReportService::activityDto);
                    return Local.of(local, local.isEmpty(), null);
                });
    }

    private ActivityDto storeActivity(long tenantId, ActivityKind kind, VendorDtos.ActivityPeriod a,
                                      Map<String, Device> byTerminal) {
        Device device = a.deviceId() == null ? null : byTerminal.get(a.deviceId());
        Instant start = times.parse(a.startTime());
        if (device == null || start == null) {
            return activityDto(null, a, device);
        }
        reports.upsertActivity(tenantId, device.getId(), kind.name(), start, times.parse(a.endTime()),
                seconds(a.duration()), a.duration(), a.deviceType());
        return activityDto(device.getId(), a, device);
    }

    private ActivityDto activityDto(Long deviceId, VendorDtos.ActivityPeriod a, Device device) {
        return new ActivityDto(null, device == null ? deviceId : device.getId(), a.deviceId(),
                device == null ? a.deviceName() : device.getName(), a.deviceType(), times.parse(a.startTime()),
                times.parse(a.endTime()), seconds(a.duration()), a.duration());
    }

    private static ActivityDto activityDto(ActivityRow r) {
        return new ActivityDto(r.id(), r.deviceId(), r.terminalNo(), r.deviceName(), r.deviceType(), r.startTime(),
                r.endTime(), r.durationSeconds(), r.durationText());
    }

    /** 5.6 POST /mileageReport/list (whole days in the vendor time zone). */
    public Sourced<List<MileageDto>> mileage(long tenantId, Instant from, Instant to, List<Long> deviceIds) {
        checkRange(from, to);
        List<Device> selected = targets.resolveOrAll(tenantId, deviceIds, properties.maxQueryDevices());
        List<Long> ids = selected.stream().map(Device::getId).toList();
        Map<String, Device> byTerminal = byTerminal(selected);
        LocalDate start = times.date(from);
        LocalDate end = times.date(to);
        int size = Math.max(byTerminal.size(), 1);
        VendorResult<List<VendorDtos.MileageRow>> result = byTerminal.isEmpty() ? VendorResult.notLinked()
                : vendor.post(tenantId, "/mileageReport/list", query(from, to, 1, size, byTerminal, null), MILEAGE);
        return vendorFirst.read(result, List::isEmpty,
                data -> data.stream().map(m -> storeMileage(tenantId, m, byTerminal, start, end)).toList(),
                data -> data.stream().map(m -> mileageDto(m, byTerminal.get(m.deviceId()), start, end)).toList(),
                () -> {
                    List<MileageDto> local = reports.mileage(tenantId, ids, start, end).stream()
                            .map(ReportService::mileageDto).toList();
                    return Local.of(local, local.isEmpty(), null);
                });
    }

    private MileageDto storeMileage(long tenantId, VendorDtos.MileageRow m, Map<String, Device> byTerminal,
                                    LocalDate requestedStart, LocalDate requestedEnd) {
        Device device = m.deviceId() == null ? null : byTerminal.get(m.deviceId());
        if (device == null) {
            return mileageDto(m, null, requestedStart, requestedEnd);
        }
        LocalDate start = date(m.startTime(), requestedStart);
        LocalDate end = date(m.endTime(), requestedEnd);
        reports.upsertMileage(tenantId, device.getId(), start, end, decimal(m.drvingMileage()), decimal(m.startMileage()),
                decimal(m.endMileage()), m.plateColor());
        return mileageDto(m, device, requestedStart, requestedEnd);
    }

    private static MileageDto mileageDto(VendorDtos.MileageRow m, Device device, LocalDate start, LocalDate end) {
        return new MileageDto(null, device == null ? null : device.getId(), m.deviceId(),
                device == null ? m.deviceName() : device.getName(), date(m.startTime(), start), date(m.endTime(), end),
                decimal(m.drvingMileage()), decimal(m.startMileage()), decimal(m.endMileage()), m.plateColor());
    }

    private static MileageDto mileageDto(MileageRow r) {
        return new MileageDto(r.id(), r.deviceId(), r.terminalNo(), r.deviceName(), r.periodStart(), r.periodEnd(),
                r.distanceKm(), r.startMileageKm(), r.endMileageKm(), r.plateColor());
    }

    /** 5.3 POST /multi/list; mediaType 0 image, 1 video. */
    public Sourced<Page<MediaDto>> media(long tenantId, Instant from, Instant to, List<Long> deviceIds, int mediaType,
                                         int pageNumber, int pageSize) {
        checkRange(from, to);
        if (mediaType != 0 && mediaType != 1) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "mediaType must be 0 (image) or 1 (video)");
        }
        List<Device> selected = targets.resolveOrAll(tenantId, deviceIds, properties.maxQueryDevices());
        List<Long> ids = selected.stream().map(Device::getId).toList();
        Map<String, Device> byTerminal = byTerminal(selected);
        VendorResult<List<VendorDtos.MediaItem>> result = byTerminal.isEmpty() ? VendorResult.notLinked()
                : vendor.post(tenantId, "/multi/list", query(from, to, pageNumber, pageSize, byTerminal, mediaType), MEDIA);
        PageRequest page = PageRequest.of(pageNumber - 1, pageSize);
        long total = result.total() == null ? 0 : result.total();
        return vendorFirst.read(result, List::isEmpty,
                data -> new PageImpl<>(data.stream().map(m -> storeMedia(tenantId, m, byTerminal, mediaType)).toList(),
                        page, Math.max(total, data.size())),
                data -> new PageImpl<>(data.stream().map(m -> mediaDto(m, byTerminal.get(m.deviceId()), mediaType)).toList(),
                        page, Math.max(total, data.size())),
                () -> {
                    Page<MediaDto> local = reports.media(tenantId, ids, mediaType, from, to, pageNumber, pageSize)
                            .map(ReportService::mediaDto);
                    return Local.of(local, local.isEmpty(), null);
                });
    }

    private MediaDto storeMedia(long tenantId, VendorDtos.MediaItem m, Map<String, Device> byTerminal, int requestedType) {
        Device device = m.deviceId() == null ? null : byTerminal.get(m.deviceId());
        if (device == null || m.filePath() == null || m.filePath().isBlank() || m.filePath().length() > 500) {
            return mediaDto(m, device, requestedType);
        }
        int type = m.mediaType() == null ? requestedType : m.mediaType();
        reports.upsertMedia(tenantId, device.getId(), m.channel(), type, m.multiType(), m.operatorUser(),
                times.parse(m.operatorTime()), m.lat(), m.lon(), times.parse(m.startTime()), times.parse(m.endTime()),
                m.filePath(), m.previewPath());
        return mediaDto(m, device, requestedType);
    }

    private MediaDto mediaDto(VendorDtos.MediaItem m, Device device, int requestedType) {
        return new MediaDto(null, device == null ? null : device.getId(), m.deviceId(),
                device == null ? m.deviceName() : device.getName(), m.channel(),
                m.mediaType() == null ? requestedType : m.mediaType(), m.multiType(), m.operatorUser(),
                times.parse(m.operatorTime()), m.lat(), m.lon(), times.parse(m.startTime()), times.parse(m.endTime()),
                m.filePath(), m.previewPath());
    }

    private static MediaDto mediaDto(MediaRow r) {
        return new MediaDto(r.id(), r.deviceId(), r.terminalNo(), r.deviceName(), r.channel(), r.mediaType(),
                r.triggerType(), r.operatorUser(), r.capturedAt(), r.lat(), r.lon(), r.startTime(), r.endTime(),
                r.filePath(), r.previewUrl());
    }

    // ---- shared -------------------------------------------------------------------------------------

    /** Only devices linked to the vendor are sent; the others are served from local data. */
    private static Map<String, Device> byTerminal(List<Device> selected) {
        return DeviceTargets.linked(selected).stream()
                .collect(Collectors.toMap(Device::getTerminalNo, Function.identity(), (a, b) -> a));
    }

    private VendorDtos.ReportQuery query(Instant from, Instant to, int pageNumber, int pageSize,
                                         Map<String, Device> byTerminal, Integer type) {
        return new VendorDtos.ReportQuery(times.format(from), times.format(to), pageNumber, pageSize,
                List.copyOf(byTerminal.keySet()), 1, type);
    }

    static void checkRange(Instant from, Instant to) {
        if (!from.isBefore(to)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "from must be before to");
        }
        if (from.plus(MAX_RANGE).isBefore(to)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The time range may not exceed 31 days");
        }
    }

    /** Vendor durations such as "0s", "5m 3s", "1h2m", "2d 3h" in seconds; null when not recognized. */
    static Integer seconds(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher m = DURATION_PART.matcher(text);
        long total = 0;
        int matched = 0;
        while (m.find()) {
            long n = Long.parseLong(m.group(1));
            char unit = Character.toLowerCase(m.group(2).charAt(0));
            boolean minutes = unit == 'm' && !m.group(2).toLowerCase().startsWith("ms");
            total += switch (unit) {
                case 'd' -> n * 86_400;
                case 'h' -> n * 3_600;
                case 's' -> n;
                default -> minutes ? n * 60 : 0;
            };
            matched += m.group().length();
        }
        String compact = text.replaceAll("\\s", "");
        return matched == 0 || total > Integer.MAX_VALUE || matched < compact.length() ? null : (int) total;
    }

    static BigDecimal decimal(String value) {
        try {
            return value == null || value.isBlank() ? null : new BigDecimal(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate date(String value, LocalDate fallback) {
        if (value == null || value.length() < 10) {
            return fallback;
        }
        try {
            return LocalDate.parse(value.substring(0, 10));
        } catch (DateTimeParseException e) {
            return fallback;
        }
    }
}
