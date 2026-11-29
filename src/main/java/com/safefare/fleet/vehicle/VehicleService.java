package com.safefare.fleet.vehicle;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vehicle.VehicleRepository.Row;
import com.safefare.fleet.vehicle.VehicleRepository.Values;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Vehicle Registry: the organisation's physical vehicles. A tracking device is linked to a vehicle through
 * dbo.devices.vehicle_id; "available" vehicles are those with no active device fitted.
 */
@Service
public class VehicleService {

    public record DeviceRef(long id, String name, String terminalNo) {
    }

    public record VehicleDto(long id, String vehicleNumber, String vehicleType, String make, String model,
                             Short yearOfManufacture, String chassisNumber, String engineNumber, String color,
                             @Schema(allowableValues = {"ACTIVE", "INACTIVE"}) String status, String remarks,
                             @Schema(description = "Passenger capacity; null = fleet default (44). Used for "
                                     + "over-capacity monitoring of the fitted device") Short passengerCapacity,
                             boolean deviceAssigned, DeviceRef device, Instant createdAt, Instant updatedAt) {
    }

    public record VehicleSummaryDto(long vehicleId, String vehicleNo, long tenantId, String vehicleType) {
    }

    public record VehicleRequest(@NotBlank @Size(max = 20) String vehicleNumber,
                                 @Size(max = 50) String vehicleType,
                                 @Size(max = 100) String make,
                                 @Size(max = 100) String model,
                                 @Min(1900) @Max(2100) Short yearOfManufacture,
                                 @Size(max = 60) String chassisNumber,
                                 @Size(max = 60) String engineNumber,
                                 @Size(max = 30) String color,
                                 @Pattern(regexp = "ACTIVE|INACTIVE") String status,
                                 @Size(max = 500) String remarks,
                                 @Min(1) @Max(1000) Short passengerCapacity) {
    }

    private final VehicleRepository vehicles;
    private final AuditService audit;

    public VehicleService(VehicleRepository vehicles, AuditService audit) {
        this.vehicles = vehicles;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public Page<VehicleDto> list(long tenantId, String keyword, String status, String vehicleType, Boolean assigned,
                                 int pageNumber, int pageSize) {
        return vehicles.search(tenantId, Rows.trimToNull(keyword), Rows.trimToNull(status), Rows.trimToNull(vehicleType),
                assigned, pageNumber, pageSize).map(VehicleService::dto);
    }

    /** Lightweight vehicle list: only vehicleId, vehicleNo, tenantId and vehicleType. */
    @Transactional(readOnly = true)
    public Page<VehicleSummaryDto> summary(long tenantId, String keyword, String vehicleType, int pageNumber, int pageSize) {
        return vehicles.searchSummary(tenantId, Rows.trimToNull(keyword), Rows.trimToNull(vehicleType), pageNumber, pageSize)
                .map(r -> new VehicleSummaryDto(r.id(), r.vehicleNumber(), r.tenantId(), r.vehicleType()));
    }

    /** Active vehicles with no active device fitted (candidates when installing a device). */
    @Transactional(readOnly = true)
    public Page<VehicleDto> available(long tenantId, String keyword, int pageNumber, int pageSize) {
        return vehicles.search(tenantId, Rows.trimToNull(keyword), "ACTIVE", null, false, pageNumber, pageSize)
                .map(VehicleService::dto);
    }

    @Transactional(readOnly = true)
    public VehicleDto get(long tenantId, long id) {
        return dto(load(tenantId, id));
    }

    @Transactional
    public VehicleDto create(AuthPrincipal actor, VehicleRequest req) {
        long tenantId = actor.requireTenant();
        Values v = values(req);
        if (vehicles.numberExists(tenantId, v.vehicleNumber())) {
            throw duplicateNumber();
        }
        long id;
        try {
            id = vehicles.insert(tenantId, v);
        } catch (DuplicateKeyException e) { // concurrent registration of the same number
            throw duplicateNumber();
        }
        audit.record(tenantId, actor.userId(), "VEHICLE_CREATE", "VEHICLE", id, null, snapshot(v));
        return get(tenantId, id);
    }

    /**
     * Replaces every field (omitted optional fields are cleared; status defaults to ACTIVE). The number must stay
     * unique in the tenant. A vehicle with a device fitted may be set INACTIVE: the device keeps its link, but no new
     * device can be fitted until it is ACTIVE again.
     */
    @Transactional
    public VehicleDto update(AuthPrincipal actor, long id, VehicleRequest req) {
        long tenantId = actor.requireTenant();
        Row before = load(tenantId, id);
        Values v = values(req);
        if (vehicles.numberTakenByOther(tenantId, v.vehicleNumber(), id)) {
            throw duplicateNumber();
        }
        try {
            vehicles.update(tenantId, id, v);
        } catch (DuplicateKeyException e) {
            throw duplicateNumber();
        }
        Map<String, Object> was = new HashMap<>();
        was.put("vehicleNumber", before.vehicleNumber());
        was.put("vehicleType", before.vehicleType());
        was.put("status", before.status());
        audit.record(tenantId, actor.userId(), "VEHICLE_UPDATE", "VEHICLE", id, was, snapshot(v));
        return get(tenantId, id);
    }

    /**
     * Soft delete. Refused while a device is fitted (unlink it with PUT /devices/{id} unlinkVehicle=true, or delete
     * the device first). The number stays reserved: the unique key (tenant_id, vehicle_number) covers deleted rows.
     */
    @Transactional
    public void delete(AuthPrincipal actor, long id) {
        long tenantId = actor.requireTenant();
        Row r = load(tenantId, id);
        if (r.deviceId() != null) {
            throw new ApiException(ErrorCode.RESOURCE_IN_USE, "Vehicle " + r.vehicleNumber() + " has device "
                    + r.deviceName() + " (" + r.terminalNo() + ") fitted; unlink or delete the device first");
        }
        vehicles.softDelete(tenantId, id);
        audit.record(tenantId, actor.userId(), "VEHICLE_DELETE", "VEHICLE", id,
                Map.of("vehicleNumber", r.vehicleNumber()), null);
    }

    private Row load(long tenantId, long id) {
        return vehicles.findActive(tenantId, id).orElseThrow(() -> ApiException.notFound("Vehicle"));
    }

    private static ApiException duplicateNumber() {
        return new ApiException(ErrorCode.DUPLICATE, "A vehicle with this number is already registered");
    }

    static VehicleDto dto(Row r) {
        DeviceRef device = r.deviceId() == null ? null : new DeviceRef(r.deviceId(), r.deviceName(), r.terminalNo());
        return new VehicleDto(r.id(), r.vehicleNumber(), r.vehicleType(), r.make(), r.model(), r.yearOfManufacture(),
                r.chassisNumber(), r.engineNumber(), r.color(), r.status(), r.remarks(), r.passengerCapacity(),
                device != null, device,
                r.createdAt(), r.updatedAt());
    }

    /** Vehicle numbers are stored upper-case without surrounding spaces so "ts09ab1234" and "TS09AB1234" collide. */
    private static Values values(VehicleRequest req) {
        if (req.yearOfManufacture() != null && req.yearOfManufacture() > LocalDate.now(ZoneOffset.UTC).getYear() + 1) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "yearOfManufacture cannot be in the future");
        }
        return new Values(req.vehicleNumber().trim().toUpperCase(Locale.ROOT), Rows.trimToNull(req.vehicleType()),
                Rows.trimToNull(req.make()), Rows.trimToNull(req.model()), req.yearOfManufacture(),
                upper(req.chassisNumber()), upper(req.engineNumber()), Rows.trimToNull(req.color()),
                req.status() == null ? "ACTIVE" : req.status(), Rows.trimToNull(req.remarks()), req.passengerCapacity());
    }

    private static String upper(String s) {
        String t = Rows.trimToNull(s);
        return t == null ? null : t.toUpperCase(Locale.ROOT);
    }

    private static Map<String, Object> snapshot(Values v) {
        Map<String, Object> m = new HashMap<>();
        m.put("vehicleNumber", v.vehicleNumber());
        m.put("vehicleType", v.vehicleType());
        m.put("status", v.status());
        return m;
    }
}
