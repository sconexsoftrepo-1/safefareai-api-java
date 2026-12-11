package com.safefare.fleet.dispatch;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.dispatch.DispatchRepository.Row;
import com.safefare.fleet.journey.JourneyService;
import com.safefare.fleet.monitor.TelemetryRepository;
import com.safefare.fleet.notification.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * GPS evaluation of dispatches from stored positions (dbo.device_positions); it never changes a dispatch's status.
 * <ul>
 *   <li>Not started: departure progress only (gps_status AT_ORIGIN / DEPARTED). When the vehicle has left the origin
 *       while the trip is not started, the driver is reminded once to start it.</li>
 *   <li>In progress: the departure time is recorded (system_started_at); the destination arrival (inside the
 *       destination radius for the dwell time, both per dispatch or the defaults 200 m / 120 s) sets arrivalStatus
 *       DETECTED and asks the driver to Complete Trip or answer Not yet. Only the driver completes the dispatch.</li>
 *   <li>Started and recently completed: the vendor trips and the stops between them are (re)associated
 *       ({@link JourneyService#associate}), so late vendor data is picked up; the legacy trips.dispatch_id link is
 *       kept for the master trip report.</li>
 * </ul>
 * Each run re-evaluates every candidate from its stored positions, so delayed GPS points are picked up later and
 * repeated runs change nothing. All writes are guarded updates, so a driver action at the same moment is never lost.
 */
@Service
public class DispatchGpsService {

    private static final Logger log = LoggerFactory.getLogger(DispatchGpsService.class);

    /** Positions read for one evaluation (a 3-day dispatch at 15 s is about 17 000). */
    static final int MAX_POINTS = 50_000;
    /** GPS trips that began while leaving the origin zone, or ended just after the arrival, are still linked. */
    static final Duration LINK_PAD = Duration.ofMinutes(2);
    /** IN_PROGRESS dispatches are tracked this long after scheduled_end + overdue-grace. */
    static final Duration TRACKING_TAIL = Duration.ofHours(24);

    private final DispatchRepository dispatches;
    private final TelemetryRepository telemetry;
    private final DispatchGpsProperties props;
    private final NotificationService notifications;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final JourneyService journeys;

    public DispatchGpsService(DispatchRepository dispatches, TelemetryRepository telemetry, DispatchGpsProperties props,
                              NotificationService notifications, AuditService audit, TransactionTemplate tx,
                              JourneyService journeys) {
        this.dispatches = dispatches;
        this.telemetry = telemetry;
        this.props = props;
        this.notifications = notifications;
        this.audit = audit;
        this.tx = tx;
        this.journeys = journeys;
    }

    /** One run over every candidate dispatch; one failing dispatch does not stop the others. Returns changes. */
    public int runOnce(Instant now) {
        List<Row> candidates = dispatches.gpsCandidates(now.plus(props.earlyStartTolerance()),
                now.minus(props.overdueGrace()), now.minus(props.overdueGrace()).minus(TRACKING_TAIL),
                now.minus(props.completedTail()), props.maxDispatchesPerRun());
        int changes = 0;
        for (Row d : candidates) {
            try {
                Integer n = tx.execute(status -> evaluate(d.tenantId(), d.id(), now));
                changes += n == null ? 0 : n;
            } catch (RuntimeException e) {
                log.warn("Dispatch GPS evaluation failed: tenant={} dispatch={}: {}", d.tenantId(), d.id(), e.toString());
            }
        }
        return changes;
    }

    /**
     * Evaluates one dispatch (call inside a transaction). Returns the number of GPS state changes made (departure,
     * arrival, not reached); trip association is not counted.
     */
    int evaluate(long tenantId, long dispatchId, Instant now) {
        Row d = dispatches.find(tenantId, dispatchId).orElse(null);
        if (d == null) {
            return 0;
        }
        return switch (d.status()) {
            case "ASSIGNED", "ACCEPTED" -> notStarted(d, now);
            case "IN_PROGRESS" -> inProgress(d, now);
            case "COMPLETED" -> completed(d, now);
            default -> 0; // DECLINED / CANCELLED: nothing is detected any more
        };
    }

    // ---- per status ---------------------------------------------------------------------------------

    /** Departure progress only; the driver is reminded once when the vehicle left without the trip started. */
    private int notStarted(Row d, Instant now) {
        if (!d.hasGpsPoints()) {
            return 0;
        }
        Instant windowStart = d.scheduledStart().minus(props.earlyStartTolerance());
        Instant windowEnd = d.scheduledEnd().plus(props.overdueGrace());
        if (now.isBefore(windowStart) || now.isAfter(windowEnd)) {
            return 0;
        }
        DepartureDetector.Result dep = departure(d, windowStart, windowEnd, now);
        boolean changed = dispatches.setGpsStatus(d.tenantId(), d.id(), dep.state().name());
        if (changed && dep.state() == DepartureDetector.State.DEPARTED) {
            log.info("Dispatch {} not started but device {} left the origin at {}", d.id(), d.deviceId(), dep.departedAt());
            notifications.notify(d.tenantId(), d.driverUserId(), NotificationService.TYPE_DISPATCH, 2,
                    "Start your trip: " + d.title(), d.deviceName() + " has left the origin; start your shift and trip",
                    "DISPATCH", d.id(), Map.of("action", "START_TRIP", "departedAt", dep.departedAt()));
            return 1;
        }
        return 0;
    }

    private int inProgress(Row d, Instant now) {
        int changes = 0;
        if (d.systemStartedAt() == null && d.hasGpsPoints()) {
            changes += systemStart(d, now);
            d = dispatches.find(d.tenantId(), d.id()).orElse(d);
        }
        Instant start = coverageStart(d);
        if (d.destinationLat() != null && d.destinationLon() != null) {
            changes += arrival(d, start, now);
        }
        associate(d, start, now, now);
        return changes;
    }

    /**
     * Destination arrival from the start of coverage (after a Not yet: from the answer, so only a new arrival after
     * leaving the destination counts). Asks the driver once per detected arrival; never completes the dispatch.
     */
    private int arrival(Row d, Instant start, Instant now) {
        if ("DETECTED".equals(d.arrivalStatus())) {
            return 0;
        }
        Instant from = "NOT_YET".equals(d.arrivalStatus()) && d.arrivalRespondedAt() != null
                ? max(start, d.arrivalRespondedAt()) : start;
        Duration dwell = d.destinationDwellSeconds() == null ? props.arrivalDwell()
                : Duration.ofSeconds(d.destinationDwellSeconds());
        ArrivalDetector.Result arr = ArrivalDetector.detect(points(d, from, now),
                zone(d.destinationLat(), d.destinationLon(), d.destinationRadiusM(), props.destinationRadiusM()), now,
                dwell, props.movingKmh());
        switch (arr.state()) {
            case ARRIVED -> {
                if (!dispatches.recordArrival(d.tenantId(), d.id(), arr.enteredAt())) {
                    return 0;
                }
                log.info("Dispatch {} arrival detected at {} (device {}); waiting for the driver", d.id(),
                        arr.enteredAt(), d.deviceId());
                audit.record(d.tenantId(), null, "DISPATCH_ARRIVAL_DETECTED", "DISPATCH", d.id(),
                        Map.of("arrivalStatus", String.valueOf(d.arrivalStatus())),
                        Map.of("arrivalStatus", "DETECTED", "arrivalDetectedAt", arr.enteredAt()));
                notifications.notify(d.tenantId(), d.driverUserId(), NotificationService.TYPE_DISPATCH, 2,
                        "You have reached the destination: " + d.title(),
                        "Complete the trip, or choose Not yet if you are not done", "DISPATCH", d.id(),
                        Map.of("action", "CONFIRM_ARRIVAL", "options", List.of("COMPLETE_TRIP", "NOT_YET"),
                                "arrivalDetectedAt", arr.enteredAt()));
                notifications.notify(d.tenantId(), d.createdBy(), NotificationService.TYPE_DISPATCH, 3,
                        "Arrived at destination: " + d.title(), d.deviceName() + " reached the destination at "
                                + arr.enteredAt() + "; waiting for the driver to complete", "DISPATCH", d.id());
                return 1;
            }
            case ARRIVING -> {
                dispatches.setGpsStatus(d.tenantId(), d.id(), "ARRIVING");
                return 0;
            }
            default -> {
                if (now.isAfter(d.scheduledEnd().plus(props.overdueGrace()))) {
                    if (dispatches.setGpsStatus(d.tenantId(), d.id(), "NOT_REACHED")) {
                        log.info("Dispatch {} did not reach the destination by {}", d.id(),
                                d.scheduledEnd().plus(props.overdueGrace()));
                        notifications.notify(d.tenantId(), d.createdBy(), NotificationService.TYPE_DISPATCH, 2,
                                "Destination not reached: " + d.title(), d.deviceName()
                                        + " has not reached the destination; the driver can still complete the trip",
                                "DISPATCH", d.id());
                        return 1;
                    }
                } else if (d.systemStartedAt() != null) {
                    dispatches.setGpsStatus(d.tenantId(), d.id(), "DEPARTED");
                }
                return 0;
            }
        }
    }

    /** Completed recently: add missing GPS times, keep the trip association current (late vendor data). */
    private int completed(Row d, Instant now) {
        int changes = 0;
        if (d.hasGpsPoints()) {
            if (d.systemStartedAt() == null) {
                changes += systemStart(d, now);
                d = dispatches.find(d.tenantId(), d.id()).orElse(d);
            }
            if (d.systemCompletedAt() == null && d.completedAt() != null) {
                Instant start = coverageStart(d);
                Instant until = min(now, d.completedAt().plus(props.lateDetectionGrace()));
                Duration dwell = d.destinationDwellSeconds() == null ? props.arrivalDwell()
                        : Duration.ofSeconds(d.destinationDwellSeconds());
                ArrivalDetector.Result arr = ArrivalDetector.detect(points(d, start, until),
                        zone(d.destinationLat(), d.destinationLon(), d.destinationRadiusM(), props.destinationRadiusM()),
                        until, dwell, props.movingKmh());
                if (arr.state() == ArrivalDetector.State.ARRIVED
                        && dispatches.recordSystemCompletion(d.tenantId(), d.id(), arr.enteredAt())) {
                    changes++;
                }
                d = dispatches.find(d.tenantId(), d.id()).orElse(d);
            }
        }
        Instant start = coverageStart(d);
        Instant end = d.coverageEnd() != null ? d.coverageEnd() : now;
        associate(d, start, end, now);
        return changes;
    }

    /** The GPS departure of a started dispatch, recorded as system_started_at (the driver's start is kept). */
    private int systemStart(Row d, Instant now) {
        Instant windowStart = d.scheduledStart().minus(props.earlyStartTolerance());
        Instant windowEnd = d.scheduledEnd().plus(props.overdueGrace());
        DepartureDetector.Result dep = departure(d, windowStart, windowEnd, now);
        return dep.state() == DepartureDetector.State.DEPARTED
                && dispatches.recordSystemStart(d.tenantId(), d.id(), dep.departedAt()) ? 1 : 0;
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private void associate(Row d, Instant start, Instant end, Instant now) {
        journeys.associate(d, now);
        if (end.isBefore(start)) {
            end = start;
        }
        dispatches.linkTrips(d.tenantId(), d.id(), d.deviceId(), start.minus(LINK_PAD), end.plus(LINK_PAD), now);
    }

    /** Reporting coverage starts at the driver's Start Trip (scheduled start when never started). */
    private static Instant coverageStart(Row d) {
        return d.coverageStart() != null ? d.coverageStart() : d.scheduledStart();
    }

    private DepartureDetector.Result departure(Row d, Instant windowStart, Instant windowEnd, Instant now) {
        List<GpsPoint> points = points(d, windowStart.minus(props.originLookback()), min(now, windowEnd));
        return DepartureDetector.detect(points, zone(d.originLat(), d.originLon(), d.originRadiusM(),
                props.defaultRadiusM()), windowStart, windowEnd, props);
    }

    private List<GpsPoint> points(Row d, Instant from, Instant to) {
        if (!to.isAfter(from)) {
            return List.of();
        }
        var rows = telemetry.positions(d.tenantId(), d.deviceId(), from, to, MAX_POINTS);
        if (rows.size() >= MAX_POINTS) {
            log.warn("Dispatch {}: more than {} positions between {} and {}; later points ignored", d.id(), MAX_POINTS,
                    from, to);
        }
        return rows.stream().map(r -> new GpsPoint(r.deviceTime(), r.lat(), r.lon(), r.speedKmh())).toList();
    }

    private GpsZone zone(double lat, double lon, Integer radiusM, int defaultRadiusM) {
        return new GpsZone(lat, lon, radiusM == null ? defaultRadiusM : radiusM, props.exitHysteresisM());
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static Instant max(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }
}
