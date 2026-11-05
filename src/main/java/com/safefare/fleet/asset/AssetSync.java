package com.safefare.fleet.asset;

import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.reference.DeviceModel;
import com.safefare.fleet.reference.DeviceModelRepository;
import com.safefare.fleet.reference.ObjectTypeRepository;
import com.safefare.fleet.reference.Protocol;
import com.safefare.fleet.reference.ProtocolRepository;
import com.safefare.fleet.vendor.VendorTimes;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Upserts vendor groups and devices by their stable vendor ids. Rules:
 * <ul>
 *   <li>match by (tenant, vendor id); a device without a vendor id is matched by terminal number;</li>
 *   <li>a null/missing vendor field never overwrites a stored value;</li>
 *   <li>a record the vendor still returns is revived if it was soft-deleted;</li>
 *   <li>records violating local constraints are skipped and logged, never stored half-valid.</li>
 * </ul>
 * Callers run inside a transaction.
 */
@Component
public class AssetSync {

    private static final Logger log = LoggerFactory.getLogger(AssetSync.class);
    private static final Pattern TERMINAL_NO = Pattern.compile("^[0-9A-Za-z]{11,20}$");
    private static final Pattern CAMERA_LINES = Pattern.compile("^\\[[0-9, ]*]$");

    private final DeviceGroupRepository groups;
    private final DeviceRepository devices;
    private final DeviceModelRepository models;
    private final ProtocolRepository protocols;
    private final ObjectTypeRepository objectTypes;
    private final VendorTimes times;

    public AssetSync(DeviceGroupRepository groups, DeviceRepository devices, DeviceModelRepository models,
                     ProtocolRepository protocols, ObjectTypeRepository objectTypes, VendorTimes times) {
        this.groups = groups;
        this.devices = devices;
        this.models = models;
        this.protocols = protocols;
        this.objectTypes = objectTypes;
        this.times = times;
    }

    public DeviceGroup upsertGroup(long tenantId, VendorDtos.Group g) {
        return upsertGroup(tenantId, g.groupId(), g.groupName(), g.email(), g.phone());
    }

    public DeviceGroup upsertGroup(long tenantId, Long vendorGroupId, String name, String email, String phone) {
        Instant now = Times.now();
        DeviceGroup group = groups.findByTenantIdAndVendorGroupId(tenantId, vendorGroupId)
                .orElseGet(() -> new DeviceGroup(tenantId, vendorGroupId, placeholderName(vendorGroupId)));
        if (name != null && !name.isBlank()) {
            group.setName(truncate(name, 150));
        }
        if (email != null) {
            group.setEmail(truncate(email, 200));
        }
        if (phone != null) {
            group.setPhone(truncate(phone, 30));
        }
        group.setDeletedAt(null);
        group.setSyncedAt(now);
        return groups.save(group);
    }

    /** Groups referenced by devices but not yet synced get a placeholder row (filled by the next group sync). */
    DeviceGroup ensureGroup(long tenantId, long vendorGroupId) {
        return groups.findByTenantIdAndVendorGroupId(tenantId, vendorGroupId)
                .orElseGet(() -> groups.save(new DeviceGroup(tenantId, vendorGroupId, placeholderName(vendorGroupId))));
    }

    /** Upserts a list, preserving vendor order and skipping invalid records. */
    public List<Device> upsertVehicles(long tenantId, List<VendorDtos.Vehicle> vehicles) {
        Map<Long, Device> result = new LinkedHashMap<>();
        for (VendorDtos.Vehicle v : vehicles) {
            Device d = upsertVehicle(tenantId, v);
            if (d != null) {
                result.put(d.getId(), d);
            }
        }
        return new ArrayList<>(result.values());
    }

    public Device upsertVehicle(long tenantId, VendorDtos.Vehicle v) {
        if (v.vehicleId() == null || v.groupId() == null || v.terminalNo() == null
                || !TERMINAL_NO.matcher(v.terminalNo()).matches()) {
            log.warn("Skipping vendor vehicle {}: missing id/group or invalid terminal number", v.vehicleId());
            return null;
        }
        Device device = devices.findByTenantIdAndVendorVehicleId(tenantId, v.vehicleId())
                .or(() -> devices.findActiveByTerminal(tenantId, v.terminalNo()).filter(d -> d.getVendorVehicleId() == null))
                .orElse(null);
        Short protocol = protocolCode(v.protocol(), device);
        if (protocol == null) {
            log.warn("Skipping vendor vehicle {}: no protocol", v.vehicleId());
            return null;
        }
        DeviceGroup group = ensureGroup(tenantId, v.groupId());
        if (device == null) {
            device = new Device(tenantId, group.getId(), v.terminalNo(), name(v), protocol);
        }
        device.setVendorVehicleId(v.vehicleId());
        device.setGroupId(group.getId());
        device.setTerminalNo(v.terminalNo());
        device.setProtocolCode(protocol);
        if (v.plate() != null && !v.plate().isBlank()) {
            device.setName(name(v));
        }
        if (v.terminalType() != null) {
            device.setModelId(modelId(v.terminalType()));
        }
        if (v.vehicleType() != null && objectTypes.existsById(v.vehicleType())) {
            device.setObjectTypeId(v.vehicleType());
        }
        setIfPresent(v.plateColor(), 30, device::setPlateColor);
        setIfPresent(v.sim(), 30, device::setSimNumber);
        if (v.cameraNum() != null && v.cameraNum() >= 0 && v.cameraNum() <= 16) {
            device.setCameraCount(v.cameraNum().shortValue());
        }
        if (v.cameraLine() != null && CAMERA_LINES.matcher(v.cameraLine()).matches()) {
            device.setCameraLines(v.cameraLine());
        }
        setIfPresent(v.frameNo(), 60, device::setFrameNo);
        setIfPresent(v.remark(), 500, device::setRemark);
        setInstant(v.activationTme(), device::setActivatedAt);
        setInstant(v.expireDate(), device::setExpiresAt);
        setInstant(v.insuranceDueDate(), device::setInsuranceDueAt);
        setInstant(v.maintainDate(), device::setMaintenanceDueAt);
        setInstant(v.createTime(), device::setVendorCreatedAt);
        setInstant(v.updateTime(), device::setVendorUpdatedAt);
        setIfPresent(v.drivingLicense(), 60, device::setDrivingLicense);
        setIfPresent(v.driverName(), 150, device::setDriverName);
        setIfPresent(v.driverCard(), 60, device::setDriverCard);
        setIfPresent(v.driverPhone(), 30, device::setDriverPhone);
        if (v.driverGender() != null && (v.driverGender() == 0 || v.driverGender() == 1)) {
            device.setDriverGender(v.driverGender().shortValue());
        }
        setIfPresent(v.driverRemark(), 500, device::setDriverRemark);
        device.setDeletedAt(null);
        device.setSyncedAt(Times.now());
        return devices.save(device);
    }

    private Short protocolCode(Integer vendorProtocol, Device existing) {
        if (vendorProtocol == null) {
            return existing == null ? null : existing.getProtocolCode();
        }
        short code = vendorProtocol.shortValue();
        if (!protocols.existsById(code)) {
            protocols.save(new Protocol(code, "P" + code));
        }
        return code;
    }

    private Integer modelId(String terminalType) {
        String name = truncate(terminalType, 60);
        return models.findByName(name).orElseGet(() -> models.save(new DeviceModel(name))).getId();
    }

    private void setInstant(String vendorValue, java.util.function.Consumer<Instant> setter) {
        Instant parsed = times.parse(vendorValue);
        if (parsed != null) {
            setter.accept(parsed);
        }
    }

    private static void setIfPresent(String value, int max, java.util.function.Consumer<String> setter) {
        if (value != null) {
            setter.accept(truncate(value, max));
        }
    }

    private static String name(VendorDtos.Vehicle v) {
        return truncate(v.plate() == null || v.plate().isBlank() ? v.terminalNo() : v.plate(), 100);
    }

    private static String placeholderName(Long vendorGroupId) {
        return "Group " + vendorGroupId;
    }

    static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
