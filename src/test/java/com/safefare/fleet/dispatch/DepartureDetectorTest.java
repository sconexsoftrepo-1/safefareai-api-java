package com.safefare.fleet.dispatch;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DepartureDetectorTest {

    private static final double LAT = 17.40;
    private static final double LON = 78.40;
    private static final Instant T0 = Instant.parse("2026-11-20T03:00:00Z");
    private static final GpsZone ORIGIN = new GpsZone(LAT, LON, 150, 50);
    private static final DispatchGpsProperties P = DispatchGpsProperties.defaults();
    private static final Instant FAR_END = T0.plus(Duration.ofHours(12));

    private static DepartureDetector.Result detect(List<GpsPoint> points, Instant windowStart) {
        return DepartureDetector.detect(points, ORIGIN, windowStart, FAR_END, P);
    }

    @Test
    void parkedAtOriginThenDrivesAway() {
        GpsTrack t = new GpsTrack(T0, LAT, LON).stand(300).drive(36, 300);
        DepartureDetector.Result r = detect(t.points(), T0);
        assertThat(r.state()).isEqualTo(DepartureDetector.State.DEPARTED);
        // 36 km/h = 150 m per point: the first point beyond 150 + 50 m is the 2nd moving step (300 m)
        assertThat(r.departedAt()).isEqualTo(T0.plusSeconds(300 + 2 * 15));
        assertThat(r.originLastSeenAt()).isEqualTo(T0.plusSeconds(300 + 15));
    }

    @Test
    void driftInsideTheOriginIsNotADeparture() {
        GpsTrack t = new GpsTrack(T0, LAT, LON).stand(600).drive(3, 120).stand(600); // creeps 100 m, stays in the zone
        DepartureDetector.Result r = detect(t.points(), T0);
        assertThat(r.state()).isEqualTo(DepartureDetector.State.AT_ORIGIN);
        assertThat(r.departedAt()).isNull();
    }

    @Test
    void movementElsewhereWithoutOriginVisitIsIgnored() {
        GpsTrack t = new GpsTrack(T0, LAT, LON + GpsTrack.lonOffsetKm(2)).stand(300).drive(40, 900);
        assertThat(detect(t.points(), T0).state()).isEqualTo(DepartureDetector.State.PENDING);
    }

    @Test
    void shortManoeuvreThatReturnsIsNotADeparture() {
        GpsTrack t = new GpsTrack(T0, LAT, LON).stand(300).drive(36, 60).stand(60).at(LAT, LON).stand(300);
        assertThat(detect(t.points(), T0).state()).isNotEqualTo(DepartureDetector.State.DEPARTED);
    }

    @Test
    void crawlingBelowMovingSpeedIsNotADeparture() {
        GpsTrack t = new GpsTrack(T0, LAT, LON).stand(300).drive(4, 1200);
        assertThat(detect(t.points(), T0).state()).isNotEqualTo(DepartureDetector.State.DEPARTED);
    }

    @Test
    void departureBeforeTheTimeWindowIsIgnored() {
        GpsTrack t = new GpsTrack(T0, LAT, LON).stand(300).drive(36, 600);
        assertThat(detect(t.points(), T0.plus(Duration.ofHours(1))).state())
                .isNotEqualTo(DepartureDetector.State.DEPARTED);
    }

    @Test
    void notEnoughMovementYetThenConfirmedWhenLateGpsArrives() {
        GpsTrack t = new GpsTrack(T0, LAT, LON).stand(300).drive(36, 90);
        assertThat(detect(t.points(), T0).state()).isNotEqualTo(DepartureDetector.State.DEPARTED);
        t.drive(36, 240);
        DepartureDetector.Result r = detect(t.points(), T0);
        assertThat(r.state()).isEqualTo(DepartureDetector.State.DEPARTED);
        assertThat(r.departedAt()).isEqualTo(T0.plusSeconds(330));
    }

    @Test
    void gpsGapBreaksTheRunButALaterRunConfirms() {
        GpsTrack t = new GpsTrack(T0, LAT, LON).stand(300).drive(36, 60).silent(36, 600).drive(36, 180);
        DepartureDetector.Result r = detect(t.points(), T0);
        assertThat(r.state()).isEqualTo(DepartureDetector.State.DEPARTED);
        assertThat(r.departedAt()).isEqualTo(T0.plusSeconds(330));
    }

    @Test
    void tooShortAtTheOriginIsNotEnough() {
        // one point at the origin, then away: no presence of 1 minute
        GpsTrack t = new GpsTrack(T0, LAT, LON).drive(36, 600);
        assertThat(detect(t.points(), T0).state()).isEqualTo(DepartureDetector.State.PENDING);
    }
}
