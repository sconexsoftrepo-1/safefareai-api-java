package com.safefare.fleet.asset;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safefare.fleet.asset.AssetDtos.DeviceDto;
import com.safefare.fleet.asset.AssetDtos.DeviceRequest;
import com.safefare.fleet.asset.AssetDtos.DriverInfo;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.reference.DeviceModel;
import com.safefare.fleet.reference.DeviceModelRepository;
import com.safefare.fleet.reference.ObjectTypeRepository;
import com.safefare.fleet.reference.Protocol;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vehicle.VehicleRepository;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.VendorTimes;
import com.safefare.fleet.vendor.dto.VendorDtos;
import com.safefare.fleet.vendoruser.VendorUserService;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Devices (vendor 1.1-1.5, 1.8, 1.9). Reads are vendor-first with local fallback; writes go to the vendor first
 * and change local data only after confirmed success. The vendor serviceCode is forwarded on writes and
 * never stored.
 */
@Service
public class DeviceService {

    public record CreateResult(DeviceDto device, boolean syncPending) {
    }

    /**
     * 1.9 transfer. {@code groupId} is the local target group; the vendor-user ids are local vendor-user ids
     * (GET /vendor-users) owning the current and the target group, both defaulting to the API key owner.
     */
    public record TransferRequest(@NotEmpty @Size(max = 1000) List<Long> deviceIds, @NotNull Long groupId,
                                  Long fromVendorUserId, Long toVendorUserId) {
    }

    private static final TypeReference<List<VendorDtos.Vehicle>> VEHICLES = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.Vehicle> VEHICLE = new TypeReference<>() { };
    private static final TypeReference<Object> NONE = new TypeReference<>() { };

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final AssetSync sync;
    private final GroupService groupService;
    private final DeviceRepository devices;
    private final DeviceModelRepository models;
    private final ObjectTypeRepository objectTypes;
    private final VendorTimes times;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final VendorUserService vendorUsers;
    private final VehicleRepository vehicles;

    public DeviceService(VendorClient vendor, VendorFirst vendorFirst, AssetSync sync, GroupService groupService,
                         DeviceRepository devices, DeviceModelRepository models, ObjectTypeRepository objectTypes,
                         VendorTimes times, TransactionTemplate tx, AuditService audit, VendorUserService vendorUsers,
                         VehicleRepository vehicles) {
        this.vehicles = vehicles;
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.sync = sync;
        this.groupService = groupService;
        this.devices = devices;
        this.models = models;
        this.objectTypes = objectTypes;
        this.times = times;
        this.tx = tx;
        this.audit = audit;
        this.vendorUsers = vendorUsers;
    }

    /**
     * With a linked groupId: 1.5 GET /vehicle/getVehicleList; otherwise 1.8 GET /vehicle/getChildVehicle
     * (devices of the key owner and sub-users). Vendor lists are unpaged, so paging is applied here.
     */
    public Sourced<Page<DeviceDto>> list(long tenantId, Long groupId, String keyword, int pageNumber, int pageSize) {
        DeviceGroup group = groupId == null ? null : groupService.load(tenantId, groupId);
        VendorResult<List<VendorDtos.Vehicle>> result = group != null && group.getVendorGroupId() != null
                ? vendor.get(tenantId, "/vehicle/getVehicleList", Map.of("groupId", group.getVendorGroupId()), VEHICLES)
                : vendor.get(tenantId, "/vehicle/getChildVehicle", Map.of(), VEHICLES);
        String like = keyword == null || keyword.isBlank() ? null : keyword.trim().toLowerCase();
        return vendorFirst.read(result, List::isEmpty,
                data -> PageRequests.slice(sync.upsertVehicles(tenantId, data).stream().map(DeviceDto::of)
                        .filter(d -> groupId == null || groupId.equals(d.groupId()))
                        .filter(matches(like))
                        .sorted(Comparator.comparing(DeviceDto::name, String.CASE_INSENSITIVE_ORDER))
                        .toList(), pageNumber, pageSize),
                data -> PageRequests.slice(data.stream()
                        .filter(v -> group == null || Objects.equals(v.groupId(), group.getVendorGroupId()))
                        .map(DeviceService::unsaved)
                        .filter(matches(like))
                        .toList(), pageNumber, pageSize),
                () -> {
                    Page<DeviceDto> page = devices.search(tenantId, groupId, like == null ? null : "%" + like + "%",
                            PageRequests.of(pageNumber, pageSize, Sort.by("name", "id"))).map(DeviceDto::of);
                    return Local.of(page, page.isEmpty(), devices.lastSyncedAt(tenantId));
                });
    }

    /** 1.4 GET /vehicle/getVehicle. */
    public Sourced<DeviceDto> get(long tenantId, long id) {
        Device local = load(tenantId, id);
        VendorResult<VendorDtos.Vehicle> result = local.getVendorVehicleId() == null ? VendorResult.notLinked()
                : vendor.get(tenantId, "/vehicle/getVehicle", Map.of("vehicleId", local.getVendorVehicleId()), VEHICLE);
        return vendorFirst.read(result, v -> v.vehicleId() == null,
                v -> {
                    Device stored = sync.upsertVehicle(tenantId, v);
                    return DeviceDto.of(stored == null ? local : stored);
                },
                DeviceService::unsaved,
                () -> Local.of(DeviceDto.of(local), false, local.getSyncedAt()));
    }

    /** 1.1 POST /vehicle/addVehicle (returns the created device including vehicleId). */
    public CreateResult create(AuthPrincipal actor, DeviceRequest req) {
        long tenantId = actor.tenantId();
        DeviceGroup group = groupService.load(tenantId, req.groupId());
        Long vendorGroupId = GroupService.requireLinked(group.getVendorGroupId());
        validate(req);
        devices.findActiveByTerminal(tenantId, req.terminalNo()).ifPresent(d -> {
            throw new ApiException(ErrorCode.TERMINAL_NO_TAKEN);
        });
        long deviceTenant = group.getTenantId();
        Long vehicleId = vehicleLink(deviceTenant, null, null, req); // fail before the vendor write
        VendorDtos.Vehicle created = VendorFirst.requireWriteSuccess(
                vendor.post(tenantId, "/vehicle/addVehicle", write(null, vendorGroupId, req), VEHICLE));
        if (created == null || created.vehicleId() == null) {
            audit.record(tenantId, actor.userId(), "DEVICE_CREATE", "DEVICE", null, null, sanitized(req));
            return new CreateResult(null, true);
        }
        return tx.execute(s -> {
            Device device = sync.upsertVehicle(tenantId, created);
            if (device == null) {
                return new CreateResult(null, true);
            }
            // The vendor already holds the device: if the vehicle was taken meanwhile, keep the device unlinked
            // (the response shows vehicleId null) rather than fail.
            if (vehicleId != null && devices.findActiveByVehicle(deviceTenant, vehicleId)
                    .filter(d -> !d.getId().equals(device.getId())).isEmpty()) {
                device.setVehicleId(vehicleId);
                devices.saveAndFlush(device);
            }
            audit.record(tenantId, actor.userId(), "DEVICE_CREATE", "DEVICE", device.getId(), null, sanitized(req));
            return new CreateResult(DeviceDto.of(device), false);
        });
    }

    /** 1.2 POST /vehicle/updateVehicle. Changing the device model may deduct vendor coins: confirmation required. */
    public DeviceDto update(AuthPrincipal actor, long id, DeviceRequest req) {
        long tenantId = actor.tenantId();
        Device local = load(tenantId, id);
        Long vendorId = GroupService.requireLinked(local.getVendorVehicleId());
        DeviceGroup group = groupService.load(tenantId, req.groupId());
        Long vendorGroupId = GroupService.requireLinked(group.getVendorGroupId());
        DeviceModel model = validate(req);
        devices.findActiveByTerminal(tenantId, req.terminalNo()).filter(d -> !d.getId().equals(id)).ifPresent(d -> {
            throw new ApiException(ErrorCode.TERMINAL_NO_TAKEN);
        });
        if (!Objects.equals(local.getModelId(), model.getId()) && !Boolean.TRUE.equals(req.confirmChargeableChange())) {
            throw new ApiException(ErrorCode.CHARGEABLE_CHANGE);
        }
        vehicleLink(local.getTenantId(), id, local.getVehicleId(), req); // fail before the vendor write
        VendorFirst.requireWriteSuccess(vendor.post(tenantId, "/vehicle/updateVehicle", write(vendorId, vendorGroupId, req), NONE));
        return tx.execute(s -> {
            Device d = load(tenantId, id);
            Map<String, Object> before = new LinkedHashMap<>();
            before.put("name", d.getName());
            before.put("terminalNo", d.getTerminalNo());
            before.put("groupId", d.getGroupId());
            before.put("vehicleId", d.getVehicleId());
            d.setVehicleId(vehicleLink(d.getTenantId(), id, d.getVehicleId(), req));
            d.setGroupId(group.getId());
            d.setName(req.name().trim());
            d.setTerminalNo(req.terminalNo());
            d.setModelId(model.getId());
            d.setProtocolCode(req.protocol().shortValue());
            d.setObjectTypeId(req.objectTypeId());
            d.setCameraCount(req.cameraCount().shortValue());
            d.setPlateColor(req.plateColor());
            d.setSimNumber(req.simNumber());
            d.setRemark(req.remark());
            d.setFrameNo(req.frameNo());
            d.setInsuranceDueAt(Times.millis(req.insuranceDueAt()));
            d.setMaintenanceDueAt(Times.millis(req.maintenanceDueAt()));
            d.setDriverName(req.driverName());
            d.setDriverCard(req.driverCard());
            d.setDriverPhone(req.driverPhone());
            d.setDriverGender(req.driverGender() == null ? null : req.driverGender().shortValue());
            d.setDrivingLicense(req.drivingLicense());
            d.setDriverRemark(req.driverRemark());
            d.setSyncedAt(Times.now());
            audit.record(tenantId, actor.userId(), "DEVICE_UPDATE", "DEVICE", id, before, sanitized(req));
            return DeviceDto.of(devices.saveAndFlush(d));
        });
    }

    /** 1.3 GET /vehicle/delVehicle. Soft-deletes locally after confirmed vendor success. */
    public void delete(AuthPrincipal actor, long id) {
        long tenantId = actor.tenantId();
        Device local = load(tenantId, id);
        Long vendorId = GroupService.requireLinked(local.getVendorVehicleId());
        VendorFirst.requireWriteSuccess(vendor.get(tenantId, "/vehicle/delVehicle", Map.of("vehicleIds", vendorId), NONE));
        tx.executeWithoutResult(s -> {
            Device d = load(tenantId, id);
            d.setDeletedAt(Times.now());
            devices.save(d);
            audit.record(tenantId, actor.userId(), "DEVICE_DELETE", "DEVICE", id,
                    Map.of("terminalNo", d.getTerminalNo(), "vendorVehicleId", vendorId), null);
        });
    }

    /** 1.9 POST /vehicle/transferVehicle. Local devices move to the target group after vendor success. */
    public List<DeviceDto> transfer(AuthPrincipal actor, TransferRequest req) {
        long tenantId = actor.tenantId();
        DeviceGroup group = groupService.load(tenantId, req.groupId());
        Long vendorGroupId = GroupService.requireLinked(group.getVendorGroupId());
        List<Device> moving = devices.findActiveByIds(tenantId, new LinkedHashSet<>(req.deviceIds()));
        if (moving.size() != new HashSet<>(req.deviceIds()).size()) {
            throw ApiException.notFound("Device");
        }
        List<Long> vendorIds = moving.stream().map(d -> GroupService.requireLinked(d.getVendorVehicleId())).toList();
        long oldUser = vendorUsers.vendorUserId(tenantId, req.fromVendorUserId());
        long newUser = vendorUsers.vendorUserId(tenantId, req.toVendorUserId());
        VendorFirst.requireWriteSuccess(vendor.post(tenantId, "/vehicle/transferVehicle",
                new VendorDtos.VehicleTransfer(vendorIds, vendorGroupId, oldUser, newUser), NONE));
        return tx.execute(s -> {
            List<DeviceDto> result = new ArrayList<>();
            for (Device d : devices.findActiveByIds(tenantId, req.deviceIds())) {
                Long before = d.getGroupId();
                d.setGroupId(group.getId());
                d.setSyncedAt(Times.now());
                result.add(DeviceDto.of(devices.save(d)));
                audit.record(tenantId, actor.userId(), "DEVICE_TRANSFER", "DEVICE", d.getId(), Map.of("groupId", before),
                        Map.of("groupId", group.getId(), "oldVendorUserId", oldUser, "newVendorUserId", newUser));
            }
            return result;
        });
    }

    Device load(long tenantId, long id) {
        return devices.findActive(tenantId, id).orElseThrow(() -> ApiException.notFound("Device"));
    }

    /**
     * The vehicle id to store for the device. null vehicleId keeps {@code current}; unlinkVehicle=true clears it.
     * A new link needs an existing ACTIVE vehicle of the device's tenant that has no other active device.
     */
    private Long vehicleLink(long deviceTenant, Long deviceId, Long current, DeviceRequest req) {
        if (Boolean.TRUE.equals(req.unlinkVehicle())) {
            if (req.vehicleId() != null) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "Send either vehicleId or unlinkVehicle=true, not both");
            }
            return null;
        }
        if (req.vehicleId() == null || req.vehicleId().equals(current)) {
            return current;
        }
        VehicleRepository.Row vehicle = vehicles.findActive(deviceTenant, req.vehicleId())
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown vehicleId"));
        if (!"ACTIVE".equals(vehicle.status())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "Only active vehicles can be fitted with a device");
        }
        devices.findActiveByVehicle(deviceTenant, req.vehicleId())
                .filter(d -> !d.getId().equals(deviceId))
                .ifPresent(d -> {
                    throw new ApiException(ErrorCode.RESOURCE_IN_USE, "Vehicle " + vehicle.vehicleNumber()
                            + " already has device " + d.getName() + " (" + d.getTerminalNo() + ")");
                });
        return req.vehicleId();
    }

    /**
     * Documented rules: terminal number length 11 for protocol 1 (808), 15 for protocols 2/3; the model
     * (1.6 name) and object type (1.7 id) must be known.
     */
    private DeviceModel validate(DeviceRequest req) {
        int expected = req.protocol() == 1 ? 11 : 15;
        if (req.terminalNo().length() != expected) {
            throw new ApiException(ErrorCode.INVALID_VALUE,
                    "terminalNo must have " + expected + " characters for protocol " + req.protocol());
        }
        DeviceModel model = models.findWithProtocolsByName(req.modelName())
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown device model"));
        boolean supported = model.getProtocols().isEmpty() || model.getProtocols().stream()
                .map(Protocol::getCode).anyMatch(c -> c == req.protocol().shortValue());
        if (!supported) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The device model does not support this protocol");
        }
        if (!objectTypes.existsById(req.objectTypeId())) {
            throw new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown object type");
        }
        return model;
    }

    private VendorDtos.VehicleWrite write(Long vehicleId, Long vendorGroupId, DeviceRequest r) {
        return new VendorDtos.VehicleWrite(vehicleId, vendorGroupId, r.name().trim(), r.plateColor(), r.objectTypeId(),
                r.simNumber(), r.terminalNo(), r.modelName(), r.cameraCount(), r.protocol(), r.serviceCode(),
                r.remark(), r.drivingLicense(), times.format(r.insuranceDueAt()), times.format(r.maintenanceDueAt()),
                r.driverName(), r.driverCard(), r.driverPhone(), r.driverGender(), r.driverRemark(), r.frameNo());
    }

    /** Audit snapshot without the serviceCode. */
    private static Map<String, Object> sanitized(DeviceRequest r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("groupId", r.groupId());
        m.put("name", r.name());
        m.put("terminalNo", r.terminalNo());
        m.put("modelName", r.modelName());
        m.put("protocol", r.protocol());
        m.put("objectTypeId", r.objectTypeId());
        m.put("vehicleId", r.vehicleId());
        m.put("unlinkVehicle", r.unlinkVehicle());
        return m;
    }

    private static Predicate<DeviceDto> matches(String like) {
        return d -> like == null
                || (d.name() != null && d.name().toLowerCase().contains(like))
                || (d.terminalNo() != null && d.terminalNo().toLowerCase().contains(like))
                || (d.driver().name() != null && d.driver().name().toLowerCase().contains(like));
    }

    static DeviceDto unsaved(VendorDtos.Vehicle v) {
        return new DeviceDto(null, v.vehicleId(), null, null, v.plate(), v.terminalNo(), null,
                v.protocol() == null ? 0 : v.protocol().shortValue(), v.vehicleType(), v.plateColor(), v.sim(),
                v.cameraNum() == null ? 0 : v.cameraNum().shortValue(), AssetDtos.lines(v.cameraLine()), v.frameNo(),
                v.remark(), null, null, null, null,
                new DriverInfo(v.driverName(), v.driverCard(), v.driverPhone(),
                        v.driverGender() == null ? null : v.driverGender().shortValue(), v.drivingLicense(), v.driverRemark()),
                null, null, null, null);
    }
}
