package com.safefare.fleet.trip;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.trip.TripService.RouteDto;
import com.safefare.fleet.trip.TripService.SummaryDto;
import com.safefare.fleet.trip.TripService.TripDetailDto;
import com.safefare.fleet.trip.TripService.TripDto;
import com.safefare.fleet.trip.TripService.TripRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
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

import java.time.Instant;
import java.util.List;

/**
 * Recorded trips (local data). Times are ISO-8601 UTC instants; default range last 7 days, at most 92 days.
 * Reads need track.read; writes need trip.manage (method-level annotations override the class one).
 */
@RestController
@RequestMapping("/api/v1/trips")
@PreAuthorize("hasAuthority('track.read')")
public class TripController {

    private final TripService trips;

    public TripController(TripService trips) {
        this.trips = trips;
    }

    @GetMapping
    public ApiResponse<List<TripDto>> list(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) Long driverId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(trips.list(CurrentUser.tenantId(), from, to, deviceId, driverId, pageNumber, pageSize));
    }

    /** Trip distance and duration totals with a per-day breakdown. */
    @GetMapping("/summary")
    public ApiResponse<SummaryDto> summary(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) Long driverId) {
        return ApiResponse.ok(trips.summary(CurrentUser.tenantId(), from, to, deviceId, driverId));
    }

    @GetMapping("/{id}")
    public ApiResponse<TripDetailDto> get(@PathVariable long id) {
        return ApiResponse.ok(trips.get(CurrentUser.tenantId(), id));
    }

    /** Trip route and playback: ordered points, stops and safety events along the route. */
    @GetMapping("/{id}/route")
    public ApiResponse<RouteDto> route(@PathVariable long id) {
        return ApiResponse.ok(trips.route(CurrentUser.tenantId(), id));
    }

    /** Records a trip manually. 409 DUPLICATE when the device already has a trip starting at startTime. */
    @PostMapping
    @PreAuthorize("hasAuthority('trip.create')")
    public ResponseEntity<ApiResponse<TripDetailDto>> create(@Valid @RequestBody TripRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(trips.create(CurrentUser.get(), body)));
    }

    /** Replaces the trip's editable fields; stops and alarm counts are kept. */
    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('trip.update')")
    public ApiResponse<TripDetailDto> update(@PathVariable long id, @Valid @RequestBody TripRequest body) {
        return ApiResponse.ok(trips.update(CurrentUser.get(), id, body));
    }

    /** Deletes the trip and its stops; stored positions and alerts are kept. */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('trip.delete')")
    public ApiResponse<Void> delete(@PathVariable long id) {
        trips.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }
}
