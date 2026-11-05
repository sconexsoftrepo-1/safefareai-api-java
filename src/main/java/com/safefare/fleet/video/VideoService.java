package com.safefare.fleet.video;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceTargets;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorCredentialResolver;
import com.safefare.fleet.vendor.VendorCredentials;
import com.safefare.fleet.vendor.VendorErrors;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorProperties;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorTimes;
import com.safefare.fleet.vendor.dto.VendorDtos;
import com.safefare.fleet.video.VideoRepository.ExportRow;
import com.safefare.fleet.video.VideoRepository.FileRow;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Video: 4.1 recordings on the terminal, 4.4 / 4.5 FTP upload of a recording, 4.6 recording calendar and
 * 4.7 the temporary token for the vendor's audio/video SDK (live view and playback, 4.2 / 4.3). The token
 * is short-lived and never stored.
 */
@Service
public class VideoService {

    public record RecordingDto(Long id, long deviceId, short channel, Instant beginTime, Instant endTime, short dataType,
                               short streamType, BigDecimal fileSizeMb) {
    }

    public record ExportRequest(@NotNull Long deviceId,
                                @NotNull @Min(1) @Max(16) Integer channel,
                                @NotNull Instant from,
                                @NotNull Instant to,
                                @Min(0) @Max(2) Integer dataType,
                                @Min(1) @Max(2) Integer streamType) {
    }

    public record ExportDto(long id, long deviceId, short channel, Instant startTime, Instant endTime, short dataType,
                            short streamType, String status, Short vendorStatus, String url, String error,
                            Instant createdAt, Instant readyAt, Instant checkedAt) {
    }

    public record SdkTokenDto(String token, Instant createdAt, Instant expiresAt) {
    }

    /**
     * Vendor 4.2 / 4.3: browser pages for embedding live and playback video in an iframe, with a fresh SDK token.
     * terminalNo and cameraCount are set when a device was given.
     */
    public record EmbedDto(String demoUrl, String docUrl, SdkTokenDto token, Long deviceId, String terminalNo,
                           Short cameraCount) {
    }

    private static final TypeReference<VendorDtos.RecordList> RECORDS = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.FtpUploadTicket> TICKET = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.UploadResult> UPLOAD = new TypeReference<>() { };
    private static final TypeReference<String> TEXT = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.AvSdkToken> TOKEN = new TypeReference<>() { };
    /** The vendor documents a five-minute validity. */
    private static final long TOKEN_TTL_SECONDS = 300;

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final VideoRepository video;
    private final DeviceTargets targets;
    private final VendorTimes times;
    private final VendorProperties properties;
    private final AuditService audit;
    private final VendorCredentialResolver credentials;

    public VideoService(VendorClient vendor, VendorFirst vendorFirst, VideoRepository video, DeviceTargets targets,
                        VendorTimes times, VendorProperties properties, AuditService audit,
                        VendorCredentialResolver credentials) {
        this.credentials = credentials;
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.video = video;
        this.targets = targets;
        this.times = times;
        this.properties = properties;
        this.audit = audit;
    }

    /** 4.1 POST /video/devRecordQuery (by device ID). channel null queries all channels. */
    public Sourced<List<RecordingDto>> recordings(long tenantId, long deviceId, Instant from, Instant to, Integer channel) {
        checkRange(from, to);
        Device device = targets.one(tenantId, deviceId);
        VendorResult<VendorDtos.RecordList> result = device.getVendorVehicleId() == null ? VendorResult.notLinked()
                : vendor.post(tenantId, "/video/devRecordQuery",
                new VendorDtos.RecordQuery(times.format(from), times.format(to), 1, device.getTerminalNo(),
                        channel == null ? 0 : channel), RECORDS);
        return vendorFirst.read(result, r -> r.listFile() == null || r.listFile().isEmpty(),
                r -> {
                    List<RecordingDto> out = new ArrayList<>();
                    for (VendorDtos.RecordFile f : r.listFile()) {
                        RecordingDto dto = recording(deviceId, f);
                        if (dto != null) {
                            video.upsertFile(tenantId, deviceId, dto.channel(), dto.beginTime(), dto.endTime(),
                                    dto.dataType(), dto.streamType(), dto.fileSizeMb());
                            out.add(dto);
                        }
                    }
                    return out;
                },
                r -> r.listFile().stream().map(f -> recording(deviceId, f)).filter(d -> d != null).toList(),
                () -> {
                    List<RecordingDto> local = video.files(tenantId, deviceId, channel, from, to).stream()
                            .map(VideoService::recording).toList();
                    return Local.of(local, local.isEmpty(), null);
                });
    }

    /** 4.6 GET /video/monthlyCalendar: days of the month with recordings. Fallback: days of stored files. */
    public Sourced<List<Integer>> calendar(long tenantId, long deviceId, YearMonth month) {
        Device device = targets.one(tenantId, deviceId);
        VendorResult<String> result = device.getVendorVehicleId() == null ? VendorResult.notLinked()
                : vendor.get(tenantId, "/video/monthlyCalendar",
                Map.of("terminalNo", device.getTerminalNo(), "yearMonth", month.toString()), TEXT);
        if (result.isSuccess()) {
            List<Integer> days = days(result.data());
            return Sourced.of(days, days.isEmpty() ? DataSourceInfo.vendorEmpty() : DataSourceInfo.vendor(false));
        }
        if (!result.status().fallbackAllowed()) {
            throw VendorErrors.forRead(result);
        }
        ZoneId zone = times.zone();
        Instant from = month.atDay(1).atStartOfDay(zone).toInstant();
        Instant to = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant();
        TreeSet<Integer> days = new TreeSet<>();
        for (FileRow f : video.files(tenantId, deviceId, null, from, to)) {
            days.add(f.beginTime().atZone(zone).getDayOfMonth());
        }
        return Sourced.of(List.copyOf(days), DataSourceInfo.local(result.status().fallbackReason(), null));
    }

    /** 4.4 POST /video/devFtpUpload: asks the terminal to upload a recording; tracked by the vendor uuid. */
    public ExportDto requestExport(AuthPrincipal actor, ExportRequest req) {
        long tenantId = actor.tenantId();
        checkRange(req.from(), req.to());
        Device device = targets.one(tenantId, req.deviceId());
        if (device.getVendorVehicleId() == null) {
            throw VendorErrors.forWrite(VendorResult.notLinked());
        }
        short dataType = req.dataType() == null ? 0 : req.dataType().shortValue();
        short streamType = req.streamType() == null ? 1 : req.streamType().shortValue();
        VendorDtos.FtpUploadTicket ticket = VendorFirst.requireWriteSuccess(vendor.post(tenantId, "/video/devFtpUpload",
                new VendorDtos.FtpUpload(times.format(req.from()), times.format(req.to()), 1, device.getTerminalNo(),
                        req.channel(), (int) dataType, (int) streamType), TICKET));
        if (ticket == null || ticket.uuid() == null || ticket.uuid().isBlank() || ticket.uuid().length() > 64) {
            throw new ApiException(ErrorCode.VENDOR_RESPONSE_INVALID);
        }
        long id = video.insertExport(tenantId, device.getId(), actor.userId(), req.channel().shortValue(), req.from(),
                req.to(), dataType, streamType, ticket.uuid());
        audit.record(tenantId, actor.userId(), "VIDEO_EXPORT_REQUEST", "VIDEO_EXPORT", id, null,
                Map.of("deviceId", device.getId(), "channel", req.channel()));
        return dto(video.findExport(tenantId, id).orElseThrow());
    }

    /** 4.5 GET /cmd/getUploadResult for an open job, then the stored job. */
    public Sourced<ExportDto> export(long tenantId, long id) {
        ExportRow job = video.findExport(tenantId, id).orElseThrow(() -> ApiException.notFound("Video export"));
        if (job.vendorUuid() == null || !"UPLOADING".equals(job.status()) && !"REQUESTED".equals(job.status())) {
            return Sourced.of(dto(job), DataSourceInfo.local(null, job.checkedAt()));
        }
        VendorResult<VendorDtos.UploadResult> result = vendor.get(tenantId, "/cmd/getUploadResult",
                Map.of("uuid", job.vendorUuid()), UPLOAD);
        return vendorFirst.read(result, r -> r.status() == null,
                r -> {
                    switch (r.status()) {
                        case 0 -> video.updateExport(tenantId, id, "READY", (short) 0, r.url(), null);
                        case 1 -> video.updateExport(tenantId, id, "FAILED", (short) 1, null, "Upload failed");
                        case 3 -> video.updateExport(tenantId, id, "FAILED", (short) 3, null, "No upload record found");
                        default -> video.updateExport(tenantId, id, "UPLOADING", r.status().shortValue(), null, null);
                    }
                    return dto(video.findExport(tenantId, id).orElseThrow());
                },
                r -> dto(job),
                () -> Local.of(dto(job), false, job.checkedAt()));
    }

    public Page<ExportDto> exports(long tenantId, Long deviceId, int pageNumber, int pageSize) {
        return video.exports(tenantId, deviceId, pageNumber, pageSize).map(VideoService::dto);
    }

    /** 4.7 GET /video/getAvSdkTempTk. Pass-through only: the token is a credential and is never stored. */
    public SdkTokenDto sdkToken(AuthPrincipal actor) {
        VendorDtos.AvSdkToken t = VendorFirst.requireWriteSuccess(
                vendor.get(actor.tenantId(), "/video/getAvSdkTempTk", Map.of(), TOKEN));
        if (t == null || t.tempTk() == null) {
            throw new ApiException(ErrorCode.VENDOR_RESPONSE_INVALID);
        }
        Instant created = times.parse(t.createTime());
        Instant base = created == null ? Instant.now() : created;
        return new SdkTokenDto(t.tempTk(), created, base.plusSeconds(TOKEN_TTL_SECONDS));
    }

    /** 4.2 /#/videoapi/demo/doc and 4.3 /#/videoapi/demo on the vendor web host, plus a 4.7 token. */
    public EmbedDto embed(AuthPrincipal actor, Long deviceId) {
        Device device = deviceId == null ? null : targets.one(actor.tenantId(), deviceId);
        String base = credentials.resolve(actor.tenantId()).map(VendorCredentials::baseUrl)
                .orElseThrow(() -> new ApiException(ErrorCode.VENDOR_NOT_CONFIGURED));
        String host = base.replaceAll("/+$", "").replaceAll("/api$", "");
        return new EmbedDto(host + "/#/videoapi/demo", host + "/#/videoapi/demo/doc", sdkToken(actor),
                device == null ? null : device.getId(), device == null ? null : device.getTerminalNo(),
                device == null ? null : device.getCameraCount());
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private void checkRange(Instant from, Instant to) {
        if (!from.isBefore(to)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "from must be before to");
        }
        if (from.plus(properties.maxTrackRange()).isBefore(to)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The time range may not exceed " + properties.maxTrackRange().toDays() + " days");
        }
    }

    private RecordingDto recording(long deviceId, VendorDtos.RecordFile f) {
        Instant begin = times.parse(f.begintime());
        Instant end = times.parse(f.endtime());
        if (f.channel() == null || begin == null || end == null || end.isBefore(begin)) {
            return null;
        }
        return new RecordingDto(null, deviceId, f.channel().shortValue(), begin, end,
                (short) (f.datatype() == null ? 0 : f.datatype()), (short) (f.codetype() == null ? 1 : f.codetype()),
                f.fireSize() == null ? null : BigDecimal.valueOf(f.fireSize()));
    }

    private static RecordingDto recording(FileRow r) {
        return new RecordingDto(r.id(), r.deviceId(), r.channel(), r.beginTime(), r.endTime(), r.dataType(),
                r.streamType(), r.fileSizeMb());
    }

    /** "4,20,21" -> [4, 20, 21]; empty means no recordings. */
    static List<Integer> days(String value) {
        TreeSet<Integer> days = new TreeSet<>();
        if (value != null) {
            for (String part : value.split(",")) {
                String p = part.trim();
                if (p.matches("\\d{1,2}")) {
                    int d = Integer.parseInt(p);
                    if (d >= 1 && d <= 31) {
                        days.add(d);
                    }
                }
            }
        }
        return List.copyOf(days);
    }

    private static ExportDto dto(ExportRow r) {
        return new ExportDto(r.id(), r.deviceId(), r.channel(), r.startTime(), r.endTime(), r.dataType(), r.streamType(),
                r.status(), r.vendorStatus(), r.vendorUrl(), r.error(), r.createdAt(), r.readyAt(), r.checkedAt());
    }
}
