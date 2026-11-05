package com.safefare.fleet.geofence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceGroup;
import com.safefare.fleet.asset.DeviceGroupRepository;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.geofence.GeofenceRepository.Binding;
import com.safefare.fleet.geofence.GeofenceRepository.Point;
import com.safefare.fleet.geofence.GeofenceRepository.Row;
import com.safefare.fleet.geofence.GeofenceRepository.Values;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.dto.VendorDtos;
import com.safefare.fleet.voice.VoiceService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Electronic fences (10.1-10.5). A fence is an AREA (vendor pathType 0, at least 3 points, rules 3 area
 * detection / 14 area overspeed) or a LINE (pathType 1, at least 2 points, rules 1 line overspeed / 2 line
 * offset / 5 complete itinerary). Bindings and broadcast voices use local ids and are translated to vendor
 * ids. 10.3 returns no id, so the new fence is found by listing (10.1) and read in full (10.2).
 */
@Service
public class GeofenceService {

    public enum Shape {
        AREA(0, Set.of(3, 14), 3), LINE(1, Set.of(1, 2, 5), 2);

        final int pathType;
        final Set<Integer> rules;
        final int minPoints;

        Shape(int pathType, Set<Integer> rules, int minPoints) {
            this.pathType = pathType;
            this.rules = rules;
            this.minPoints = minPoints;
        }

        static Shape of(Integer pathType) {
            return pathType != null && pathType == 1 ? LINE : AREA;
        }
    }

    public enum BindType { GROUP, DEVICE }

    public enum BroadcastMode {
        TTS(8), VOICE(32);

        final int displayUsage;

        BroadcastMode(int displayUsage) {
            this.displayUsage = displayUsage;
        }
    }

    public record PointDto(@NotNull @Min(-90) @Max(90) Double lat, @NotNull @Min(-180) @Max(180) Double lon) {
    }

    /** Area overspeed (rule 14): timeRange "HH:mm:ss-HH:mm:ss", speed limit in km/h. */
    public record SpeedLimitDto(@Pattern(regexp = "^(\\d{2}:\\d{2}:\\d{2}-\\d{2}:\\d{2}:\\d{2})?$") String timeRange,
                                @NotNull @Min(1) @Max(300) Integer speedLimitKmh) {
    }

    /** {@code voiceId} is a local voice id (GET /voices/fence) and is required for VOICE; text for TTS. */
    public record BroadcastDto(@NotNull Integer ruleType, @NotNull BroadcastMode mode, @Size(max = 200) String text,
                               Long voiceId, Long vendorVoiceId, @NotNull @Min(1) @Max(10) Integer playCount) {
    }

    public record GeofenceRequest(@NotBlank @Size(max = 150) String name,
                                  @NotNull Shape shape,
                                  @NotEmpty List<Integer> ruleTypes,
                                  @Min(0) @Max(1) Integer ruleParam,
                                  @Min(1) @Max(300) Integer maxSpeed,
                                  @Valid SpeedLimitDto speedLimit,
                                  @Min(0) @Max(5) Integer colorIndex,
                                  @Min(0) @Max(9) Integer areaType,
                                  @NotEmpty @Size(max = 500) List<@Valid PointDto> points,
                                  BindType bindType,
                                  List<Long> bindIds,
                                  @Min(0) @Max(100) Integer threshold,
                                  List<@Valid BroadcastDto> broadcasts) {
    }

    public record GeofenceDto(Long id, Long vendorPathId, String name, Shape shape, List<Integer> ruleTypes,
                              Integer ruleParam, Integer maxSpeed, SpeedLimitDto speedLimit, String color,
                              int areaType, List<PointDto> points, BindType bindType, List<Long> bindIds,
                              String vendorSelectIds, Integer threshold, List<BroadcastDto> broadcasts,
                              Boolean global, Instant syncedAt) {
    }

    /** Vendor colour palette for writes (10.3 "color" index); reads return the hex value. */
    static final List<String> PALETTE = List.of("#1e90ff", "#00BCD4", "#43CF7C", "#F44336", "#FF9800", "#FFEB3B");

    private static final TypeReference<List<VendorDtos.Path>> PATHS = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.Path> PATH = new TypeReference<>() { };
    private static final TypeReference<Object> NONE = new TypeReference<>() { };

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final GeofenceRepository fences;
    private final DeviceGroupRepository groups;
    private final DeviceRepository devices;
    private final VoiceService voices;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public GeofenceService(VendorClient vendor, VendorFirst vendorFirst, GeofenceRepository fences,
                           DeviceGroupRepository groups, DeviceRepository devices, VoiceService voices,
                           TransactionTemplate tx, AuditService audit, ObjectMapper mapper) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.fences = fences;
        this.groups = groups;
        this.devices = devices;
        this.voices = voices;
        this.tx = tx;
        this.audit = audit;
        this.mapper = mapper;
    }

    /** 10.1 GET /path/list. An unfiltered list is complete, so fences missing from it are soft-deleted. */
    public Sourced<List<GeofenceDto>> list(long tenantId, Shape shape, String name) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("queryType", shape == null ? 0 : shape == Shape.AREA ? 1 : 2);
        if (name != null && !name.isBlank()) {
            query.put("name", name.trim());
        }
        VendorResult<List<VendorDtos.Path>> result = vendor.get(tenantId, "/path/list", query, PATHS);
        boolean complete = shape == null && (name == null || name.isBlank());
        String like = name == null || name.isBlank() ? null : name.trim();
        return vendorFirst.read(result, List::isEmpty,
                data -> {
                    Set<Long> seen = new HashSet<>();
                    data.stream().filter(p -> p.pathId() != null).forEach(p -> {
                        seen.add(p.pathId());
                        store(tenantId, null, p);
                    });
                    if (complete) {
                        fences.softDeleteMissing(tenantId, seen);
                    }
                    return fences.findActive(tenantId, shape == null ? null : shape.name(), like).stream()
                            .filter(r -> r.vendorPathId() != null && seen.contains(r.vendorPathId()))
                            .map(r -> dto(tenantId, r)).toList();
                },
                data -> data.stream().map(p -> unsaved(tenantId, p)).toList(),
                () -> {
                    List<GeofenceDto> local = fences.findActive(tenantId, shape == null ? null : shape.name(), like)
                            .stream().map(r -> dto(tenantId, r)).toList();
                    return Local.of(local, local.isEmpty(), null);
                });
    }

    /** 10.2 GET /path/one (includes bindings and broadcasts). */
    public Sourced<GeofenceDto> get(long tenantId, long id) {
        Row local = load(tenantId, id);
        VendorResult<VendorDtos.Path> result = local.vendorPathId() == null ? VendorResult.notLinked()
                : vendor.get(tenantId, "/path/one", Map.of("id", local.vendorPathId()), PATH);
        return vendorFirst.read(result, p -> p.pathId() == null,
                p -> dto(tenantId, fences.findActive(tenantId, store(tenantId, null, p)).orElseThrow()),
                p -> unsaved(tenantId, p),
                () -> Local.of(dto(tenantId, local), false, local.syncedAt()));
    }

    /** 10.3 POST /path/add. */
    public GeofenceDto create(AuthPrincipal actor, GeofenceRequest req) {
        long tenantId = actor.tenantId();
        VendorDtos.PathWrite body = write(tenantId, null, req);
        VendorFirst.requireWriteSuccess(vendor.post(tenantId, "/path/add", body, NONE));
        VendorResult<List<VendorDtos.Path>> listed = vendor.get(tenantId, "/path/list",
                Map.of("queryType", req.shape() == Shape.AREA ? 1 : 2, "name", req.name().trim()), PATHS);
        VendorDtos.Path created = listed.isSuccess() && listed.data() != null ? listed.data().stream()
                .filter(p -> p.pathId() != null && req.name().trim().equals(p.pathName())
                        && !fences.existsVendorId(tenantId, p.pathId()))
                .max((a, b) -> Long.compare(a.pathId(), b.pathId())).orElse(null) : null;
        if (created == null) {
            audit.record(tenantId, actor.userId(), "GEOFENCE_CREATE", "GEOFENCE", null, null, Map.of("name", req.name()));
            throw new ApiException(ErrorCode.VENDOR_OUTCOME_UNKNOWN,
                    "The vendor accepted the fence but it could not be found yet; list the fences before retrying");
        }
        VendorResult<VendorDtos.Path> full = vendor.get(tenantId, "/path/one", Map.of("id", created.pathId()), PATH);
        VendorDtos.Path stored = full.isSuccess() && full.data() != null && full.data().pathId() != null ? full.data() : created;
        return tx.execute(s -> {
            long id = store(tenantId, actor.userId(), stored);
            if (stored == created) {
                fences.replaceBindings(id, bindings(req));
            }
            audit.record(tenantId, actor.userId(), "GEOFENCE_CREATE", "GEOFENCE", id, null,
                    Map.of("name", req.name(), "vendorPathId", created.pathId()));
            return dto(tenantId, fences.findActive(tenantId, id).orElseThrow());
        });
    }

    /** 10.4 POST /path/modify, then 10.2 to store the vendor's state. */
    public GeofenceDto update(AuthPrincipal actor, long id, GeofenceRequest req) {
        long tenantId = actor.tenantId();
        Row local = load(tenantId, id);
        if (local.vendorPathId() == null) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "This fence is not linked to the vendor; no change was made");
        }
        VendorFirst.requireWriteSuccess(vendor.post(tenantId, "/path/modify", write(tenantId, local.vendorPathId(), req), NONE));
        VendorResult<VendorDtos.Path> full = vendor.get(tenantId, "/path/one", Map.of("id", local.vendorPathId()), PATH);
        return tx.execute(s -> {
            if (full.isSuccess() && full.data() != null && full.data().pathId() != null) {
                store(tenantId, null, full.data());
            } else {
                VendorDtos.PathWrite w = write(tenantId, local.vendorPathId(), req);
                fences.upsert(tenantId, null, new Values(local.vendorPathId(), w.pathName(), req.shape().name(),
                        PALETTE.get(req.colorIndex() == null ? 0 : req.colorIndex()), w.areaType().shortValue(),
                        w.ruleType(), small(w.param()), w.maxSpeed(), json(w.paramText()), small(w.selectType()),
                        w.selectIds(), small(w.threshold()), json(w.issued()), null, null));
                fences.replacePoints(id, req.points().stream().map(p -> new Point(p.lat(), p.lon())).toList());
                fences.replaceBindings(id, bindings(req));
            }
            audit.record(tenantId, actor.userId(), "GEOFENCE_UPDATE", "GEOFENCE", id, Map.of("name", local.name()),
                    Map.of("name", req.name()));
            return dto(tenantId, fences.findActive(tenantId, id).orElseThrow());
        });
    }

    /** 10.5 GET /path/remove. */
    public void delete(AuthPrincipal actor, long id) {
        long tenantId = actor.tenantId();
        Row local = load(tenantId, id);
        if (local.vendorPathId() != null) {
            VendorFirst.requireWriteSuccess(vendor.get(tenantId, "/path/remove", Map.of("ids", local.vendorPathId()), NONE));
        }
        tx.executeWithoutResult(s -> {
            fences.softDelete(tenantId, id);
            audit.record(tenantId, actor.userId(), "GEOFENCE_DELETE", "GEOFENCE", id,
                    Map.of("name", local.name(), "vendorPathId", String.valueOf(local.vendorPathId())), null);
        });
    }

    private Row load(long tenantId, long id) {
        return fences.findActive(tenantId, id).orElseThrow(() -> ApiException.notFound("Geofence"));
    }

    // ---- request -> vendor ------------------------------------------------------------------------------

    /** Validates the documented rule combinations and translates local ids to vendor ids. */
    private VendorDtos.PathWrite write(long tenantId, Long pathId, GeofenceRequest req) {
        Shape shape = req.shape();
        Set<Integer> rules = new TreeSet<>(req.ruleTypes());
        if (!shape.rules.containsAll(rules)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, shape + " fences support ruleTypes " + shape.rules);
        }
        if (req.points().size() < shape.minPoints) {
            throw new ApiException(ErrorCode.INVALID_VALUE, shape + " fences need at least " + shape.minPoints + " points");
        }
        require(rules.contains(3), req.ruleParam(), "ruleParam (0 no driving out, 1 no driving in) is required for rule 3");
        require(rules.contains(1), req.maxSpeed(), "maxSpeed is required for rule 1");
        require(rules.contains(14), req.speedLimit(), "speedLimit is required for rule 14");
        require(rules.contains(5), req.threshold(), "threshold is required for rule 5");
        if ((req.bindType() == null) != (req.bindIds() == null || req.bindIds().isEmpty())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "bindType and bindIds must be given together");
        }
        List<VendorDtos.Broadcast> issued = new ArrayList<>();
        for (BroadcastDto b : req.broadcasts() == null ? List.<BroadcastDto>of() : req.broadcasts()) {
            if (!rules.contains(b.ruleType())) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "A broadcast ruleType must be one of the fence ruleTypes");
            }
            Long vendorVoiceId = null;
            if (b.mode() == BroadcastMode.VOICE) {
                if (b.voiceId() == null) {
                    throw new ApiException(ErrorCode.INVALID_VALUE, "voiceId is required for VOICE broadcasts");
                }
                vendorVoiceId = voices.vendorVoiceId(tenantId, b.voiceId());
            } else if (b.text() == null || b.text().isBlank()) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "text is required for TTS broadcasts");
            }
            issued.add(new VendorDtos.Broadcast(b.ruleType(), b.mode() == BroadcastMode.TTS ? b.text().trim() : null,
                    b.mode().displayUsage, b.playCount(), vendorVoiceId));
        }
        String selectIds = req.bindType() == null ? null : vendorSelectIds(tenantId, req.bindType(), req.bindIds());
        VendorDtos.SpeedLimit limit = req.speedLimit() == null ? null : new VendorDtos.SpeedLimit(
                req.speedLimit().timeRange() == null ? "" : req.speedLimit().timeRange(),
                String.valueOf(req.speedLimit().speedLimitKmh()));
        return new VendorDtos.PathWrite(pathId, req.name().trim(), shape.pathType,
                rules.stream().map(String::valueOf).collect(Collectors.joining(",")),
                rules.contains(3) ? req.ruleParam() : null, rules.contains(1) ? req.maxSpeed() : null,
                rules.contains(14) ? limit : null, String.valueOf(req.colorIndex() == null ? 0 : req.colorIndex()),
                req.areaType() == null ? 0 : req.areaType(),
                req.points().stream().map(p -> new VendorDtos.PathPoint(null, null, p.lon(), p.lat())).toList(),
                req.bindType() == null ? null : req.bindType() == BindType.GROUP ? 0 : 1, selectIds,
                issued.isEmpty() ? null : issued, rules.contains(5) ? req.threshold() : null);
    }

    private String vendorSelectIds(long tenantId, BindType type, List<Long> localIds) {
        List<String> ids = new ArrayList<>();
        for (Long id : new LinkedHashSet<>(localIds)) {
            Long vendorId = type == BindType.GROUP
                    ? groups.findActive(tenantId, id).map(DeviceGroup::getVendorGroupId)
                    .orElseThrow(() -> ApiException.notFound("Group"))
                    : devices.findActive(tenantId, id).map(Device::getVendorVehicleId)
                    .orElseThrow(() -> ApiException.notFound("Device"));
            if (vendorId == null) {
                throw new ApiException(ErrorCode.INVALID_REFERENCE, type + " " + id + " is not linked to the vendor");
            }
            ids.add(String.valueOf(vendorId));
        }
        return String.join(",", ids);
    }

    private static List<Binding> bindings(GeofenceRequest req) {
        if (req.bindType() == null || req.bindIds() == null) {
            return List.of();
        }
        return req.bindIds().stream().distinct().map(id -> new Binding(req.bindType().name(), id)).toList();
    }

    private static void require(boolean needed, Object value, String message) {
        if (needed && value == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, message);
        }
    }

    // ---- vendor -> storage ------------------------------------------------------------------------------

    /** Upserts a vendor fence; points and bindings are replaced only when the vendor returned them. */
    private long store(long tenantId, Long createdBy, VendorDtos.Path p) {
        long id = fences.upsert(tenantId, createdBy, new Values(p.pathId(), p.pathName(), Shape.of(p.pathType()).name(),
                color(p.color()), p.areaType() == null || p.areaType() < 0 || p.areaType() > 9 ? null : p.areaType().shortValue(),
                p.ruleType(), small(p.param()), p.maxSpeed(), json(p.paramText()), small(p.selectType()), p.selectIds(),
                small(p.threshold()), p.issued() == null ? null : json(p.issued()),
                p.global() == null ? null : p.global() == 1, p.userId()));
        if (p.pointList() != null && !p.pointList().isEmpty()) {
            List<Point> points = p.pointList().stream()
                    .filter(pt -> pt.oriLat() != null && pt.oriLon() != null && Math.abs(pt.oriLat()) <= 90 && Math.abs(pt.oriLon()) <= 180)
                    .sorted((a, b) -> Integer.compare(a.pointId() == null ? 0 : a.pointId(), b.pointId() == null ? 0 : b.pointId()))
                    .map(pt -> new Point(pt.oriLat(), pt.oriLon())).toList();
            fences.replacePoints(id, points);
        }
        if (p.selectType() != null && p.selectIds() != null) {
            fences.replaceBindings(id, localBindings(tenantId, p.selectType(), p.selectIds()));
        }
        return id;
    }

    /** Vendor group / vehicle ids -> local bindings; ids not stored locally are skipped (kept in select_ids). */
    private List<Binding> localBindings(long tenantId, int selectType, String selectIds) {
        List<Binding> result = new ArrayList<>();
        for (String raw : selectIds.split(",")) {
            String s = raw.trim();
            if (!s.matches("\\d{1,18}")) {
                continue;
            }
            long vendorId = Long.parseLong(s);
            if (selectType == 0) {
                groups.findByTenantIdAndVendorGroupId(tenantId, vendorId).filter(g -> g.getDeletedAt() == null)
                        .ifPresent(g -> result.add(new Binding("GROUP", g.getId())));
            } else {
                devices.findByTenantIdAndVendorVehicleId(tenantId, vendorId).filter(d -> d.getDeletedAt() == null)
                        .ifPresent(d -> result.add(new Binding("DEVICE", d.getId())));
            }
        }
        return result;
    }

    // ---- mapping ----------------------------------------------------------------------------------------

    private GeofenceDto dto(long tenantId, Row r) {
        Shape shape = "LINE".equals(r.shapeType()) ? Shape.LINE : Shape.AREA;
        BindType bindType = r.bindings().isEmpty() ? (r.selectType() == null ? null : r.selectType() == 0 ? BindType.GROUP : BindType.DEVICE)
                : BindType.valueOf(r.bindings().get(0).targetType());
        List<VendorDtos.Broadcast> issued = read(r.issued(), new TypeReference<>() { });
        return new GeofenceDto(r.id(), r.vendorPathId(), r.name(), shape, rules(r.ruleTypes()),
                r.ruleParam() == null ? null : r.ruleParam().intValue(), r.maxSpeed(),
                speedLimit(read(r.paramText(), new TypeReference<VendorDtos.SpeedLimit>() { })), r.color(), r.areaType(),
                r.points().stream().map(p -> new PointDto(p.lat(), p.lon())).toList(), bindType,
                r.bindings().stream().map(Binding::targetId).toList(), r.selectIds(),
                r.threshold() == null ? null : r.threshold().intValue(),
                issued == null ? List.of() : issued.stream().map(b -> broadcast(tenantId, b)).toList(),
                r.global(), r.syncedAt());
    }

    /** displayUsage 32 is a custom voice (vendor voice id mapped to the local id when stored), 8 is TTS. */
    private BroadcastDto broadcast(long tenantId, VendorDtos.Broadcast b) {
        BroadcastMode mode = b.displayUsage() != null && b.displayUsage() == 32 ? BroadcastMode.VOICE : BroadcastMode.TTS;
        return new BroadcastDto(b.ruleType(), mode, b.text(), voices.localVoiceId(tenantId, b.voiceId()), b.voiceId(),
                b.playCount());
    }

    private GeofenceDto unsaved(long tenantId, VendorDtos.Path p) {
        return new GeofenceDto(null, p.pathId(), p.pathName(), Shape.of(p.pathType()), rules(p.ruleType()), p.param(),
                p.maxSpeed(), speedLimit(p.paramText()), color(p.color()), p.areaType() == null ? 0 : p.areaType(),
                p.pointList() == null ? List.of() : p.pointList().stream()
                        .filter(pt -> pt.oriLat() != null && pt.oriLon() != null)
                        .map(pt -> new PointDto(pt.oriLat(), pt.oriLon())).toList(),
                p.selectType() == null ? null : p.selectType() == 0 ? BindType.GROUP : BindType.DEVICE, List.of(),
                p.selectIds(), p.threshold(),
                p.issued() == null ? List.of() : p.issued().stream().map(b -> broadcast(tenantId, b)).toList(),
                p.global() == null ? null : p.global() == 1, null);
    }

    private static SpeedLimitDto speedLimit(VendorDtos.SpeedLimit s) {
        if (s == null || s.inSpeedLimit() == null || !s.inSpeedLimit().trim().matches("\\d{1,3}")) {
            return null;
        }
        return new SpeedLimitDto(s.timeRange(), Integer.valueOf(s.inSpeedLimit().trim()));
    }

    static List<Integer> rules(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(s -> s.matches("\\d{1,3}"))
                .map(Integer::valueOf).distinct().toList();
    }

    /** The vendor returns a hex colour on reads; a palette index is mapped to its hex value. */
    static String color(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        if (v.matches("[0-5]")) {
            return PALETTE.get(Integer.parseInt(v));
        }
        return v.matches("#[0-9A-Fa-f]{6}") ? v.toLowerCase(Locale.ROOT) : null;
    }

    private static Short small(Integer value) {
        return value == null ? null : value.shortValue();
    }

    private String json(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private <T> T read(String json, TypeReference<T> type) {
        if (json == null) {
            return null;
        }
        try {
            return mapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
