package com.safefare.fleet.platform;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.platform.PlatformService.CreateTenantRequest;
import com.safefare.fleet.platform.PlatformService.TenantDto;
import com.safefare.fleet.platform.PlatformService.TenantSelectionDto;
import com.safefare.fleet.platform.PlatformService.UpdateTenantRequest;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Safe-Fare Admin only (tenant.all is a PLATFORM permission that no role can hold): manage tenants (create, read,
 * update, close) and select one. After selecting, send {@code X-Tenant-Id: <tenantId>} on every request to work in
 * that tenant; send another id to switch.
 */
@RestController
@Validated
@RequestMapping("/api/v1/platform")
@PreAuthorize("hasAuthority('tenant.all')")
public class PlatformController {

    public record SwitchTenantRequest(@NotNull Long tenantId) {
    }

    private final PlatformService platform;

    public PlatformController(PlatformService platform) {
        this.platform = platform;
    }

    /** Every tenant; {@code status} limits the list to ACTIVE, SUSPENDED or CLOSED tenants. */
    @GetMapping("/tenants")
    public ApiResponse<List<TenantDto>> tenants(
            @RequestParam(required = false) @Pattern(regexp = "ACTIVE|SUSPENDED|CLOSED") String status) {
        return ApiResponse.ok(platform.tenants(CurrentUser.get(), status));
    }

    @GetMapping("/tenants/{id}")
    public ApiResponse<TenantDto> tenant(@PathVariable long id) {
        return ApiResponse.ok(platform.tenant(CurrentUser.get(), id));
    }

    @PostMapping("/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<TenantDto> create(@Valid @RequestBody CreateTenantRequest body) {
        return ApiResponse.created(platform.createTenant(CurrentUser.get(), body));
    }

    @PutMapping("/tenants/{id}")
    public ApiResponse<TenantDto> update(@PathVariable long id, @Valid @RequestBody UpdateTenantRequest body) {
        return ApiResponse.ok(platform.updateTenant(CurrentUser.get(), id, body));
    }

    /** Soft delete: status CLOSED, data kept. Reopen with PUT status=ACTIVE. */
    @DeleteMapping("/tenants/{id}")
    public ApiResponse<Void> delete(@PathVariable long id) {
        platform.closeTenant(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }

    @PostMapping("/switch-tenant")
    public ApiResponse<TenantSelectionDto> switchTenant(@Valid @RequestBody SwitchTenantRequest body) {
        return ApiResponse.ok(platform.selectTenant(CurrentUser.get(), body.tenantId()));
    }
}
