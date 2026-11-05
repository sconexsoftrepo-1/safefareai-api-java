package com.safefare.fleet.driver;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.driver.DriverService.AssignRequest;
import com.safefare.fleet.driver.DriverService.AssignmentDto;
import com.safefare.fleet.driver.DriverService.DriverDto;
import com.safefare.fleet.driver.DriverService.DriverRequest;
import com.safefare.fleet.driver.DriverService.EndAssignmentRequest;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Drivers, licence expiry and driver-vehicle assignments. Read: driver.manage or device.read; write: driver.manage. */
@RestController
@RequestMapping("/api/v1")
public class DriverController {

    private static final String READ = "hasAuthority('driver.read')";

    private final DriverService drivers;

    public DriverController(DriverService drivers) {
        this.drivers = drivers;
    }

    /** keyword matches name, phone, licence number, IC card number or email; status ACTIVE / INACTIVE. */
    @GetMapping("/drivers")
    @PreAuthorize(READ)
    public ApiResponse<List<DriverDto>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(drivers.list(CurrentUser.tenantId(), keyword, status, pageNumber, pageSize));
    }

    /** Licences already expired or expiring within withinDays days. */
    @GetMapping("/drivers/licence-expiries")
    @PreAuthorize(READ)
    public ApiResponse<List<DriverDto>> licenceExpiries(@RequestParam(defaultValue = "30") @Min(0) @Max(365) int withinDays) {
        return ApiResponse.list(drivers.licenceExpiries(CurrentUser.tenantId(), withinDays));
    }

    @GetMapping("/drivers/{id}")
    @PreAuthorize(READ)
    public ApiResponse<DriverDto> get(@PathVariable long id) {
        return ApiResponse.ok(drivers.get(CurrentUser.tenantId(), id));
    }

    @PostMapping("/drivers")
    @PreAuthorize("hasAuthority('driver.create')")
    public ResponseEntity<ApiResponse<DriverDto>> create(@Valid @RequestBody DriverRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(drivers.create(CurrentUser.get(), body)));
    }

    @PutMapping("/drivers/{id}")
    @PreAuthorize("hasAuthority('driver.update')")
    public ApiResponse<DriverDto> update(@PathVariable long id, @Valid @RequestBody DriverRequest body) {
        return ApiResponse.ok(drivers.update(CurrentUser.get(), id, body));
    }

    @DeleteMapping("/drivers/{id}")
    @PreAuthorize("hasAuthority('driver.delete')")
    public ApiResponse<Void> delete(@PathVariable long id) {
        drivers.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }

    @GetMapping("/drivers/{id}/assignments")
    @PreAuthorize(READ)
    public ApiResponse<List<AssignmentDto>> assignments(@PathVariable long id) {
        return ApiResponse.list(drivers.assignments(CurrentUser.tenantId(), id));
    }

    @PostMapping("/drivers/{id}/assignments")
    @PreAuthorize("hasAuthority('driver.update')")
    public ResponseEntity<ApiResponse<AssignmentDto>> assign(@PathVariable long id, @Valid @RequestBody AssignRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(drivers.assign(CurrentUser.get(), id, body)));
    }

    @PostMapping("/drivers/{id}/assignments/{assignmentId}/end")
    @PreAuthorize("hasAuthority('driver.update')")
    public ApiResponse<AssignmentDto> endAssignment(@PathVariable long id, @PathVariable long assignmentId,
                                                    @RequestBody(required = false) EndAssignmentRequest body) {
        return ApiResponse.ok(drivers.endAssignment(CurrentUser.get(), id, assignmentId, body == null ? null : body.at()));
    }

    @GetMapping("/devices/{id}/driver-assignments")
    @PreAuthorize(READ)
    public ApiResponse<List<AssignmentDto>> deviceAssignments(@PathVariable long id) {
        return ApiResponse.list(drivers.deviceAssignments(CurrentUser.tenantId(), id));
    }
}
