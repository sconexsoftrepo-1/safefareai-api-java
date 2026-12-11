package com.safefare.fleet.journey;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.journey.JourneyRepository.SegmentRow;
import com.safefare.fleet.journey.JourneyRepository.StopRow;
import com.safefare.fleet.journey.JourneyService.JourneyDto;
import com.safefare.fleet.journey.JourneyService.SegmentDecisionRequest;
import com.safefare.fleet.journey.JourneyService.StopDecisionRequest;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Journey of a dispatch for fleet users: the dispatch with its parent shift, associated vendor trip segments, stops,
 * GPS route, alerts and summary; review of ambiguous trip segments and classification of stops.
 * Read: dispatch.read; decisions: dispatch.update.
 */
@RestController
@RequestMapping("/api/v1/dispatches")
public class JourneyController {

    private static final String READ = "hasAuthority('dispatch.read')";
    private static final String UPDATE = "hasAuthority('dispatch.update')";

    private final JourneyService journeys;

    public JourneyController(JourneyService journeys) {
        this.journeys = journeys;
    }

    /** Journey detail: dispatch, parent shift, vendor trip segments, stops, aggregated GPS route, alerts, summary. */
    @GetMapping("/{id}/journey")
    @PreAuthorize(READ)
    public ApiResponse<JourneyDto> journey(@PathVariable long id) {
        return ApiResponse.ok(journeys.journey(CurrentUser.tenantId(), id));
    }

    /** Re-associates the vendor trips and stops now (after late or corrected vendor data) and returns the journey. */
    @PostMapping("/{id}/journey/reconcile")
    @PreAuthorize(UPDATE)
    public ApiResponse<JourneyDto> reconcile(@PathVariable long id) {
        return ApiResponse.ok(journeys.reconcile(CurrentUser.get(), id));
    }

    /** Ambiguous trip segments (a vendor trip inside two dispatches of the vehicle) waiting for a decision. */
    @GetMapping("/trip-segments/review")
    @PreAuthorize(READ)
    public ApiResponse<List<SegmentRow>> reviewQueue(
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(journeys.reviewQueue(CurrentUser.tenantId(), pageNumber, pageSize));
    }

    /** decision ACCEPT (count the trip for this dispatch) or REJECT (leave it out); kept by later automatic runs. */
    @PostMapping("/{id}/trip-segments/{segmentId}/resolve")
    @PreAuthorize(UPDATE)
    public ApiResponse<SegmentRow> resolveSegment(@PathVariable long id, @PathVariable long segmentId,
                                                  @Valid @RequestBody SegmentDecisionRequest body) {
        return ApiResponse.ok(journeys.resolveSegment(CurrentUser.get(), id, segmentId, body));
    }

    /** status CONFIRMED with category FOOD / FUEL / REST / OTHER, or REJECTED (not a real stop). */
    @PutMapping("/{id}/stops/{stopId}")
    @PreAuthorize(UPDATE)
    public ApiResponse<StopRow> classifyStop(@PathVariable long id, @PathVariable long stopId,
                                             @Valid @RequestBody StopDecisionRequest body) {
        return ApiResponse.ok(journeys.classifyStop(CurrentUser.get(), null, id, stopId, body));
    }
}
