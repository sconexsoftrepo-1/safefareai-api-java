package com.safefare.fleet.driver;

import com.safefare.fleet.asset.Device;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.driver.DriverRepository.AssignmentRow;
import com.safefare.fleet.driver.DriverRepository.Row;
import com.safefare.fleet.driver.DriverRepository.Values;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.user.UserRepository;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Driver Management, Driver Licence and Expiry Details, Driver and Vehicle Assignment. Drivers are local
 * records (the vendor only keeps free-text driver fields on a vehicle). A driver can sign in to the mobile app
 * when {@code userId} links a tenant user.
 */
@Service
public class DriverService {

    /** Licences expiring within this many days are reported as EXPIRING. */
    public static final int LICENCE_WARNING_DAYS = 30;

    public enum LicenceStatus { VALID, EXPIRING, EXPIRED, MISSING }

    public record AssignmentDto(long id, long deviceId, String deviceName, String terminalNo, long driverId,
                                String driverName, Instant assignedFrom, Instant assignedTo, String source, boolean active) {
        public static AssignmentDto of(AssignmentRow r) {
            Instant now = Times.now();
            boolean active = !r.assignedFrom().isAfter(now) && (r.assignedTo() == null || r.assignedTo().isAfter(now));
            return new AssignmentDto(r.id(), r.deviceId(), r.deviceName(), r.terminalNo(), r.driverId(), r.driverName(),
                    r.assignedFrom(), r.assignedTo(), r.source(), active);
        }
    }

    public record DriverDto(long id, Long userId, String name, @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"ACTIVE", "INACTIVE"}) String status, String phone, String email, String gender,
                            String address, LocalDate dateOfBirth, String emergencyContactName,
                            String emergencyContactPhone, LocalDate hiredOn, String icCardNo, String remark,
                            LicenceDto licence, AssignmentDto currentAssignment, Instant createdAt, Instant updatedAt) {
    }

    public record LicenceDto(String number, String licenceClass, LocalDate issuedOn, LocalDate expiresOn,
                             LicenceStatus status, Long daysToExpiry) {
    }

    public record DriverRequest(@NotBlank @Size(max = 150) String name,
                                Long userId,
                                @Size(max = 60) String licenceNo,
                                @Size(max = 30) String licenceClass,
                                LocalDate licenceIssuedOn,
                                LocalDate licenceExpiresOn,
                                @Size(max = 60) String icCardNo,
                                @Size(max = 30) String phone,
                                @Email @Size(max = 320) String email,
                                @Pattern(regexp = "[MFU]") String gender,
                                @Size(max = 500) String address,
                                LocalDate dateOfBirth,
                                @Size(max = 150) String emergencyContactName,
                                @Size(max = 30) String emergencyContactPhone,
                                LocalDate hiredOn,
                                @Size(max = 500) String remark,
                                @Pattern(regexp = "ACTIVE|INACTIVE") String status) {
    }

    /** {@code from} defaults to now; {@code to} null means until ended. */
    public record AssignRequest(@NotNull Long deviceId, Instant from, Instant to, Boolean replaceCurrent) {
    }

    public record EndAssignmentRequest(Instant at) {
    }

    private final DriverRepository drivers;
    private final DeviceRepository devices;
    private final UserRepository users;
    private final AuditService audit;

    public DriverService(DriverRepository drivers, DeviceRepository devices, UserRepository users, AuditService audit) {
        this.drivers = drivers;
        this.devices = devices;
        this.users = users;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public Page<DriverDto> list(long tenantId, String keyword, String status, int pageNumber, int pageSize) {
        Page<Row> page = drivers.search(tenantId, Rows.trimToNull(keyword), Rows.trimToNull(status), pageNumber, pageSize);
        Instant now = Times.now();
        return page.map(r -> dto(r, drivers.currentOfDriver(tenantId, r.id(), now).map(AssignmentDto::of).orElse(null)));
    }

    @Transactional(readOnly = true)
    public DriverDto get(long tenantId, long id) {
        Row r = load(tenantId, id);
        return dto(r, drivers.currentOfDriver(tenantId, id, Times.now()).map(AssignmentDto::of).orElse(null));
    }

    @Transactional
    public DriverDto create(AuthPrincipal actor, DriverRequest req) {
        long tenantId = actor.tenantId();
        Values v = values(tenantId, null, req);
        long id = drivers.insert(tenantId, v);
        audit.record(tenantId, actor.userId(), "DRIVER_CREATE", "DRIVER", id, null, snapshot(req));
        return get(tenantId, id);
    }

    @Transactional
    public DriverDto update(AuthPrincipal actor, long id, DriverRequest req) {
        long tenantId = actor.tenantId();
        Row before = load(tenantId, id);
        drivers.update(tenantId, id, values(tenantId, id, req));
        audit.record(tenantId, actor.userId(), "DRIVER_UPDATE", "DRIVER", id,
                Map.of("name", before.name(), "status", before.status()), snapshot(req));
        return get(tenantId, id);
    }

    /** Soft delete. Refused while the driver has open dispatches; open vehicle assignments are ended now. */
    @Transactional
    public void delete(AuthPrincipal actor, long id) {
        long tenantId = actor.tenantId();
        Row r = load(tenantId, id);
        if (drivers.countOpenDispatches(tenantId, id) > 0) {
            throw new ApiException(ErrorCode.RESOURCE_IN_USE, "The driver has open dispatches; reassign or cancel them first");
        }
        drivers.endAllOfDriver(tenantId, id, Times.now());
        drivers.softDelete(tenantId, id);
        audit.record(tenantId, actor.userId(), "DRIVER_DELETE", "DRIVER", id, Map.of("name", r.name()), null);
    }

    /** Licences expired or expiring within {@code withinDays} days, soonest first. */
    @Transactional(readOnly = true)
    public List<DriverDto> licenceExpiries(long tenantId, int withinDays) {
        LocalDate until = LocalDate.now(java.time.ZoneOffset.UTC).plusDays(withinDays);
        return drivers.licenceExpiringBy(tenantId, until).stream().map(r -> dto(r, null)).toList();
    }

    // ---- assignments --------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<AssignmentDto> assignments(long tenantId, long driverId) {
        load(tenantId, driverId);
        return drivers.assignmentsOfDriver(tenantId, driverId).stream().map(AssignmentDto::of).toList();
    }

    @Transactional(readOnly = true)
    public List<AssignmentDto> deviceAssignments(long tenantId, long deviceId) {
        loadDevice(tenantId, deviceId);
        return drivers.assignmentsOfDevice(tenantId, deviceId).stream().map(AssignmentDto::of).toList();
    }

    /**
     * Assigns a vehicle to an active driver for [from, to). An overlapping assignment of the same vehicle or the same
     * driver is a conflict; with {@code replaceCurrent=true} assignments that started before {@code from} are ended at
     * {@code from} instead.
     */
    @Transactional
    public AssignmentDto assign(AuthPrincipal actor, long driverId, AssignRequest req) {
        long tenantId = actor.tenantId();
        Row driver = load(tenantId, driverId);
        if (!"ACTIVE".equals(driver.status())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "Only active drivers can be assigned to a vehicle");
        }
        Device device = loadDevice(tenantId, req.deviceId());
        Instant from = req.from() == null ? Times.now() : Times.millis(req.from());
        Instant to = Times.millis(req.to());
        if (to != null && !to.isAfter(from)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "to must be after from");
        }
        List<AssignmentRow> overlaps = drivers.overlapping(tenantId, device.getId(), driverId, from, to);
        if (to == null && overlaps.size() == 1 && overlaps.get(0).deviceId() == device.getId()
                && overlaps.get(0).driverId() == driverId && overlaps.get(0).assignedTo() == null
                && !overlaps.get(0).assignedFrom().isAfter(from)) {
            return AssignmentDto.of(overlaps.get(0)); // already assigned the same way: idempotent
        }
        if (!overlaps.isEmpty()) {
            boolean replaceable = overlaps.stream().allMatch(a -> a.assignedFrom().isBefore(from));
            if (!Boolean.TRUE.equals(req.replaceCurrent()) || !replaceable) {
                throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "Assignment overlaps: " + overlaps.stream()
                        .map(a -> a.driverName() + " on " + a.deviceName() + " from " + a.assignedFrom())
                        .collect(Collectors.joining("; ")) + (replaceable ? " (send replaceCurrent=true to end them)" : ""));
            }
            overlaps.forEach(a -> drivers.endAssignment(tenantId, a.id(), from));
        }
        long id = drivers.insertAssignment(tenantId, device.getId(), driverId, from, to);
        audit.record(tenantId, actor.userId(), "DRIVER_ASSIGN", "DRIVER", driverId, null,
                Map.of("assignmentId", id, "deviceId", device.getId(), "from", from.toString()));
        return AssignmentDto.of(drivers.assignment(tenantId, id).orElseThrow());
    }

    @Transactional
    public AssignmentDto endAssignment(AuthPrincipal actor, long driverId, long assignmentId, Instant at) {
        long tenantId = actor.tenantId();
        AssignmentRow a = drivers.assignment(tenantId, assignmentId).filter(x -> x.driverId() == driverId)
                .orElseThrow(() -> ApiException.notFound("Assignment"));
        Instant end = at == null ? Times.now() : Times.millis(at);
        if (!end.isAfter(a.assignedFrom())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The end time must be after the assignment start");
        }
        if (a.assignedTo() != null && !a.assignedTo().isAfter(end)) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The assignment has already ended");
        }
        drivers.endAssignment(tenantId, assignmentId, end);
        audit.record(tenantId, actor.userId(), "DRIVER_UNASSIGN", "DRIVER", driverId, null,
                Map.of("assignmentId", assignmentId, "at", end.toString()));
        return AssignmentDto.of(drivers.assignment(tenantId, assignmentId).orElseThrow());
    }

    // ---- shared helpers -----------------------------------------------------------------------------

    public Row load(long tenantId, long id) {
        return drivers.findActive(tenantId, id).orElseThrow(() -> ApiException.notFound("Driver"));
    }

    Device loadDevice(long tenantId, long id) {
        return devices.findActive(tenantId, id).orElseThrow(() -> ApiException.notFound("Device"));
    }

    public static LicenceDto licence(Row r) {
        if (r.licenceExpiresOn() == null) {
            return new LicenceDto(r.licenceNo(), r.licenceClass(), r.licenceIssuedOn(), null,
                    r.licenceNo() == null ? LicenceStatus.MISSING : LicenceStatus.VALID, null);
        }
        long days = ChronoUnit.DAYS.between(LocalDate.now(java.time.ZoneOffset.UTC), r.licenceExpiresOn());
        LicenceStatus status = days < 0 ? LicenceStatus.EXPIRED
                : days <= LICENCE_WARNING_DAYS ? LicenceStatus.EXPIRING : LicenceStatus.VALID;
        return new LicenceDto(r.licenceNo(), r.licenceClass(), r.licenceIssuedOn(), r.licenceExpiresOn(), status, days);
    }

    public static DriverDto dto(Row r, AssignmentDto current) {
        return new DriverDto(r.id(), r.userId(), r.name(), r.status(), r.phone(), r.email(), r.gender(), r.address(),
                r.dateOfBirth(), r.emergencyContactName(), r.emergencyContactPhone(), r.hiredOn(), r.icCardNo(),
                r.remark(), licence(r), current, r.createdAt(), r.updatedAt());
    }

    private Values values(long tenantId, Long driverId, DriverRequest req) {
        if (req.userId() != null) {
            boolean exists = users.findById(req.userId())
                    .filter(u -> u.getTenantId() == tenantId && u.getDeletedAt() == null).isPresent();
            if (!exists) {
                throw new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown userId");
            }
            if (drivers.userLinkedElsewhere(tenantId, req.userId(), driverId)) {
                throw new ApiException(ErrorCode.DUPLICATE, "The user is already linked to another driver");
            }
        }
        if (req.licenceIssuedOn() != null && req.licenceExpiresOn() != null
                && req.licenceExpiresOn().isBefore(req.licenceIssuedOn())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "licenceExpiresOn must not be before licenceIssuedOn");
        }
        return new Values(req.userId(), req.name().trim(), Rows.trimToNull(req.licenceNo()), Rows.trimToNull(req.licenceClass()),
                req.licenceIssuedOn(), req.licenceExpiresOn(), Rows.trimToNull(req.icCardNo()), Rows.trimToNull(req.phone()),
                Rows.trimToNull(req.email()), req.gender() == null ? "U" : req.gender(), Rows.trimToNull(req.address()),
                req.dateOfBirth(), Rows.trimToNull(req.emergencyContactName()), Rows.trimToNull(req.emergencyContactPhone()),
                req.hiredOn(), Rows.trimToNull(req.remark()), req.status() == null ? "ACTIVE" : req.status());
    }

    private static Map<String, Object> snapshot(DriverRequest r) {
        return Map.of("name", r.name(), "status", r.status() == null ? "ACTIVE" : r.status(),
                "licenceExpiresOn", String.valueOf(r.licenceExpiresOn()));
    }
}
