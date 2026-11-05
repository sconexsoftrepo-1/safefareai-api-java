package com.safefare.fleet.workforce;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.workforce.WorkforceService.AvailabilityOverviewDto;
import com.safefare.fleet.workforce.WorkforceService.ChecklistDto;
import com.safefare.fleet.workforce.WorkforceService.ChecklistItem;
import com.safefare.fleet.workforce.WorkforceService.DecisionRequest;
import com.safefare.fleet.workforce.WorkforceService.LeaveDto;
import com.safefare.fleet.workforce.WorkforceService.LeaveRequest;
import com.safefare.fleet.workforce.WorkforceService.ShiftDto;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Leave approval, driver availability, shift and checklist oversight for fleet owners. Requires driver.manage. */
@RestController
@RequestMapping("/api/v1")
public class WorkforceController {

    private final WorkforceService workforce;

    public WorkforceController(WorkforceService workforce) {
        this.workforce = workforce;
    }

    /** status PENDING / APPROVED / REJECTED / CANCELLED; from/to (yyyy-MM-dd) select requests overlapping those days. */
    @GetMapping("/leave-requests")
    @PreAuthorize("hasAuthority('workforce.read')")
    public ApiResponse<List<LeaveDto>> leave(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(workforce.leave(CurrentUser.tenantId(), status, driverId, from, to, pageNumber, pageSize));
    }

    /** Records leave on behalf of a driver (driverId required); it starts as PENDING. */
    @PostMapping("/leave-requests")
    @PreAuthorize("hasAuthority('workforce.create')")
    public ResponseEntity<ApiResponse<LeaveDto>> create(@Valid @RequestBody LeaveRequest body) {
        if (body.driverId() == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "driverId is required");
        }
        return ResponseEntity.status(201).body(ApiResponse.created(
                workforce.requestLeave(CurrentUser.get(), body.driverId(), body)));
    }

    /** The response lists open dispatches on the leave days (affectedDispatchIds) that should be reassigned. */
    @PostMapping("/leave-requests/{id}/approve")
    @PreAuthorize("hasAuthority('workforce.update')")
    public ApiResponse<LeaveDto> approve(@PathVariable long id, @Valid @RequestBody(required = false) DecisionRequest body) {
        return ApiResponse.ok(workforce.approveLeave(CurrentUser.get(), id, body == null ? null : body.note()));
    }

    @PostMapping("/leave-requests/{id}/reject")
    @PreAuthorize("hasAuthority('workforce.update')")
    public ApiResponse<LeaveDto> reject(@PathVariable long id, @Valid @RequestBody(required = false) DecisionRequest body) {
        return ApiResponse.ok(workforce.rejectLeave(CurrentUser.get(), id, body == null ? null : body.note()));
    }

    /** Driver Leave and Availability Overview for one day (default today, UTC). */
    @GetMapping("/drivers/availability")
    @PreAuthorize("hasAuthority('workforce.read')")
    public ApiResponse<AvailabilityOverviewDto> availability(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ApiResponse.ok(workforce.availability(CurrentUser.tenantId(), date));
    }

    /** Shifts that started in [from, to) (default last 7 days). */
    @GetMapping("/shifts")
    @PreAuthorize("hasAuthority('workforce.read')")
    public ApiResponse<List<ShiftDto>> shifts(
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(workforce.shifts(CurrentUser.tenantId(), driverId, from, to, pageNumber, pageSize));
    }

    /** Submitted readiness checklists (default last 7 days). */
    @GetMapping("/checklists")
    @PreAuthorize("hasAuthority('workforce.read')")
    public ApiResponse<List<ChecklistDto>> checklists(
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(workforce.checklists(CurrentUser.tenantId(), driverId, from, to, pageNumber, pageSize));
    }

    @GetMapping("/checklist-template")
    @PreAuthorize("hasAuthority('workforce.read')")
    public ApiResponse<List<ChecklistItem>> template() {
        return ApiResponse.list(WorkforceService.CHECKLIST);
    }
}
