package com.safefare.fleet.journey;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.dispatch.DispatchGpsProperties;
import com.safefare.fleet.dispatch.DispatchRepository;
import com.safefare.fleet.dispatch.DispatchRepository.Row;
import com.safefare.fleet.dispatch.DispatchRepository.Waypoint;
import com.safefare.fleet.journey.JourneyMath.Pos;
import com.safefare.fleet.journey.JourneyRepository.OverlapRef;
import com.safefare.fleet.journey.JourneyRepository.SegmentRow;
import com.safefare.fleet.journey.JourneyRepository.SegmentValues;
import com.safefare.fleet.journey.JourneyRepository.StopRow;
import com.safefare.fleet.journey.JourneyRepository.StopValues;
import com.safefare.fleet.journey.JourneyRepository.TripRef;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.workforce.WorkforceRepository;
import com.safefare.fleet.workforce.WorkforceService;
import com.safefare.fleet.workforce.WorkforceService.ShiftDto;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The journey of a dispatch: the vendor trips (dbo.trips) driven during it, the stops between them, the GPS route,
 * alerts and a summary. Vendor trips are matched by tenant, vehicle and their actual times against the dispatch's
 * reporting coverage, which starts when the driver pressed Start Trip and ends when the driver completed it. A trip
 * that was already running at the start (driver started the shift or trip late) or ran past the completion is a
 * PARTIAL segment: its own times are kept, and only the part inside the coverage is counted, with its distance taken
 * from GPS only when that part is fully covered by GPS points. Engine on / off only shapes the vendor trips; nothing
 * here changes a dispatch's or shift's status. Association is idempotent, so the GPS job re-runs it for late data.
 */
@Service
public class JourneyService {

    static final Set<String> STARTED = Set.of("IN_PROGRESS", "COMPLETED");
    /** Positions read for one window (a 3-day dispatch at 15 s is about 17 000). */
    static final int MAX_POINTS = 20_000;
    /** Route points returned by the journey detail. */
    static final int MAX_ROUTE_POINTS = 2_000;
    static final int MAX_ALERTS = 500;

    @Schema(description = "Result of one association run")
    public record Association(int segments, int stops) {
        static final Association NONE = new Association(0, 0);
    }

    public record StopDecisionRequest(@NotBlank @Pattern(regexp = "CONFIRMED|REJECTED") String status,
                                      @Pattern(regexp = "FOOD|FUEL|REST|OTHER") String category,
                                      @Size(max = 500) String note) {
    }

    public record SegmentDecisionRequest(@NotBlank @Pattern(regexp = "ACCEPT|REJECT") String decision,
                                         @Size(max = 500) String note) {
    }

    public record RoutePoint(Instant time, double lat, double lon, Float speedKmh) {
    }

    /**
     * GPS route inside the coverage, at most 2000 points (evenly thinned; first and last kept). truncated: more than
     * 20000 stored points, the later ones are not included. planned*: the route planned on the dispatch.
     */
    public record RouteDto(Instant from, Instant to, int storedPointCount, boolean truncated, List<RoutePoint> points,
                           String plannedPolyline, List<Waypoint> plannedWaypoints) {
    }

    /**
     * distanceKm: counted distance of the LINKED / PARTIAL segments; distanceComplete false when a REVIEW segment is
     * waiting or a partial segment's distance could not be isolated (its distance is then left out, never guessed).
     * drivingSeconds: time on vendor trips inside the coverage. Stops: kind STOP, not rejected; stopsByCategory
     * counts the confirmed ones.
     */
    public record SummaryDto(Instant coverageStart, Instant coverageEnd, long coverageSeconds, BigDecimal distanceKm,
                             boolean distanceComplete, long drivingSeconds, int tripSegmentCount, int partialSegmentCount,
                             int reviewSegmentCount, int stopCount, long stopSeconds, int unconfirmedStopCount,
                             Map<String, Integer> stopsByCategory, int trackingGapCount, long trackingGapSeconds,
                             int alertCount, String arrivalStatus, Instant arrivalDetectedAt, Integer plannedDistanceM,
                             Integer plannedDurationS) {
    }

    public record JourneyDto(Row dispatch, ShiftDto shift, List<SegmentRow> tripSegments, List<StopRow> stops,
                             RouteDto route, List<AlertRow> alerts, SummaryDto summary) {
    }

    private final JourneyRepository repo;
    private final DispatchRepository dispatches;
    private final WorkforceRepository shifts;
    private final WorkforceService workforce;
    private final AlertRepository alerts;
    private final DispatchGpsProperties props;
    private final AuditService audit;

    public JourneyService(JourneyRepository repo, DispatchRepository dispatches, WorkforceRepository shifts,
                          WorkforceService workforce, AlertRepository alerts, DispatchGpsProperties props,
                          AuditService audit) {
        this.repo = repo;
        this.dispatches = dispatches;
        this.shifts = shifts;
        this.workforce = workforce;
        this.alerts = alerts;
        this.props = props;
        this.audit = audit;
    }

    // ---- association --------------------------------------------------------------------------------

    /**
     * Associates the device's vendor trips with a started dispatch and rebuilds the stops between them. Call inside
     * a transaction. Repeated calls change nothing unless the trips or the coverage changed.
     */
    public Association associate(Row d, Instant now) {
        Instant start = d.coverageStart();
        if (start == null || !STARTED.contains(d.status())) {
            return Association.NONE;
        }
        Instant end = "COMPLETED".equals(d.status()) ? d.coverageEnd() : null;
        if (end != null && end.isBefore(start)) {
            end = start;
        }
        Instant limit = end == null ? now : end;
        List<TripRef> trips = repo.tripsOverlapping(d.tenantId(), d.deviceId(), start, end, now);
        List<Long> kept = new ArrayList<>();
        for (TripRef t : trips) {
            Instant segStart = max(t.start(), start);
            Instant segEnd = min(t.end() == null ? now : t.end(), limit);
            // A trip still running when the driver presses Start has no length yet but belongs to the dispatch.
            boolean runningAtStart = t.end() == null && end == null;
            if (segEnd.isBefore(segStart) || (!segEnd.isAfter(segStart) && !runningAtStart)) {
                continue;
            }
            Instant storedEnd = t.end() == null && end == null ? null : t.end() == null ? end : end == null ? t.end()
                    : min(t.end(), end);
            boolean before = t.start().isBefore(start);
            boolean after = end != null && (t.end() == null || t.end().isAfter(end));
            boolean partial = before || after;
            List<OverlapRef> others = repo.overlappingDispatches(d.tenantId(), d.deviceId(), d.id(), segStart, segEnd, now);
            String status = !others.isEmpty() ? "REVIEW" : partial ? "PARTIAL" : "LINKED";
            String reason = others.isEmpty() ? null : "Also within " + others.stream()
                    .map(o -> "dispatch #" + o.dispatchId() + " (" + o.title() + ")").collect(Collectors.joining(", "));
            BigDecimal km;
            boolean isolated;
            if (partial) {
                JourneyMath.Distance dist = JourneyMath.distance(
                        repo.positions(d.tenantId(), d.deviceId(), segStart, segEnd, MAX_POINTS), segStart, segEnd,
                        props.maxPositionGap());
                km = dist.km();
                isolated = dist.isolated();
            } else {
                km = t.distanceKm();
                isolated = true;
            }
            int seconds = (int) Math.min(Integer.MAX_VALUE, Duration.between(segStart, segEnd).getSeconds());
            repo.upsertSegment(d.tenantId(), d.id(), new SegmentValues(t.id(), d.deviceId(), status,
                    before ? "ACTIVE_AT_START" : "TIME_OVERLAP", partial, t.start(), t.end(), segStart, storedEnd, km,
                    seconds, isolated, reason), now);
            kept.add(t.id());
        }
        repo.deleteSegmentsExcept(d.tenantId(), d.id(), kept);
        int stops = rebuildStops(d, trips, start, end, now);
        return new Association(kept.size(), stops);
    }

    /** Intervals between consecutive trips that are not rejected, clipped to the coverage. */
    private int rebuildStops(Row d, List<TripRef> trips, Instant start, Instant end, Instant now) {
        Set<Long> rejected = repo.segments(d.tenantId(), d.id()).stream().filter(s -> "REJECTED".equals(s.status()))
                .map(SegmentRow::tripId).collect(Collectors.toSet());
        List<TripRef> used = trips.stream().filter(t -> !rejected.contains(t.id())).toList();
        List<Long> kept = new ArrayList<>();
        for (int i = 0; i + 1 < used.size(); i++) {
            TripRef a = used.get(i);
            TripRef b = used.get(i + 1);
            if (a.end() == null) {
                continue;
            }
            Instant from = max(a.end(), start);
            Instant to = end == null ? b.start() : min(b.start(), end);
            if (Duration.between(from, to).compareTo(props.minStop()) < 0) {
                continue;
            }
            List<Pos> points = repo.positions(d.tenantId(), d.deviceId(), from, to, MAX_POINTS);
            JourneyMath.StopEvidence e = JourneyMath.classify(from, to, a.endLat(), a.endLon(), b.startLat(),
                    b.startLon(), points, props.stopRadiusM());
            repo.upsertStop(d.tenantId(), d.id(), d.deviceId(), new StopValues(a.id(), b.id(), from, to,
                    (int) Duration.between(from, to).getSeconds(), e), now);
            kept.add(a.id());
        }
        repo.retireStopsExcept(d.tenantId(), d.id(), kept, now);
        return kept.size();
    }

    /** The device's vendor trip that is still running, if any (shift start while the vehicle already moves). */
    @Transactional(readOnly = true)
    public TripRef activeTrip(long tenantId, long deviceId) {
        return repo.activeTrip(tenantId, deviceId).orElse(null);
    }

    // ---- journey detail -----------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public JourneyDto journey(long tenantId, long dispatchId) {
        return journey(load(tenantId, dispatchId, null));
    }

    @Transactional(readOnly = true)
    public JourneyDto journeyForDriver(long tenantId, long driverId, long dispatchId) {
        return journey(load(tenantId, dispatchId, driverId));
    }

    /** Re-runs the association now (after late vendor data) and returns the refreshed journey. */
    @Transactional
    public JourneyDto reconcile(AuthPrincipal actor, long dispatchId) {
        Row d = load(actor.tenantId(), dispatchId, null);
        Association a = associate(d, Times.now());
        audit.record(d.tenantId(), actor.userId(), "DISPATCH_JOURNEY_RECONCILE", "DISPATCH", d.id(), null,
                Map.of("segments", a.segments(), "stops", a.stops()));
        return journey(d);
    }

    private JourneyDto journey(Row d) {
        long tenantId = d.tenantId();
        ShiftDto shift = d.shiftId() == null ? null
                : shifts.findShift(tenantId, d.shiftId()).map(s -> workforce.detailed(tenantId, s)).orElse(null);
        List<SegmentRow> segments = repo.segments(tenantId, d.id());
        List<StopRow> stops = repo.stops(tenantId, d.id());
        Instant start = d.coverageStart();
        Instant now = Times.now();
        Instant end = start == null ? null : "COMPLETED".equals(d.status()) && d.coverageEnd() != null ? d.coverageEnd()
                : now;
        RouteDto route;
        List<AlertRow> alertRows;
        if (start == null || !end.isAfter(start)) {
            route = new RouteDto(start, end, 0, false, List.of(), d.routePolyline(), d.waypoints());
            alertRows = List.of();
        } else {
            List<Pos> points = repo.positions(tenantId, d.deviceId(), start, end, MAX_POINTS + 1);
            boolean truncated = points.size() > MAX_POINTS;
            List<Pos> kept = truncated ? points.subList(0, MAX_POINTS) : points;
            route = new RouteDto(start, end, kept.size(), truncated, thin(kept), d.routePolyline(), d.waypoints());
            alertRows = alerts.forDevice(tenantId, d.deviceId(), start, end, MAX_ALERTS);
        }
        return new JourneyDto(d, shift, segments, stops, route, alertRows, summary(d, start, end, segments, stops,
                alertRows.size()));
    }

    static SummaryDto summary(Row d, Instant start, Instant end, List<SegmentRow> segments, List<StopRow> stops,
                              int alertCount) {
        List<SegmentRow> counted = segments.stream()
                .filter(s -> "LINKED".equals(s.status()) || "PARTIAL".equals(s.status())).toList();
        BigDecimal km = counted.stream().map(SegmentRow::countedDistanceKm).filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean review = segments.stream().anyMatch(s -> "REVIEW".equals(s.status()));
        boolean complete = !review && counted.stream().allMatch(SegmentRow::distanceIsolated);
        long driving = counted.stream().mapToLong(s -> s.countedSeconds() == null ? 0 : s.countedSeconds()).sum();
        List<StopRow> active = stops.stream()
                .filter(s -> !"REJECTED".equals(s.status()) && !"OBSOLETE".equals(s.status())).toList();
        List<StopRow> realStops = active.stream().filter(s -> "STOP".equals(s.kind())).toList();
        List<StopRow> gaps = active.stream().filter(s -> "TRACKING_GAP".equals(s.kind())).toList();
        Map<String, Integer> byCategory = new LinkedHashMap<>();
        for (String c : List.of("FOOD", "FUEL", "REST", "OTHER")) {
            byCategory.put(c, (int) active.stream().filter(s -> "CONFIRMED".equals(s.status()) && c.equals(s.category()))
                    .count());
        }
        long coverage = start == null || end == null ? 0 : Math.max(0, Duration.between(start, end).getSeconds());
        return new SummaryDto(start, "COMPLETED".equals(d.status()) ? end : null, coverage,
                km.setScale(3, java.math.RoundingMode.HALF_UP), complete, driving, counted.size(),
                (int) counted.stream().filter(SegmentRow::partial).count(),
                (int) segments.stream().filter(s -> "REVIEW".equals(s.status())).count(), realStops.size(),
                realStops.stream().mapToLong(StopRow::durationSeconds).sum(),
                (int) realStops.stream().filter(s -> "DETECTED".equals(s.status())).count(), byCategory, gaps.size(),
                gaps.stream().mapToLong(StopRow::durationSeconds).sum(), alertCount, d.arrivalStatus(),
                d.arrivalDetectedAt(), d.estimatedDistanceM(), d.estimatedDurationS());
    }

    /** At most MAX_ROUTE_POINTS evenly spaced points, first and last kept. */
    static List<RoutePoint> thin(List<Pos> points) {
        List<RoutePoint> out = new ArrayList<>();
        int n = points.size();
        if (n == 0) {
            return out;
        }
        double step = n <= MAX_ROUTE_POINTS ? 1 : (n - 1) / (double) (MAX_ROUTE_POINTS - 1);
        int last = -1;
        for (int k = 0; k < Math.min(n, MAX_ROUTE_POINTS); k++) {
            int i = (int) Math.round(k * step);
            if (i == last || i >= n) {
                continue;
            }
            Pos p = points.get(i);
            out.add(new RoutePoint(p.time(), p.lat(), p.lon(), p.speedKmh()));
            last = i;
        }
        if (last != n - 1) {
            Pos p = points.get(n - 1);
            out.add(new RoutePoint(p.time(), p.lat(), p.lon(), p.speedKmh()));
        }
        return out;
    }

    // ---- decisions ----------------------------------------------------------------------------------

    /** Review queue: segments that overlap another dispatch of the vehicle and wait for a decision. */
    @Transactional(readOnly = true)
    public Page<SegmentRow> reviewQueue(long tenantId, int pageNumber, int pageSize) {
        return repo.reviewSegments(tenantId, pageNumber, pageSize);
    }

    /** ACCEPT counts the trip for this dispatch (LINKED or PARTIAL); REJECT leaves it out. Kept by later runs. */
    @Transactional
    public SegmentRow resolveSegment(AuthPrincipal actor, long dispatchId, long segmentId, SegmentDecisionRequest req) {
        Row d = load(actor.tenantId(), dispatchId, null);
        long tenantId = d.tenantId();
        SegmentRow s = repo.segment(tenantId, dispatchId, segmentId)
                .orElseThrow(() -> ApiException.notFound("Trip segment"));
        String status = "REJECT".equals(req.decision()) ? "REJECTED" : s.partial() ? "PARTIAL" : "LINKED";
        repo.resolveSegment(tenantId, dispatchId, segmentId, status, actor.userId(), Rows.trimToNull(req.note()));
        audit.record(tenantId, actor.userId(), "DISPATCH_SEGMENT_" + req.decision(), "DISPATCH", d.id(),
                Map.of("status", s.status()), Map.of("status", status, "segmentId", segmentId, "tripId", s.tripId()));
        if (STARTED.contains(d.status())) {
            associate(d, Times.now()); // a rejected trip no longer bounds the stops
        }
        return repo.segment(tenantId, dispatchId, segmentId).orElseThrow();
    }

    /** A user (driverId null) or the dispatch's own driver confirms a stop with a category, or rejects it. */
    @Transactional
    public StopRow classifyStop(AuthPrincipal actor, Long driverId, long dispatchId, long stopId, StopDecisionRequest req) {
        long tenantId = load(actor.tenantId(), dispatchId, driverId).tenantId();
        StopRow stop = repo.stop(tenantId, dispatchId, stopId).orElseThrow(() -> ApiException.notFound("Stop"));
        if ("OBSOLETE".equals(stop.status())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "This interval no longer exists after newer trip data");
        }
        if ("CONFIRMED".equals(req.status()) && req.category() == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "category is required to confirm a stop (FOOD, FUEL, REST, OTHER)");
        }
        String category = "CONFIRMED".equals(req.status()) ? req.category() : null;
        repo.classifyStop(tenantId, dispatchId, stopId, req.status(), category, Rows.trimToNull(req.note()), actor.userId());
        audit.record(tenantId, actor.userId(), "DISPATCH_STOP_" + req.status(), "DISPATCH", dispatchId,
                Map.of("status", stop.status()), Map.of("status", req.status(), "stopId", stopId,
                        "category", String.valueOf(category)));
        return repo.stop(tenantId, dispatchId, stopId).orElseThrow();
    }

    private Row load(long tenantId, long dispatchId, Long driverId) {
        return dispatches.find(tenantId, dispatchId).filter(d -> driverId == null || d.driverId() == driverId)
                .orElseThrow(() -> ApiException.notFound("Dispatch"));
    }

    private static Instant max(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
