package com.safefare.fleet.vehicle;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.vehicle.VehicleService.VehicleDto;
import com.safefare.fleet.vehicle.VehicleService.VehicleRequest;
import com.safefare.fleet.vehicle.VehicleService.VehicleSummaryDto;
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

/** Vehicle registry. Read: vehicle.read; register: vehicle.create; edit: vehicle.update; delete: vehicle.delete. */
@RestController
@RequestMapping("/api/v1/vehicles")
public class VehicleController {

    private static final String READ = "hasAuthority('vehicle.read')";

    private final VehicleService vehicles;

    public VehicleController(VehicleService vehicles) {
        this.vehicles = vehicles;
    }

    /** Register a vehicle. 409 DUPLICATE when the vehicle number is already registered in the tenant. */
    @PostMapping
    @PreAuthorize("hasAuthority('vehicle.create')")
    public ResponseEntity<ApiResponse<VehicleDto>> create(@Valid @RequestBody VehicleRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(vehicles.create(CurrentUser.get(), body)));
    }

    /** Lightweight list: vehicleId, vehicleNo, tenantId, vehicleType only. keyword matches the vehicle number. */
    @GetMapping("/summary")
    @PreAuthorize(READ)
    public ApiResponse<List<VehicleSummaryDto>> summary(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String vehicleType,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(vehicles.summary(CurrentUser.tenantId(), keyword, vehicleType, pageNumber, pageSize));
    }

    /** Active vehicles with no active device fitted. keyword matches number, make, model, chassis or engine number. */
    @GetMapping("/available")
    @PreAuthorize(READ)
    public ApiResponse<List<VehicleDto>> available(
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(vehicles.available(CurrentUser.tenantId(), keyword, pageNumber, pageSize));
    }

    /**
     * All vehicles of the organisation. status ACTIVE / INACTIVE; assigned=true only vehicles with a device fitted,
     * false only those without.
     */
    @GetMapping
    @PreAuthorize(READ)
    public ApiResponse<List<VehicleDto>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String vehicleType,
            @RequestParam(required = false) Boolean assigned,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(vehicles.list(CurrentUser.tenantId(), keyword, status, vehicleType, assigned,
                pageNumber, pageSize));
    }

    @GetMapping("/{id}")
    @PreAuthorize(READ)
    public ApiResponse<VehicleDto> get(@PathVariable long id) {
        return ApiResponse.ok(vehicles.get(CurrentUser.tenantId(), id));
    }

    /** Replaces all fields (same body as POST). 409 DUPLICATE when the new number belongs to another vehicle. */
    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('vehicle.update')")
    public ApiResponse<VehicleDto> update(@PathVariable long id, @Valid @RequestBody VehicleRequest body) {
        return ApiResponse.ok(vehicles.update(CurrentUser.get(), id, body));
    }

    /** Soft delete. 409 RESOURCE_IN_USE while a device is fitted. */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('vehicle.delete')")
    public ApiResponse<Void> delete(@PathVariable long id) {
        vehicles.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }
}
