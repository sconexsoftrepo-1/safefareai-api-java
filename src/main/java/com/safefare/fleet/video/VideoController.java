package com.safefare.fleet.video;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.video.VideoService.ExportDto;
import com.safefare.fleet.video.VideoService.ExportRequest;
import com.safefare.fleet.video.VideoService.RecordingDto;
import com.safefare.fleet.video.VideoService.SdkTokenDto;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.YearMonth;
import java.util.List;

/** Video (vendor 4.x). Times are ISO-8601 UTC instants. */
@RestController
@RequestMapping("/api/v1")
public class VideoController {

    private final VideoService video;

    public VideoController(VideoService video) {
        this.video = video;
    }

    /** 4.1: recordings stored on the terminal (channel omitted = all channels). */
    @GetMapping("/devices/{id}/recordings")
    @PreAuthorize("hasAuthority('video.playback')")
    public ApiResponse<List<RecordingDto>> recordings(
            @PathVariable long id,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) @Min(1) @Max(16) Integer channel) {
        return ApiResponse.sourced(video.recordings(CurrentUser.tenantId(), id, from, to, channel));
    }

    /** 4.6: days of the month (yyyy-MM) that have recordings. */
    @GetMapping("/devices/{id}/recording-calendar")
    @PreAuthorize("hasAuthority('video.playback')")
    public ApiResponse<List<Integer>> calendar(@PathVariable long id, @RequestParam YearMonth month) {
        return ApiResponse.sourced(video.calendar(CurrentUser.tenantId(), id, month));
    }

    /** 4.4: asks the terminal to upload a recording; poll GET /video/exports/{id} for the file URL. */
    @PostMapping("/video/exports")
    @PreAuthorize("hasAuthority('video.playback')")
    public ResponseEntity<ApiResponse<ExportDto>> requestExport(@Valid @RequestBody ExportRequest body) {
        return ResponseEntity.status(201).body(ApiResponse.created(video.requestExport(CurrentUser.get(), body)));
    }

    @GetMapping("/video/exports")
    @PreAuthorize("hasAuthority('video.playback')")
    public ApiResponse<List<ExportDto>> exports(
            @RequestParam(required = false) Long deviceId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(video.exports(CurrentUser.tenantId(), deviceId, pageNumber, pageSize));
    }

    /** 4.5: upload status; the URL is set once the status is READY. */
    @GetMapping("/video/exports/{id}")
    @PreAuthorize("hasAuthority('video.playback')")
    public ApiResponse<ExportDto> export(@PathVariable long id) {
        return ApiResponse.sourced(video.export(CurrentUser.tenantId(), id));
    }

    /** 4.2 / 4.3: vendor iframe pages for live and playback video, with a fresh 5-minute SDK token. */
    @GetMapping("/video/embed")
    @PreAuthorize("hasAnyAuthority('video.live', 'video.playback')")
    public ApiResponse<VideoService.EmbedDto> embed(@RequestParam(required = false) Long deviceId) {
        return ApiResponse.ok(video.embed(CurrentUser.get(), deviceId));
    }

    /** 4.7: temporary (5 minute) user token for the vendor audio/video SDK used by live view and playback. */
    @GetMapping("/video/sdk-token")
    @PreAuthorize("hasAnyAuthority('video.live', 'video.playback')")
    public ApiResponse<SdkTokenDto> sdkToken() {
        return ApiResponse.ok(video.sdkToken(CurrentUser.get()));
    }
}
