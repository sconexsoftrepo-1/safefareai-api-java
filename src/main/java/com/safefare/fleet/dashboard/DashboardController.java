package com.safefare.fleet.dashboard;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.dashboard.DashboardService.ActiveTrips;
import com.safefare.fleet.dashboard.DashboardService.DeviceHealth;
import com.safefare.fleet.dashboard.DashboardService.OverviewDto;
import com.safefare.fleet.dashboard.DashboardService.SafetySummary;
import com.safefare.fleet.dashboard.DashboardService.StatusSlice;
import com.safefare.fleet.dashboard.DashboardService.TrendDay;
import com.safefare.fleet.dashboard.DashboardService.VehicleCounts;
import com.safefare.fleet.dashboard.DashboardService.VehicleSummaryDto;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * Fleet Overview Dashboard cards (web and owner mobile) and the Vehicle Detail Panel. Local data only: call
 * GET /monitor/realtime to refresh device status from the vendor. Requires device.read.
 */
@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasAuthority('device.read')")
public class DashboardController {

    private final DashboardService dashboard;
    private final FleetHealthService fleetHealth;

    public DashboardController(DashboardService dashboard, FleetHealthService fleetHealth) {
        this.dashboard = dashboard;
        this.fleetHealth = fleetHealth;
    }

    /**
     * Fleet health card: the devices behind each problem (offline longer than offlineHours, never online, battery
     * below lowBatteryPct, service expired or expiring within expiringDays), at most 100 listed per problem.
     */
    @GetMapping("/dashboard/fleet-health")
    public ApiResponse<FleetHealthService.FleetHealthDto> fleetHealth(
            @RequestParam(defaultValue = "24") @Min(1) @Max(720) int offlineHours,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int lowBatteryPct,
            @RequestParam(defaultValue = "30") @Min(1) @Max(366) int expiringDays) {
        return ApiResponse.ok(fleetHealth.health(CurrentUser.tenantId(), offlineHours, lowBatteryPct, expiringDays));
    }

    /** All dashboard cards in one call (also the Owner Mobile Dashboard). */
    @GetMapping("/dashboard/overview")
    public ApiResponse<OverviewDto> overview() {
        return ApiResponse.ok(dashboard.overview(CurrentUser.get()));
    }

    /** Total Vehicles and Online/Offline Count. */
    @GetMapping("/dashboard/vehicles")
    public ApiResponse<VehicleCounts> vehicles() {
        return ApiResponse.ok(dashboard.vehicles(CurrentUser.tenantId()));
    }

    @GetMapping("/dashboard/fleet-status")
    public ApiResponse<List<StatusSlice>> fleetStatus() {
        return ApiResponse.list(dashboard.statusDistribution(CurrentUser.tenantId()));
    }

    @GetMapping("/dashboard/active-trips")
    public ApiResponse<ActiveTrips> activeTrips() {
        return ApiResponse.ok(dashboard.activeTrips(CurrentUser.tenantId()));
    }

    /** Safety Events Summary (default today, UTC). */
    @GetMapping("/dashboard/safety-events")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<SafetySummary> safety(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.ok(dashboard.safety(CurrentUser.tenantId(), from, to));
    }

    @GetMapping("/dashboard/device-health")
    public ApiResponse<DeviceHealth> health() {
        return ApiResponse.ok(dashboard.health(CurrentUser.tenantId()));
    }

    /** Fleet Activity and Alarm Trend, one row per day (default last 14 days, at most 92). */
    @GetMapping("/dashboard/trends")
    public ApiResponse<List<TrendDay>> trends(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.list(dashboard.trends(CurrentUser.tenantId(), from, to));
    }

    /** Vehicle Detail Panel. */
    @GetMapping("/devices/{id}/summary")
    public ApiResponse<VehicleSummaryDto> vehicle(@PathVariable long id) {
        return ApiResponse.ok(dashboard.vehicle(CurrentUser.tenantId(), id));
    }
}
