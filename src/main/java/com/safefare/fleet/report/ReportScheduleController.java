package com.safefare.fleet.report;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.report.ReportExportService.ExportFile;
import com.safefare.fleet.report.ReportScheduleService.ScheduleDto;
import com.safefare.fleet.report.ReportScheduleService.ScheduleRequest;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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

/** Scheduled reports. Needs report.schedule. Automatic email delivery is not active yet; use run to generate now. */
@RestController
@RequestMapping("/api/v1/report-schedules")
@PreAuthorize("hasAuthority('report.schedule')")
public class ReportScheduleController {

    private final ReportScheduleService schedules;

    public ReportScheduleController(ReportScheduleService schedules) {
        this.schedules = schedules;
    }

    @GetMapping
    public ApiResponse<List<ScheduleDto>> list(
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(schedules.list(CurrentUser.tenantId(), pageNumber, pageSize));
    }

    @GetMapping("/{id}")
    public ApiResponse<ScheduleDto> get(@PathVariable long id) {
        return ApiResponse.ok(schedules.get(CurrentUser.tenantId(), id));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<ScheduleDto>> create(@Valid @RequestBody ScheduleRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(schedules.create(CurrentUser.get(), body)));
    }

    @PutMapping("/{id}")
    public ApiResponse<ScheduleDto> update(@PathVariable long id, @Valid @RequestBody ScheduleRequest body) {
        return ApiResponse.ok(schedules.update(CurrentUser.get(), id, body));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable long id) {
        schedules.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }

    /** Generates the report now for the schedule's period and returns the file. */
    @PostMapping("/{id}/run")
    public ResponseEntity<byte[]> run(@PathVariable long id) {
        ExportFile file = schedules.run(CurrentUser.get(), id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.fileName()).build().toString())
                .contentType(MediaType.parseMediaType(file.contentType()))
                .body(file.content());
    }
}
