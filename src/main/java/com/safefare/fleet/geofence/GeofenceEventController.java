package com.safefare.fleet.geofence;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.geofence.GeofenceEventService.EventSummary;
import com.safefare.fleet.geofence.GeofenceEventService.GeofenceEventDto;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/** Geofence entry / exit event history. Same permissions as reading geofences. */
@RestController
@RequestMapping("/api/v1/geofences/events")
@PreAuthorize("hasAuthority('geofence.read')")
public class GeofenceEventController {

    private final GeofenceEventService events;

    public GeofenceEventController(GeofenceEventService events) {
        this.events = events;
    }

    /** eventType: ENTER, EXIT, OVERSPEED, OFFSET or INCOMPLETE. Default last 7 days. */
    @GetMapping
    public ApiResponse<List<GeofenceEventDto>> search(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Long geofenceId,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) String eventType,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(events.search(CurrentUser.tenantId(), from, to, geofenceId, deviceId, eventType,
                pageNumber, pageSize));
    }

    @GetMapping("/summary")
    public ApiResponse<EventSummary> summary(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Long geofenceId,
            @RequestParam(required = false) Long deviceId) {
        return ApiResponse.ok(events.summary(CurrentUser.tenantId(), from, to, geofenceId, deviceId));
    }
}
