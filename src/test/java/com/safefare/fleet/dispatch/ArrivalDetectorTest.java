package com.safefare.fleet.dispatch;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ArrivalDetectorTest {

    private static final double LAT = 17.40;
    private static final double DEST_LON = 78.50;
    private static final Instant T0 = Instant.parse("2026-11-20T04:00:00Z");
    private static final GpsZone DEST = new GpsZone(LAT, DEST_LON, 150, 50);
    private static final DispatchGpsProperties P = DispatchGpsProperties.defaults();
    /** The cases below were written for a 5 minute dwell. */
    private static final java.time.Duration DWELL = java.time.Duration.ofMinutes(5);

    /**
     * Starts 3 km west of the destination and drives east at 36 km/h for 5 minutes, then stands at the centre. The
     * point at 285 s is exactly 150 m from the centre: the first point inside the zone.
     */
    private static GpsTrack approach() {
        return new GpsTrack(T0, LAT, DEST_LON - GpsTrack.lonOffsetKm(3)).drive(36, 300).at(LAT, DEST_LON);
    }

    @Test
    void staysInsideForTheDwellTime() {
        GpsTrack t = approach().stand(360);
        ArrivalDetector.Result r = ArrivalDetector.detect(t.points(), DEST, t.time(), DWELL, P.movingKmh());
        assertThat(r.state()).isEqualTo(ArrivalDetector.State.ARRIVED);
        assertThat(r.enteredAt()).isEqualTo(T0.plusSeconds(285));
        assertThat(r.confirmedAt()).isEqualTo(T0.plusSeconds(585));
    }

    @Test
    void dwellNotYetLongEnough() {
        GpsTrack t = approach().stand(240);
        ArrivalDetector.Result r = ArrivalDetector.detect(t.points(), DEST, t.time(), DWELL, P.movingKmh());
        assertThat(r.state()).isEqualTo(ArrivalDetector.State.ARRIVING);
        assertThat(r.enteredAt()).isEqualTo(T0.plusSeconds(285));
    }

    @Test
    void drivingThroughIsNotAnArrival() {
        GpsTrack t = approach().drive(36, 300);
        assertThat(ArrivalDetector.detect(t.points(), DEST, t.time(), DWELL, P.movingKmh()).state()).isEqualTo(ArrivalDetector.State.NONE);
    }

    @Test
    void gpsLossWhileStandingInsideCountsAfterTheDwell() {
        GpsTrack t = approach().stand(60);
        assertThat(ArrivalDetector.detect(t.points(), DEST, T0.plusSeconds(300 + 120), DWELL, P.movingKmh()).state())
                .isEqualTo(ArrivalDetector.State.ARRIVING);
        ArrivalDetector.Result r = ArrivalDetector.detect(t.points(), DEST, T0.plusSeconds(300 + 600), DWELL, P.movingKmh());
        assertThat(r.state()).isEqualTo(ArrivalDetector.State.ARRIVED);
        assertThat(r.enteredAt()).isEqualTo(T0.plusSeconds(285));
    }

    @Test
    void gpsLossWhileStillMovingIsNotAnArrival() {
        GpsTrack t = approach().drive(30, 15); // last point inside, still moving, then silence
        assertThat(ArrivalDetector.detect(t.points(), DEST, T0.plusSeconds(3600), DWELL, P.movingKmh()).state())
                .isEqualTo(ArrivalDetector.State.ARRIVING);
    }

    @Test
    void mustBeAwayFromTheDestinationFirst() {
        // round trip: the journey starts inside the destination zone (origin = destination)
        GpsTrack t = new GpsTrack(T0, LAT, DEST_LON).stand(900);
        assertThat(ArrivalDetector.detect(t.points(), DEST, t.time(), DWELL, P.movingKmh()).state()).isEqualTo(ArrivalDetector.State.NONE);
        t.drive(36, 300).at(LAT, DEST_LON).stand(360);
        assertThat(ArrivalDetector.detect(t.points(), DEST, t.time(), DWELL, P.movingKmh()).state())
                .isEqualTo(ArrivalDetector.State.ARRIVED);
    }
}
