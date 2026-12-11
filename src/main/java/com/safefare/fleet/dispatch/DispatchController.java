package com.safefare.fleet.dispatch;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.dispatch.DispatchRepository.Row;
import com.safefare.fleet.dispatch.DispatchRepository.SwapRow;
import com.safefare.fleet.dispatch.DispatchService.CheckResultDto;
import com.safefare.fleet.dispatch.DispatchService.ConflictDto;
import com.safefare.fleet.dispatch.DispatchService.DecisionRequest;
import com.safefare.fleet.dispatch.DispatchService.DispatchRequest;
import com.safefare.fleet.dispatch.DispatchService.ReasonRequest;
import com.safefare.fleet.dispatch.DispatchService.SwapRequest;
import com.safefare.fleet.dispatch.DispatchService.VerificationDto;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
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

import java.time.Instant;
import java.util.List;

/**
 * Dispatches (trip assignments) for fleet owners and admins: assignment, verification, conflicts and swap approval.
 * Read: driver.manage or device.read; write: driver.manage. Times are ISO-8601 UTC instants.
 */
@RestController
@RequestMapping("/api/v1")
public class DispatchController {

    private static final String READ = "hasAuthority('dispatch.read')";
    private static final String UPDATE = "hasAuthority('dispatch.update')";

    private final DispatchService dispatches;

    public DispatchController(DispatchService dispatches) {
        this.dispatches = dispatches;
    }

    /**
     * Dispatches overlapping [from, to) (default: today 00:00 UTC + 7 days). status: ASSIGNED, ACCEPTED, ...
     * shiftId: only the dispatches started in that driver shift (period default: the last 92 days).
     */
    @GetMapping("/dispatches")
    @PreAuthorize(READ)
    public ApiResponse<List<Row>> list(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<String> status,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) Long shiftId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(dispatches.list(CurrentUser.tenantId(), from, to, status, driverId, deviceId, shiftId,
                pageNumber, pageSize));
    }

    /** Driver Conflict Detection: open dispatches that fail at least one rule. */
    @GetMapping("/dispatches/conflicts")
    @PreAuthorize(READ)
    public ApiResponse<List<ConflictDto>> conflicts(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.list(dispatches.conflicts(CurrentUser.tenantId(), from, to));
    }

    /** Checks a proposed dispatch (same body as create) without saving it. */
    @PostMapping("/dispatches/check")
    @PreAuthorize(READ)
    public ApiResponse<CheckResultDto> check(@Valid @RequestBody DispatchRequest body) {
        return ApiResponse.ok(dispatches.check(CurrentUser.tenantId(), body, null));
    }

    @GetMapping("/dispatches/{id}")
    @PreAuthorize(READ)
    public ApiResponse<Row> get(@PathVariable long id) {
        return ApiResponse.ok(dispatches.get(CurrentUser.tenantId(), id));
    }

    /** Dispatch Verification: every readiness rule with its result. */
    @GetMapping("/dispatches/{id}/verification")
    @PreAuthorize(READ)
    public ApiResponse<VerificationDto> verify(@PathVariable long id) {
        return ApiResponse.ok(dispatches.verify(CurrentUser.tenantId(), id));
    }

    /** Assigns a driver and vehicle to a trip. 409 OPERATION_NOT_ALLOWED lists BLOCKING conflicts. */
    @PostMapping("/dispatches")
    @PreAuthorize("hasAuthority('dispatch.create')")
    public ResponseEntity<ApiResponse<Row>> create(@Valid @RequestBody DispatchRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(dispatches.create(CurrentUser.get(), body)));
    }

    @PutMapping("/dispatches/{id}")
    @PreAuthorize(UPDATE)
    public ApiResponse<Row> update(@PathVariable long id, @Valid @RequestBody DispatchRequest body) {
        return ApiResponse.ok(dispatches.update(CurrentUser.get(), id, body));
    }

    @PostMapping("/dispatches/{id}/cancel")
    @PreAuthorize(UPDATE)
    public ApiResponse<Row> cancel(@PathVariable long id, @Valid @RequestBody(required = false) ReasonRequest body) {
        return ApiResponse.ok(dispatches.cancel(CurrentUser.get(), id, body == null ? null : body.reason()));
    }

    @PostMapping("/dispatches/{id}/swap-requests")
    @PreAuthorize(UPDATE)
    public ResponseEntity<ApiResponse<SwapRow>> requestSwap(@PathVariable long id, @Valid @RequestBody SwapRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(dispatches.requestSwap(CurrentUser.get(), id, body)));
    }

    /** status: PENDING / APPROVED / REJECTED / CANCELLED; driverId matches the current or proposed driver. */
    @GetMapping("/swap-requests")
    @PreAuthorize(READ)
    public ApiResponse<List<SwapRow>> swaps(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long driverId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(dispatches.swaps(CurrentUser.tenantId(), status, driverId, pageNumber, pageSize));
    }

    /** toDriverId is required when the request does not name a replacement (it may also override it). */
    @PostMapping("/swap-requests/{id}/approve")
    @PreAuthorize(UPDATE)
    public ApiResponse<SwapRow> approve(@PathVariable long id, @Valid @RequestBody(required = false) DecisionRequest body) {
        return ApiResponse.ok(dispatches.approveSwap(CurrentUser.get(), id, body == null ? new DecisionRequest(null, null) : body));
    }

    @PostMapping("/swap-requests/{id}/reject")
    @PreAuthorize(UPDATE)
    public ApiResponse<SwapRow> reject(@PathVariable long id, @Valid @RequestBody(required = false) DecisionRequest body) {
        return ApiResponse.ok(dispatches.rejectSwap(CurrentUser.get(), id, body == null ? null : body.note()));
    }
}
