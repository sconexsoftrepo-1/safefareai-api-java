package com.safefare.fleet.dispatch;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.dispatch.DispatchRepository.Row;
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
 * GPS-based automatic start / completion of dispatches (the dispatch is the Master Trip) and linking of the GPS trips
 * built by TripBuilder (dbo.trips.dispatch_id). Reads stored positions only (dbo.device_positions). Each run
 * re-evaluates every candidate from its stored positions, so late / delayed GPS points are picked up on a later run
 * and repeated runs change nothing. Detected times are GPS device times. All writes are guarded updates, so a driver
 * pressing Start / Complete at the same moment never loses or overwrites a timestamp.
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

    public DispatchGpsService(DispatchRepository dispatches, TelemetryRepository telemetry, DispatchGpsProperties props,
                              NotificationService notifications, AuditService audit, TransactionTemplate tx) {
        this.dispatches = dispatches;
        this.telemetry = telemetry;
        this.props = props;
        this.notifications = notifications;
        this.audit = audit;
        this.tx = tx;
    }

    /** One run over every candidate dispatch; one failing dispatch does not stop the others. Returns changes. */
    public int runOnce(Instant now) {
        List<Row> candidates = dispatches.gpsCandidates(now.plus(props.earlyStartTolerance()),
                now.minus(props.overdueGrace()), now.minus(props.overdueGrace()).minus(TRACKING_TAIL),
                now.minus(props.lateDetectionGrace()), props.maxDispatchesPerRun());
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

    /** Evaluates one dispatch (call inside a transaction). Returns the number of state changes made. */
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
        if (dep.state() != DepartureDetector.State.DEPARTED) {
            dispatches.setGpsStatus(d.tenantId(), d.id(), dep.state().name());
            return 0;
        }
        if (!props.autoStartFrom().contains(d.status())) {
            return dispatches.recordSystemStart(d.tenantId(), d.id(), dep.departedAt()) ? 1 : 0;
        }
        if (dispatches.deviceBusyFor(d.tenantId(), d.deviceId(), d.id(), d.scheduledStart(), dep.departedAt())) {
            log.info("GPS departure of dispatch {} ignored: device {} is on another dispatch", d.id(), d.deviceId());
            dispatches.setGpsStatus(d.tenantId(), d.id(), "AT_ORIGIN");
            return 0;
        }
        if (!dispatches.gpsStart(d.tenantId(), d.id(), props.autoStartFrom(), dep.departedAt())) {
            return 0; // the driver started it meanwhile, or another run did
        }
        log.info("Dispatch {} auto-started from GPS at {} (device {}, was {})", d.id(), dep.departedAt(),
                d.deviceId(), d.status());
        audit.record(d.tenantId(), null, "DISPATCH_GPS_START", "DISPATCH", d.id(), Map.of("status", d.status()),
                Map.of("status", "IN_PROGRESS", "systemStartedAt", dep.departedAt().toString(), "startMethod", "GPS_AUTO"));
        notifications.notify(d.tenantId(), d.createdBy(), NotificationService.TYPE_DISPATCH, 3,
                "Trip started (GPS): " + d.title(), d.deviceName() + " left the origin at " + dep.departedAt(),
                "DISPATCH", d.id());
        notifications.notify(d.tenantId(), d.driverUserId(), NotificationService.TYPE_DISPATCH, 3,
                "Trip started: " + d.title(), "Your trip was started automatically when the vehicle left the origin",
                "DISPATCH", d.id());
        // The same positions may already contain the arrival (late data): continue with the started dispatch.
        return 1 + dispatches.find(d.tenantId(), d.id()).map(x -> inProgress(x, now)).orElse(0);
    }

    private int inProgress(Row d, Instant now) {
        int changes = 0;
        if (d.systemStartedAt() == null && d.hasGpsPoints()) {
            changes += lateSystemStart(d, now);
            d = dispatches.find(d.tenantId(), d.id()).orElse(d);
        }
        Instant start = d.journeyStart() != null ? d.journeyStart() : d.scheduledStart();
        if (!d.hasGpsPoints()) {
            link(d, start, now, now);
            return changes;
        }
        ArrivalDetector.Result arr = ArrivalDetector.detect(points(d, start, now), zone(d.destinationLat(),
                d.destinationLon(), d.destinationRadiusM()), now, props);
        switch (arr.state()) {
            case ARRIVED -> {
                boolean moved = props.autoComplete() && dispatches.gpsComplete(d.tenantId(), d.id(), arr.enteredAt());
                if (moved) {
                    log.info("Dispatch {} auto-completed from GPS at {} (device {})", d.id(), arr.enteredAt(), d.deviceId());
                    audit.record(d.tenantId(), null, "DISPATCH_GPS_COMPLETE", "DISPATCH", d.id(),
                            Map.of("status", "IN_PROGRESS"), Map.of("status", "COMPLETED",
                                    "systemCompletedAt", arr.enteredAt().toString(), "completionMethod", "GPS_AUTO"));
                    notifications.notify(d.tenantId(), d.createdBy(), NotificationService.TYPE_DISPATCH, 3,
                            "Trip completed (GPS): " + d.title(),
                            d.deviceName() + " reached the destination at " + arr.enteredAt(), "DISPATCH", d.id());
                    changes++;
                } else if (dispatches.recordSystemCompletion(d.tenantId(), d.id(), arr.enteredAt())) {
                    changes++;
                }
                link(d, start, arr.enteredAt(), now);
            }
            case ARRIVING -> {
                dispatches.setGpsStatus(d.tenantId(), d.id(), "ARRIVING");
                link(d, start, now, now);
            }
            case NONE -> {
                if (now.isAfter(d.scheduledEnd().plus(props.overdueGrace()))) {
                    if (dispatches.setGpsStatus(d.tenantId(), d.id(), "NOT_REACHED")) {
                        log.info("Dispatch {} did not reach the destination by {}", d.id(),
                                d.scheduledEnd().plus(props.overdueGrace()));
                        notifications.notify(d.tenantId(), d.createdBy(), NotificationService.TYPE_DISPATCH, 2,
                                "Destination not reached: " + d.title(), d.deviceName()
                                        + " has not reached the destination; complete the trip manually",
                                "DISPATCH", d.id());
                        changes++;
                    }
                } else if (d.systemStartedAt() != null) {
                    dispatches.setGpsStatus(d.tenantId(), d.id(), "DEPARTED");
                }
                link(d, start, now, now);
            }
        }
        return changes;
    }

    /** Completed (by the driver or GPS) recently: add missing GPS times, keep the GPS trip links current. */
    private int completed(Row d, Instant now) {
        int changes = 0;
        if (d.hasGpsPoints()) {
            if (d.systemStartedAt() == null) {
                changes += lateSystemStart(d, now);
                d = dispatches.find(d.tenantId(), d.id()).orElse(d);
            }
            if (d.systemCompletedAt() == null && d.completedAt() != null) {
                Instant start = d.journeyStart() != null ? d.journeyStart() : d.scheduledStart();
                Instant until = min(now, d.completedAt().plus(props.lateDetectionGrace()));
                ArrivalDetector.Result arr = ArrivalDetector.detect(points(d, start, until),
                        zone(d.destinationLat(), d.destinationLon(), d.destinationRadiusM()), until, props);
                if (arr.state() == ArrivalDetector.State.ARRIVED
                        && dispatches.recordSystemCompletion(d.tenantId(), d.id(), arr.enteredAt())) {
                    changes++;
                }
                d = dispatches.find(d.tenantId(), d.id()).orElse(d);
            }
        }
        Instant start = d.journeyStart() != null ? d.journeyStart() : d.scheduledStart();
        Instant end = d.journeyEnd() != null ? d.journeyEnd() : now;
        link(d, start, end, now);
        return changes;
    }

    /** Started by the driver: the GPS departure is still recorded as system_started_at. */
    private int lateSystemStart(Row d, Instant now) {
        Instant windowStart = d.scheduledStart().minus(props.earlyStartTolerance());
        Instant windowEnd = d.scheduledEnd().plus(props.overdueGrace());
        DepartureDetector.Result dep = departure(d, windowStart, windowEnd, now);
        return dep.state() == DepartureDetector.State.DEPARTED
                && dispatches.recordSystemStart(d.tenantId(), d.id(), dep.departedAt()) ? 1 : 0;
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private DepartureDetector.Result departure(Row d, Instant windowStart, Instant windowEnd, Instant now) {
        List<GpsPoint> points = points(d, windowStart.minus(props.originLookback()), min(now, windowEnd));
        return DepartureDetector.detect(points, zone(d.originLat(), d.originLon(), d.originRadiusM()), windowStart,
                windowEnd, props);
    }

    private void link(Row d, Instant start, Instant end, Instant now) {
        if (end.isBefore(start)) {
            end = start;
        }
        dispatches.linkTrips(d.tenantId(), d.id(), d.deviceId(), start.minus(LINK_PAD), end.plus(LINK_PAD), now);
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

    private GpsZone zone(double lat, double lon, Integer radiusM) {
        return new GpsZone(lat, lon, radiusM == null ? props.defaultRadiusM() : radiusM, props.exitHysteresisM());
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
