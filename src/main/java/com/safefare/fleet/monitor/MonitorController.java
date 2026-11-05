package com.safefare.fleet.monitor;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.monitor.MonitorService.RealtimeDto;
import com.safefare.fleet.monitor.TrackService.PositionFilter;
import com.safefare.fleet.monitor.TrackService.TrackDto;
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

@RestController
@RequestMapping("/api/v1")
public class MonitorController {

    private final MonitorService monitor;
    private final TrackService tracks;

    public MonitorController(MonitorService monitor, TrackService tracks) {
        this.monitor = monitor;
        this.tracks = tracks;
    }

    /** Live status for the given devices (local ids), or all active devices of the tenant. */
    @GetMapping("/monitor/realtime")
    @PreAuthorize("hasAuthority('device.read')")
    public ApiResponse<RealtimeDto> realtime(@RequestParam(required = false) List<Long> deviceIds) {
        return ApiResponse.sourced(monitor.realtime(CurrentUser.tenantId(), deviceIds));
    }

    /** Track playback. Times are ISO-8601 UTC instants, e.g. 2026-10-24T00:00:00Z. */
    @GetMapping("/devices/{id}/track")
    @PreAuthorize("hasAuthority('track.read')")
    public ApiResponse<TrackDto> track(@PathVariable long id,
                                       @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
                                       @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
                                       @RequestParam(defaultValue = "true") boolean includeStops,
                                       @RequestParam(defaultValue = "0") @Min(0) @Max(1440) int minStopMinutes,
                                       @RequestParam(defaultValue = "LOCATED") PositionFilter positionFilter) {
        return ApiResponse.sourced(tracks.track(CurrentUser.tenantId(), id, from, to, includeStops, minStopMinutes, positionFilter));
    }
}
