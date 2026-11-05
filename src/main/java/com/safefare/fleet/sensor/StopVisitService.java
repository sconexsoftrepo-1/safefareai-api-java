package com.safefare.fleet.sensor;

import com.safefare.fleet.sensor.SensorDtos.LatestOnboardDto;
import com.safefare.fleet.sensor.StopGeometry.LatLon;
import com.safefare.fleet.sensor.StopVisitDetector.Position;
import com.safefare.fleet.sensor.StopVisitDetector.Stop;
import com.safefare.fleet.sensor.StopVisitDetector.Visit;
import com.safefare.fleet.sensor.StopVisitRepository.Existing;
import com.safefare.fleet.sensor.StopVisitRepository.RawStop;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Builds dbo.stops from stored GPS (dbo.device_positions) and stored IR readings (dbo.sensor).
 *
 * <p>Processing is a deterministic re-evaluation of a time window: detect visits from the positions, then for each
 * visit insert a row or update the row it continues. Running it again over the same data changes nothing, so
 * repeated GPS updates, repeated sensor messages, overlapping background runs and out-of-order readings are all safe.
 * Concurrent runs for the same bus are serialized with a per-device application lock.
 *
 * <p>count_of_people = the latest valid IR reading (by reading timestamp) taken while the bus was at the stop
 * (arrival until the first position beyond the exit zone; if no exit was observed, until the last position inside
 * plus the allowed GPS gap). It is the onboard count when the bus left the stop. No valid reading: NULL.
 */
@Service
public class StopVisitService {

    private static final Logger log = LoggerFactory.getLogger(StopVisitService.class);

    private final StopVisitRepository visits;
    private final SensorRepository sensors;
    private final PassengerCountProperties props;
    private final StopVisitDetector detector;

    public StopVisitService(StopVisitRepository visits, SensorRepository sensors, PassengerCountProperties props) {
        this.visits = visits;
        this.sensors = sensors;
        this.props = props;
        this.detector = StopVisitDetector.of(props);
    }

    /**
     * Re-evaluates stop visits of one bus whose positions fall in [from, to]. GPS from {@code lookback} before
     * {@code from} is read too, so a visit that began just before the window is seen whole.
     *
     * @return number of dbo.stops rows inserted or changed
     */
    @Transactional
    public int process(long deviceId, Instant from, Instant to) {
        List<Stop> stops = stops(deviceId);
        if (stops.isEmpty()) {
            return 0; // no stop bound to this bus: readings stay raw, no visit is invented
        }
        visits.lockDevice(deviceId);
        List<Position> positions = visits.positions(deviceId, from.minus(props.lookback()), to.plus(props.maxPositionGap()));
        int changed = 0;
        for (Visit v : detector.detect(positions, stops)) {
            if (v.lastInside().isBefore(from)) {
                continue; // ended before the window: already processed by an earlier run
            }
            changed += save(deviceId, v);
        }
        if (changed > 0) {
            log.debug("Stop visits updated: device={} rows={}", deviceId, changed);
        }
        return changed;
    }

    private int save(long deviceId, Visit v) {
        // A visit observed from outside cannot have started before the position just before entry; one already in
        // progress at the first loaded position may continue a row that started up to `lookback` earlier.
        Instant lower = v.entryBoundary() != null ? v.entryBoundary() : v.arrival().minus(props.lookback());
        Existing existing = visits.findContinuing(deviceId, v.stop(), lower, v.lastInside()).orElse(null);
        Instant arrival = existing != null && existing.stopVisitTime().isBefore(v.arrival())
                ? existing.stopVisitTime() : v.arrival();
        Instant countEnd = v.departure() != null ? v.departure() : v.lastInside().plus(props.maxPositionGap());
        Integer count = sensors.latestOnboard(deviceId, arrival, countEnd).map(LatestOnboardDto::count).orElse(null);

        if (existing == null) {
            visits.insert(deviceId, v.stop(), count, arrival);
            return 1;
        }
        if (!arrival.equals(existing.stopVisitTime()) || !Objects.equals(count, existing.countOfPeople())) {
            visits.update(existing.stopId(), count, arrival);
            return 1;
        }
        return 0;
    }

    /** Bound POINT / AREA geofences as stops; unusable or oversized ones (e.g. a city boundary) are skipped. */
    List<Stop> stops(long deviceId) {
        List<Stop> out = new ArrayList<>();
        for (RawStop r : visits.boundStops(deviceId)) {
            if ("POINT".equals(r.shapeType()) && !r.points().isEmpty()) {
                out.add(new Stop(r.geofenceId(), r.name(), false, r.points().get(0), List.of(), props.stopRadiusM()));
            } else if ("AREA".equals(r.shapeType()) && r.points().size() >= 3
                    && StopGeometry.diameterM(r.points()) <= props.maxStopSizeM()) {
                LatLon c = StopGeometry.centroid(r.points());
                out.add(new Stop(r.geofenceId(), r.name(), true, c, List.copyOf(r.points()), 0));
            }
        }
        return out;
    }
}
