package com.safefare.fleet.reference;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.reference.ReferenceService.AlarmTypeDto;
import com.safefare.fleet.reference.ReferenceService.DeviceModelDto;
import com.safefare.fleet.reference.ReferenceService.ObjectTypeDto;
import com.safefare.fleet.reference.ReferenceService.ProtocolDto;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Pickers for the device form and alarm filters. Any authenticated user may read. */
@RestController
@RequestMapping("/api/v1/reference")
public class ReferenceController {

    public record AlarmTypeUpdate(@Min(1) @Max(4) Short defaultSeverity, Boolean active) {
    }

    private final ReferenceService reference;

    public ReferenceController(ReferenceService reference) {
        this.reference = reference;
    }

    @GetMapping("/protocols")
    public ApiResponse<List<ProtocolDto>> protocols() {
        return ApiResponse.list(reference.protocols());
    }

    @GetMapping("/device-models")
    public ApiResponse<List<DeviceModelDto>> deviceModels() {
        return listed(reference.deviceModels(CurrentUser.tenantId()));
    }

    @GetMapping("/object-types")
    public ApiResponse<List<ObjectTypeDto>> objectTypes(@RequestParam(required = false) @Min(1) @Max(4) Short category) {
        return listed(reference.objectTypes(CurrentUser.tenantId(), category));
    }

    /**
     * Alarm dictionary. severity (optional, repeatable or comma-separated, 1-4): only types with that default
     * severity, e.g. severity=1 for CRITICAL names, severity=1,2 for CRITICAL and MODERATE.
     */
    @GetMapping("/alarm-types")
    public ApiResponse<List<AlarmTypeDto>> alarmTypes(@RequestParam(required = false) @Min(1) @Max(5) Short category,
                                                      @RequestParam(required = false) Boolean active,
                                                      @RequestParam(required = false) List<Short> severity) {
        return listed(reference.alarmTypes(CurrentUser.tenantId(), category, active, severity));
    }

    /** Valid status values, allowed transitions with side effects, and the time / paging conventions. */
    @GetMapping("/statuses")
    public ApiResponse<StatusCatalog.CatalogDto> statuses() {
        return ApiResponse.ok(StatusCatalog.catalog());
    }

    @PatchMapping("/alarm-types/{id}")
    @PreAuthorize("hasAuthority('reference.manage')")
    public ApiResponse<AlarmTypeDto> updateAlarmType(@PathVariable int id,
                                                     @jakarta.validation.Valid @RequestBody AlarmTypeUpdate body) {
        return ApiResponse.ok(reference.updateAlarmType(CurrentUser.get(), id, body.defaultSeverity(), body.active()));
    }

    static <T> ApiResponse<List<T>> listed(Sourced<List<T>> s) {
        return ApiResponse.sourced(new Sourced<>(s.data(), (long) s.data().size(), s.info()));
    }
}
