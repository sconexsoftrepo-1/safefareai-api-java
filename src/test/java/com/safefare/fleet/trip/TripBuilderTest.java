package com.safefare.fleet.trip;

import com.safefare.fleet.trip.TripBuilder.Point;
import com.safefare.fleet.trip.TripBuilder.Segment;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TripBuilderTest {

    private static final Instant T0 = Instant.parse("2026-10-31T04:00:00Z");
    /** About 0.111 km per step of 0.001 degrees of latitude. */
    private static final double STEP = 0.001;

    /** {@code count} points 10 s apart from {@code second}, moving north at 40 km/h or standing still. */
    private static List<Point> drive(int second, double lat, int count, boolean moving) {
        List<Point> points = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            points.add(new Point(T0.plusSeconds(second + i * 10L), moving ? lat + i * STEP : lat, 78.4, moving ? 40f : 0f));
        }
        return points;
    }

    private static List<Point> concat(List<List<Point>> parts) {
        return parts.stream().flatMap(List::stream).toList();
    }

    @Test
    void longStopSplitsTripsAndShortStopIsCounted() {
        List<Point> points = concat(List.of(
                drive(0, 17.0, 11, false),      // parked before the first trip
                drive(100, 17.0, 11, true),     // ~1.1 km
                drive(210, 17.01, 9, false),    // 100 s standing still: a stop inside the trip
                drive(300, 17.01, 11, true),    // ~1.1 km
                drive(410, 17.02, 40, false),   // 400 s standing still: the trip ends
                drive(810, 17.02, 6, true)));   // ~0.55 km, still moving now
        List<Segment> trips = TripBuilder.segments(points, T0.plusSeconds(870));

        assertThat(trips).hasSize(2);
        Segment first = trips.get(0);
        assertThat(first.start()).isEqualTo(T0.plusSeconds(100));
        assertThat(first.end()).isEqualTo(T0.plusSeconds(400));
        assertThat(first.distanceKm().doubleValue()).isBetween(2.2, 2.35);
        assertThat(first.stopCount()).isEqualTo(1);
        assertThat(first.idleSeconds()).isEqualTo(80);
        assertThat(first.drivingSeconds()).isEqualTo(220);
        assertThat(first.maxSpeedKmh()).isEqualTo(40f);
        assertThat(first.first().lat()).isEqualTo(17.0);
        assertThat(first.last().lat()).isEqualTo(17.02, org.assertj.core.data.Offset.offset(1e-9));

        Segment open = trips.get(1);
        assertThat(open.start()).isEqualTo(T0.plusSeconds(810));
        assertThat(open.end()).as("moved within 5 min of now").isNull();
    }

    @Test
    void lastTripClosesOnceStillForFiveMinutesAndGapsEndTrips() {
        List<Point> points = concat(List.of(drive(0, 17.0, 11, true), drive(1000, 17.1, 11, true)));
        List<Segment> trips = TripBuilder.segments(points, T0.plusSeconds(1100 + 300));

        assertThat(trips).extracting(Segment::start).containsExactly(T0, T0.plusSeconds(1000));
        assertThat(trips).extracting(Segment::end).containsExactly(T0.plusSeconds(100), T0.plusSeconds(1100));
    }

    @Test
    void driftAndGpsJumpsAreNotTrips() {
        List<Point> drift = List.of(new Point(T0, 17.0, 78.4, 6f), new Point(T0.plusSeconds(10), 17.0002, 78.4, 7f));
        List<Point> jump = List.of(new Point(T0, 17.0, 78.4, 30f), new Point(T0.plusSeconds(10), 18.0, 78.4, 30f));

        assertThat(TripBuilder.segments(drift, T0.plusSeconds(3600))).as("under 0.2 km").isEmpty();
        assertThat(TripBuilder.segments(jump, T0.plusSeconds(3600))).as("111 km in 10 s adds no distance").isEmpty();
    }
}
