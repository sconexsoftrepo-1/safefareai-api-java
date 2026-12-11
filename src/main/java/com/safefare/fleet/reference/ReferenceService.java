package com.safefare.fleet.reference;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Shared reference data synchronized from the vendor: 1.6 device models and protocols, 1.7 object types,
 * 5.7 alarm types. Read-only through the API except the locally managed alarm-type attributes.
 */
@Service
public class ReferenceService {

    public record ProtocolDto(short code, String name) {
    }

    public record DeviceModelDto(Integer id, String name, List<ProtocolDto> protocols) {
    }

    public record ObjectTypeDto(Integer id, String name, short category) {
    }

    public record AlarmTypeDto(Integer id, String code, String label, short category, short defaultSeverity,
                               @io.swagger.v3.oas.annotations.media.Schema(description = "Name of defaultSeverity: 1 CRITICAL, 2 MODERATE, 3 GENERAL, 4 NOTICE",
                                       allowableValues = {"CRITICAL", "MODERATE", "GENERAL", "NOTICE"}) String severityName,
                               boolean active) {

        /** severityName is derived from defaultSeverity. */
        public AlarmTypeDto(Integer id, String code, String label, short category, short defaultSeverity, boolean active) {
            this(id, code, label, category, defaultSeverity, Severity.name(defaultSeverity), active);
        }

        static AlarmTypeDto of(AlarmType a) {
            return new AlarmTypeDto(a.getId(), a.getCode(), a.getLabel(), a.getCategory(), a.getDefaultSeverity(), a.isActive());
        }
    }

    private static final TypeReference<List<VendorDtos.TerminalType>> TERMINAL_TYPES = new TypeReference<>() { };
    private static final TypeReference<List<VendorDtos.ObjectType>> OBJECT_TYPES = new TypeReference<>() { };
    private static final TypeReference<List<VendorDtos.AlarmType>> ALARM_TYPES = new TypeReference<>() { };
    private static final int MAX_CODE = 40;
    private static final int MAX_LABEL = 120;
    private static final int MAX_NAME = 60;

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final ProtocolRepository protocols;
    private final DeviceModelRepository models;
    private final ObjectTypeRepository objectTypes;
    private final AlarmTypeRepository alarmTypes;
    private final AuditService audit;

    public ReferenceService(VendorClient vendor, VendorFirst vendorFirst, ProtocolRepository protocols,
                            DeviceModelRepository models, ObjectTypeRepository objectTypes,
                            AlarmTypeRepository alarmTypes, AuditService audit) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.protocols = protocols;
        this.models = models;
        this.objectTypes = objectTypes;
        this.alarmTypes = alarmTypes;
        this.audit = audit;
    }

    /** Local only: protocols arrive through 1.6. */
    @Transactional(readOnly = true)
    public List<ProtocolDto> protocols() {
        return protocols.findAll().stream()
                .sorted(Comparator.comparing(Protocol::getCode))
                .map(p -> new ProtocolDto(p.getCode(), p.getName())).toList();
    }

    public Sourced<List<DeviceModelDto>> deviceModels(long tenantId) {
        VendorResult<List<VendorDtos.TerminalType>> result =
                vendor.get(tenantId, "/vehicle/getTerminalType", Map.of(), TERMINAL_TYPES);
        return vendorFirst.read(result, List::isEmpty,
                data -> {
                    upsertModels(data);
                    return localModels();
                },
                data -> data.stream().filter(t -> t.name() != null)
                        .map(t -> new DeviceModelDto(null, t.name(), t.protocols() == null ? List.of()
                                : t.protocols().stream().filter(p -> p.key() != null)
                                .map(p -> new ProtocolDto(p.key().shortValue(), p.value())).toList()))
                        .toList(),
                () -> {
                    List<DeviceModelDto> local = localModels();
                    return Local.of(local, local.isEmpty(), null);
                });
    }

    /** 1.7 by category; when no category is given each of the four categories is fetched so it can be stored. */
    public Sourced<List<ObjectTypeDto>> objectTypes(long tenantId, Short category) {
        List<Short> categories = category == null ? List.of((short) 1, (short) 2, (short) 3, (short) 4) : List.of(category);
        Map<Short, List<VendorDtos.ObjectType>> byCategory = new HashMap<>();
        VendorResult<Map<Short, List<VendorDtos.ObjectType>>> combined = null;
        for (Short c : categories) {
            VendorResult<List<VendorDtos.ObjectType>> r =
                    vendor.get(tenantId, "/vehicle/getDeviceType", Map.of("type", c), OBJECT_TYPES);
            if (!r.isSuccess()) {
                combined = VendorResult.failure(r.status(), r.httpStatus(), r.vendorCode(), r.vendorMessage(), r.maybeSent());
                break;
            }
            byCategory.put(c, r.data() == null ? List.of() : r.data());
        }
        if (combined == null) {
            combined = VendorResult.success(byCategory, null);
        }
        Function<Map<Short, List<VendorDtos.ObjectType>>, List<ObjectTypeDto>> mapOnly = data -> data.entrySet().stream()
                .flatMap(e -> e.getValue().stream().filter(o -> o.id() != null)
                        .map(o -> new ObjectTypeDto(o.id(), truncate(o.en(), MAX_NAME), e.getKey())))
                .sorted(Comparator.comparing(ObjectTypeDto::category).thenComparing(ObjectTypeDto::name, Comparator.nullsLast(String::compareTo)))
                .toList();
        return vendorFirst.read(combined, data -> data.values().stream().allMatch(List::isEmpty),
                data -> {
                    data.forEach(this::upsertObjectTypes);
                    return localObjectTypes(category);
                },
                mapOnly,
                () -> {
                    List<ObjectTypeDto> local = localObjectTypes(category);
                    return Local.of(local, local.isEmpty(), null);
                });
    }

    /**
     * As {@link #alarmTypes(long, Short, Boolean)}, keeping only the types whose defaultSeverity is in
     * {@code severities} (1-4; null or empty = all severities).
     */
    public Sourced<List<AlarmTypeDto>> alarmTypes(long tenantId, Short category, Boolean active, List<Short> severities) {
        if (severities == null || severities.isEmpty()) {
            return alarmTypes(tenantId, category, active);
        }
        if (severities.stream().anyMatch(s -> s == null || s < 1 || s > 4)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "severity must be between 1 and 4");
        }
        Set<Short> wanted = new HashSet<>(severities);
        Sourced<List<AlarmTypeDto>> all = alarmTypes(tenantId, category, active);
        List<AlarmTypeDto> kept = all.data().stream().filter(t -> wanted.contains(t.defaultSeverity())).toList();
        return new Sourced<>(kept, (long) kept.size(), all.info());
    }

    /** 5.7 with type 0 (all); category and active filters are applied to the stored rows. */
    public Sourced<List<AlarmTypeDto>> alarmTypes(long tenantId, Short category, Boolean active) {
        VendorResult<List<VendorDtos.AlarmType>> result =
                vendor.get(tenantId, "/alarm/getAlarmType", Map.of("type", 0), ALARM_TYPES);
        return vendorFirst.read(result, List::isEmpty,
                data -> {
                    upsertAlarmTypes(data);
                    return localAlarmTypes(category, active);
                },
                data -> {
                    // The vendor has no severity: use the stored value (default 3 for a type not stored yet).
                    Map<Integer, AlarmType> stored = storedAlarmTypes(data);
                    return data.stream().filter(a -> a.id() != null && a.type() != null)
                            .filter(a -> category == null || a.type().shortValue() == category)
                            .filter(a -> active == null || active)
                            .map(a -> new AlarmTypeDto(a.id(), truncate(a.value(), MAX_CODE), truncate(a.label(), MAX_LABEL),
                                    a.type().shortValue(),
                                    stored.containsKey(a.id()) ? stored.get(a.id()).getDefaultSeverity() : (short) 3, true))
                            .toList();
                },
                () -> {
                    List<AlarmTypeDto> local = localAlarmTypes(category, active);
                    return Local.of(local, local.isEmpty(), null);
                });
    }

    /** Ensures the alarm dictionary exists locally (needed before storing alarms). */
    public void ensureAlarmTypes(long tenantId) {
        if (alarmTypes.count() == 0) {
            try {
                alarmTypes(tenantId, null, null);
            } catch (ApiException e) {
                // No dictionary yet and vendor unavailable; callers store only alarms with known types.
            }
        }
    }

    @Transactional
    public AlarmTypeDto updateAlarmType(AuthPrincipal actor, int id, Short defaultSeverity, Boolean active) {
        AlarmType type = alarmTypes.findById(id).orElseThrow(() -> ApiException.notFound("Alarm type"));
        if (defaultSeverity != null) {
            if (defaultSeverity < 1 || defaultSeverity > 4) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "defaultSeverity must be between 1 and 4");
            }
            type.setDefaultSeverity(defaultSeverity);
        }
        if (active != null) {
            type.setActive(active);
        }
        audit.record(actor.tenantIdOrNull(), actor.userId(), "ALARM_TYPE_UPDATE", "ALARM_TYPE", id, null,
                Map.of("defaultSeverity", type.getDefaultSeverity(), "active", type.isActive()));
        return AlarmTypeDto.of(type);
    }

    // ---- upserts -----------------------------------------------------------------------------------

    private void upsertModels(List<VendorDtos.TerminalType> data) {
        Map<Short, Protocol> known = protocols.findAll().stream().collect(Collectors.toMap(Protocol::getCode, p -> p));
        for (VendorDtos.TerminalType t : data) {
            if (t.name() == null || t.name().isBlank() || t.name().length() > MAX_NAME) {
                continue;
            }
            DeviceModel model = models.findByName(t.name()).orElseGet(() -> models.save(new DeviceModel(t.name())));
            Set<Protocol> set = new HashSet<>();
            for (VendorDtos.ProtocolOption p : t.protocols() == null ? List.<VendorDtos.ProtocolOption>of() : t.protocols()) {
                if (p.key() == null || p.value() == null) {
                    continue;
                }
                short code = p.key().shortValue();
                set.add(known.computeIfAbsent(code, k -> protocols.save(new Protocol(k, truncate(p.value(), 20)))));
            }
            model.getProtocols().clear();
            model.getProtocols().addAll(set);
        }
    }

    private void upsertObjectTypes(Short category, List<VendorDtos.ObjectType> data) {
        for (VendorDtos.ObjectType o : data) {
            if (o.id() == null || o.en() == null) {
                continue;
            }
            ObjectType type = objectTypes.findById(o.id())
                    .orElseGet(() -> objectTypes.save(new ObjectType(o.id(), truncate(o.en(), MAX_NAME), category)));
            type.setName(truncate(o.en(), MAX_NAME));
            type.setCategory(category);
        }
    }

    private void upsertAlarmTypes(List<VendorDtos.AlarmType> data) {
        for (VendorDtos.AlarmType a : data) {
            if (a.id() == null || a.type() == null || a.type() < 1 || a.type() > 5 || a.label() == null) {
                continue;
            }
            AlarmType type = alarmTypes.findById(a.id()).orElseGet(() -> new AlarmType(a.id()));
            type.setCode(truncate(Objects.requireNonNullElse(a.value(), "ALARM_" + a.id()), MAX_CODE));
            type.setLabel(truncate(a.label(), MAX_LABEL));
            type.setCategory(a.type().shortValue());
            alarmTypes.save(type);
        }
    }

    // ---- local reads -------------------------------------------------------------------------------

    private List<DeviceModelDto> localModels() {
        return models.findAllWithProtocols().stream()
                .map(m -> new DeviceModelDto(m.getId(), m.getName(), m.getProtocols().stream()
                        .sorted(Comparator.comparing(Protocol::getCode))
                        .map(p -> new ProtocolDto(p.getCode(), p.getName())).toList()))
                .toList();
    }

    private List<ObjectTypeDto> localObjectTypes(Short category) {
        return objectTypes.search(category).stream()
                .map(o -> new ObjectTypeDto(o.getId(), o.getName(), o.getCategory())).toList();
    }

    /** Stored alarm types of the vendor rows by id; empty when the database cannot be read. */
    private Map<Integer, AlarmType> storedAlarmTypes(List<VendorDtos.AlarmType> data) {
        try {
            Set<Integer> ids = data.stream().map(VendorDtos.AlarmType::id).filter(Objects::nonNull).collect(Collectors.toSet());
            return alarmTypes.findAllById(ids).stream().collect(Collectors.toMap(AlarmType::getId, Function.identity()));
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private List<AlarmTypeDto> localAlarmTypes(Short category, Boolean active) {
        return alarmTypes.search(category, active).stream().map(AlarmTypeDto::of).toList();
    }

    static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /** Known alarm type ids for the given categories (used to build default 5.1 / 5.8 queries). */
    @Transactional(readOnly = true)
    public List<Integer> activeAlarmTypeIds(Set<Short> categories) {
        return new ArrayList<>(new TreeSet<>(alarmTypes.findActiveByCategories(categories).stream()
                .map(AlarmType::getId).toList()));
    }
}
