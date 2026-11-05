package com.safefare.fleet.alarm;

import com.safefare.fleet.alarm.AlarmService.AlarmDto;
import com.safefare.fleet.alarm.AlarmService.AlarmQuery;
import com.safefare.fleet.alarm.AlarmService.Kind;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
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

/** Times are ISO-8601 UTC instants. deviceIds are local device ids (default: all, at most 100 devices). */
@RestController
@RequestMapping("/api/v1/alarms")
@PreAuthorize("hasAuthority('alarm.read')")
public class AlarmController {

    private final AlarmService alarms;

    public AlarmController(AlarmService alarms) {
        this.alarms = alarms;
    }

    /** Active safety / AI events (ADAS, DSM, BSD, video) with attachment links. */
    @GetMapping("/ai")
    public ApiResponse<List<AlarmDto>> ai(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<Integer> alarmTypeIds,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.sourcedPage(alarms.search(CurrentUser.tenantId(),
                new AlarmQuery(Kind.AI, from, to, alarmTypeIds, deviceIds, pageNumber, pageSize)));
    }

    /** 5.4: routine alarms of the last 24 hours (no time range needed). */
    @GetMapping("/routine/recent")
    public ApiResponse<List<AlarmDto>> recentRoutine(
            @RequestParam(required = false) List<Integer> alarmTypeIds,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.sourcedPage(alarms.recent(CurrentUser.tenantId(), alarmTypeIds, deviceIds, pageNumber, pageSize));
    }

    /** Routine (general) alarms such as overspeed. */
    @GetMapping("/routine")
    public ApiResponse<List<AlarmDto>> routine(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<Integer> alarmTypeIds,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.sourcedPage(alarms.search(CurrentUser.tenantId(),
                new AlarmQuery(Kind.ROUTINE, from, to, alarmTypeIds, deviceIds, pageNumber, pageSize)));
    }
}
