package com.safefare.fleet.maintenance;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.maintenance.MaintenanceService.ReminderDto;
import com.safefare.fleet.maintenance.MaintenanceService.ReminderRequest;
import com.safefare.fleet.maintenance.MaintenanceService.UpcomingDto;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Maintenance and expiry reminders. Reading needs device.read; changes need device.manage. */
@RestController
@RequestMapping("/api/v1/maintenance-reminders")
public class MaintenanceController {

    private final MaintenanceService maintenance;

    public MaintenanceController(MaintenanceService maintenance) {
        this.maintenance = maintenance;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('maintenance.read')")
    public ApiResponse<List<ReminderDto>> list(
            @RequestParam(required = false) @Pattern(regexp = "OPEN|NOTIFIED|DONE|CANCELLED") String status,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) @Pattern(regexp = "INSURANCE|SERVICE|MILEAGE|SERVICE_EXPIRY") String type,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(maintenance.list(CurrentUser.tenantId(), status, deviceId, type, pageNumber, pageSize));
    }

    /**
     * Expiry and maintenance reminders due within withinDays (3, 7 or 30 for the reminder setting; overdue items
     * included): open reminders, mileage reminders within withinKm, and device service-expiry / insurance /
     * maintenance dates.
     */
    @GetMapping("/upcoming")
    @PreAuthorize("hasAuthority('maintenance.read')")
    public ApiResponse<List<UpcomingDto>> upcoming(@RequestParam(defaultValue = "30") @Min(0) @Max(366) int withinDays,
                                                   @RequestParam(defaultValue = "500") @Min(0) @Max(100000) int withinKm,
                                                   @RequestParam(required = false) Long deviceId) {
        return ApiResponse.list(maintenance.upcoming(CurrentUser.tenantId(), withinDays, withinKm, deviceId));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('maintenance.read')")
    public ApiResponse<ReminderDto> get(@PathVariable long id) {
        return ApiResponse.ok(maintenance.get(CurrentUser.tenantId(), id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('maintenance.create')")
    public ResponseEntity<ApiResponse<ReminderDto>> create(@Valid @RequestBody ReminderRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(maintenance.create(CurrentUser.get(), body)));
    }

    /** Only OPEN or NOTIFIED reminders; the reminder goes back to OPEN. */
    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('maintenance.update')")
    public ApiResponse<ReminderDto> update(@PathVariable long id, @Valid @RequestBody ReminderRequest body) {
        return ApiResponse.ok(maintenance.update(CurrentUser.get(), id, body));
    }

    @PostMapping("/{id}/complete")
    @PreAuthorize("hasAuthority('maintenance.update')")
    public ApiResponse<ReminderDto> complete(@PathVariable long id) {
        return ApiResponse.ok(maintenance.close(CurrentUser.get(), id, true));
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("hasAuthority('maintenance.update')")
    public ApiResponse<ReminderDto> cancel(@PathVariable long id) {
        return ApiResponse.ok(maintenance.close(CurrentUser.get(), id, false));
    }
}
