package com.safefare.fleet.sensor;

import com.safefare.fleet.sensor.PassengerLedger.Bms;
import com.safefare.fleet.sensor.PassengerLedger.Ir;
import com.safefare.fleet.sensor.PassengerLedger.Row;
import com.safefare.fleet.sensor.PassengerLedger.Status;
import com.safefare.fleet.sensor.PassengerLedger.Visit;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Stop-wise BMS and IR sensor counts: independent chains, trips, missing data and capacity (no database). */
class PassengerLedgerTest {

    private static final Instant T0 = Instant.parse("2026-11-02T08:00:00Z");
    private final PassengerLedger ledger = new PassengerLedger(44, Duration.ofHours(2), 1);

    /** Builds a trip: stop i has BMS sequence i+1 unless bms is null for it. */
    private final List<Visit> trip = new ArrayList<>();

    private void stop(Integer bmsIn, Integer bmsOut, Integer irIn, Integer irOut) {
        int i = trip.size();
        Bms bms = bmsIn == null ? null : new Bms(100 + i, i + 1, bmsIn, bmsOut, -1, T0, 1);
        trip.add(visit(i, bms, irIn == null ? new Ir(0, 0, null, null, null) : new Ir(1, 1, irIn, irOut, T0)));
    }

    private static Visit visit(int i, Bms bms, Ir ir) {
        return new Visit(i + 1, "Stop " + (i + 1), BigDecimal.ONE, BigDecimal.ONE, T0.plus(Duration.ofMinutes(5L * i)),
                null, bms, ir);
    }

    private List<Row> run() {
        return ledger.compute(trip);
    }

    // ---- spec tests 1-5 (previous counts 12/12 or 30/30 or 42/42 built by the first stop) ----------------------

    @Test
    void test1ExactMatch() {
        stop(12, 0, 12, 0);
        stop(5, 0, 5, 0);
        Row r = run().get(1);
        assertThat(r.actualCount()).isEqualTo(17);
        assertThat(r.sensorCount()).isEqualTo(17);
        assertThat(r.difference()).isZero();
        assertThat(r.status()).isEqualTo(Status.MATCH);
    }

    @Test
    void test2SensorOvercount() {
        stop(12, 0, 12, 0);
        stop(5, 0, 7, 0);
        Row r = run().get(1);
        assertThat(r.actualCount()).isEqualTo(17);
        assertThat(r.sensorCount()).isEqualTo(19);
        assertThat(r.difference()).isEqualTo(2);
        assertThat(r.status()).isEqualTo(Status.MISMATCH);
    }

    @Test
    void test3SensorUndercount() {
        stop(12, 0, 12, 0);
        stop(7, 0, 5, 0);
        Row r = run().get(1);
        assertThat(r.actualCount()).isEqualTo(19);
        assertThat(r.sensorCount()).isEqualTo(17);
        assertThat(r.difference()).isEqualTo(-2);
        assertThat(r.status()).isEqualTo(Status.MISMATCH);
    }

    @Test
    void test4CapacityExceededKeepsBothCountsUncapped() {
        stop(42, 0, 42, 0);
        stop(5, 0, 7, 0);
        List<Row> rows = run();
        Row r = rows.get(1);
        assertThat(r.actualCount()).isEqualTo(47);
        assertThat(r.sensorCount()).isEqualTo(49);
        assertThat(r.busCapacity()).isEqualTo(44);
        assertThat(r.actualOverCapacity()).isTrue();
        assertThat(r.sensorOverCapacity()).isTrue();
        assertThat(r.actualOverCapacityBy()).isEqualTo(3);
        assertThat(r.sensorOverCapacityBy()).isEqualTo(5);
        assertThat(r.status()).isEqualTo(Status.OVER_CAPACITY_MISMATCH);
        assertThat(r.actualCapacityAlert()).isTrue();
        assertThat(r.sensorCapacityAlert()).isTrue();
        assertThat(rows.get(0).actualOverCapacity()).isFalse();
    }

    @Test
    void test5PassengersAlighting() {
        stop(30, 0, 30, 0);
        stop(2, 10, 2, 8);
        Row r = run().get(1);
        assertThat(r.actualCount()).isEqualTo(22);
        assertThat(r.sensorCount()).isEqualTo(24);
        assertThat(r.difference()).isEqualTo(2);
    }

    @Test
    void test9CumulativeAcrossFiveStopsKeepsTheChainsIndependent() {
        stop(12, 0, 12, 0);  // 12 / 12
        stop(5, 0, 7, 0);    // 17 / 19
        stop(3, 0, 2, 0);    // 20 / 21
        stop(4, 0, 4, 0);    // 24 / 25
        stop(2, 6, 2, 7);    // 20 / 20
        List<Row> rows = run();
        assertThat(rows).extracting(Row::actualCount).containsExactly(12, 17, 20, 24, 20);
        assertThat(rows).extracting(Row::sensorCount).containsExactly(12, 19, 21, 25, 20);
        assertThat(rows).extracting(Row::difference).containsExactly(0, 2, 1, 1, 0);
        assertThat(rows).extracting(Row::status).containsExactly(Status.MATCH, Status.MISMATCH, Status.MISMATCH,
                Status.MISMATCH, Status.MATCH);
        assertThat(rows).allMatch(r -> r.tripStartStopId() == 1L);
        // Mismatch alerts only where a new discrepancy appears (2, then 1); the carried +1 at stop 4 is not new, and
        // returning to 0 at stop 5 is a match.
        assertThat(rows).extracting(Row::mismatchAlert).containsExactly(false, true, true, false, false);
    }

    @Test
    void specMultipleStopTable() {
        stop(12, 0, 12, 0);
        stop(5, 0, 7, 0);
        stop(3, 0, 2, 0);
        stop(4, 0, 4, 0);
        List<Row> rows = run();
        assertThat(rows).extracting(Row::actualCount).containsExactly(12, 17, 20, 24);
        assertThat(rows).extracting(Row::sensorCount).containsExactly(12, 19, 21, 25);
    }

    // ---- missing data -------------------------------------------------------------------------------------

    @Test
    void test6MissingSensorReadingsGiveNoSensorCountForTheRestOfTheTrip() {
        stop(12, 0, 12, 0);
        stop(5, 0, null, null); // no IR reading at all: not treated as 0 boarded
        stop(3, 0, 3, 0);
        List<Row> rows = run();
        assertThat(rows.get(1).status()).isEqualTo(Status.NO_SENSOR_COUNT);
        assertThat(rows.get(1).actualCount()).isEqualTo(17);
        assertThat(rows.get(1).notes()).contains(PassengerLedger.SENSOR_READINGS_MISSING);
        assertThat(rows.get(2).sensorCount()).isNull();
        assertThat(rows.get(2).notes()).contains(PassengerLedger.SENSOR_COUNT_UNKNOWN);
        assertThat(rows.get(2).actualCount()).isEqualTo(20); // BMS chain unaffected
    }

    @Test
    void test7MissingBmsGivesNoBmsWhileTheSensorChainContinues() {
        stop(12, 0, 12, 0);
        stop(null, null, 2, 0); // visit without a BMS row (not a BMS stop)
        trip.add(visit(2, new Bms(102, 2, 5, 0, -1, T0, 1), new Ir(1, 1, 5, 0, T0))); // next BMS stop in sequence
        List<Row> rows = run();
        assertThat(rows.get(1).status()).isEqualTo(Status.NO_BMS);
        assertThat(rows.get(1).actualCount()).isNull();
        assertThat(rows.get(1).sensorCount()).isEqualTo(14);
        assertThat(rows.get(2).actualCount()).isEqualTo(17); // sequence 1 -> 2: actual chain intact
        assertThat(rows.get(2).sensorCount()).isEqualTo(19);
    }

    @Test
    void aGapInTheBmsSequenceMakesTheActualCountUnknown() {
        stop(12, 0, 12, 0);
        trip.add(visit(1, new Bms(101, 3, 5, 0, -1, T0, 1), new Ir(1, 1, 5, 0, T0))); // sequence 2 missing
        Row r = run().get(1);
        assertThat(r.actualCount()).isNull();
        assertThat(r.status()).isEqualTo(Status.NO_BMS);
        assertThat(r.notes()).contains(PassengerLedger.BMS_SEQUENCE_GAP);
        assertThat(r.sensorCount()).isEqualTo(17);
    }

    @Test
    void readingsWithoutInAndOutDoNotGiveASensorCount() {
        stop(12, 0, 12, 0);
        trip.add(visit(1, new Bms(101, 2, 5, 0, -1, T0, 1), new Ir(2, 1, 5, 0, T0))); // one reading lacks in/out
        Row r = run().get(1);
        assertThat(r.sensorCount()).isNull();
        assertThat(r.sensorBoarded()).isNull();
        assertThat(r.notes()).contains(PassengerLedger.SENSOR_IN_OUT_MISSING);
    }

    @Test
    void severalIrReadingsBetweenTwoStopsAreAddedUp() {
        trip.add(visit(0, new Bms(100, 1, 12, 0, 12, T0, 1), new Ir(3, 3, 12, 0, T0))); // e.g. 5 + 4 + 3 in
        Row r = run().get(0);
        assertThat(r.sensorCount()).isEqualTo(12);
        assertThat(r.sensorBoarded()).isEqualTo(12);
    }

    @Test
    void countsMayReturnToZeroAfterEveryoneAlights() {
        stop(12, 0, 12, 0);
        stop(0, 12, 0, 12);
        Row r = run().get(1);
        assertThat(r.actualCount()).isZero();
        assertThat(r.sensorCount()).isZero();
        assertThat(r.status()).isEqualTo(Status.MATCH);
    }

    @Test
    void aNegativeCountIsInvalidNeverClampedAndBreaksOnlyItsOwnChain() {
        stop(5, 0, 5, 0);
        stop(0, 3, 0, 9);  // sensor: 5 - 9 = -4
        stop(1, 0, 1, 0);
        List<Row> rows = run();
        assertThat(rows.get(1).sensorCount()).isNull();
        assertThat(rows.get(1).notes()).contains(PassengerLedger.NEGATIVE_SENSOR_COUNT);
        assertThat(rows.get(1).actualCount()).isEqualTo(2);
        assertThat(rows.get(2).sensorCount()).isNull();
        assertThat(rows.get(2).actualCount()).isEqualTo(3);
    }

    // ---- trips --------------------------------------------------------------------------------------------

    @Test
    void aNewTripStartsFromZeroAndNeverInheritsThePreviousTrip() {
        stop(12, 0, 12, 0);
        stop(5, 0, 7, 0);   // trip 1 ends with 17 / 19
        trip.add(new Visit(3, "Depot", BigDecimal.ONE, BigDecimal.ONE, T0.plus(Duration.ofMinutes(40)), null,
                new Bms(103, 1, 4, 0, 4, T0, 1), new Ir(1, 1, 4, 0, T0)));
        Row r = run().get(2);
        assertThat(r.tripStartStopId()).isEqualTo(3L);
        assertThat(r.actualCount()).isEqualTo(4);
        assertThat(r.sensorCount()).isEqualTo(4);
        assertThat(r.notes()).contains(PassengerLedger.TRIP_START);
    }

    @Test
    void aTripWhoseStartIsNotSeenHasUnknownCounts() {
        trip.add(visit(0, new Bms(100, 4, 5, 0, 25, T0, 1), new Ir(1, 1, 5, 0, T0))); // mid-trip, sequence 4
        Row r = run().get(0);
        assertThat(r.tripStartStopId()).isNull();
        assertThat(r.actualCount()).isNull();
        assertThat(r.sensorCount()).isNull();
        assertThat(r.status()).isEqualTo(Status.NO_BMS);
        assertThat(r.notes()).contains(PassengerLedger.TRIP_START_UNKNOWN);
    }

    @Test
    void aLongGapWithoutASequenceOneStartsAnUnknownTrip() {
        stop(12, 0, 12, 0);
        trip.add(new Visit(2, "Later", BigDecimal.ONE, BigDecimal.ONE, T0.plus(Duration.ofHours(3)), null,
                new Bms(101, 2, 5, 0, 17, T0, 1), new Ir(1, 1, 5, 0, T0)));
        Row r = run().get(1);
        assertThat(r.tripStartStopId()).isNull();
        assertThat(r.actualCount()).isNull();
        assertThat(r.sensorCount()).isNull();
    }

    @Test
    void aSequenceThatGoesBackWithoutRestartingAtOneIsAnUnknownTrip() {
        stop(12, 0, 12, 0);
        stop(5, 0, 5, 0);
        trip.add(visit(2, new Bms(102, 2, 3, 0, -1, T0, 1), new Ir(1, 1, 3, 0, T0)));
        Row r = run().get(2);
        assertThat(r.actualCount()).isNull();
        assertThat(r.notes()).contains(PassengerLedger.BMS_SEQUENCE_RESTART, PassengerLedger.TRIP_START_UNKNOWN);
    }

    // ---- capacity -----------------------------------------------------------------------------------------

    @Test
    void capacityAlertsFireWhenACountFirstGoesOverAndAgainOnlyAfterItCameBack() {
        stop(40, 0, 40, 0);  // 40
        stop(6, 0, 6, 0);    // 46 over -> alert
        stop(1, 0, 1, 0);    // 47 still over -> no new alert
        stop(0, 10, 0, 10);  // 37
        stop(9, 0, 9, 0);    // 46 over again -> alert
        List<Row> rows = run();
        assertThat(rows).extracting(Row::actualCapacityAlert).containsExactly(false, true, false, false, true);
        assertThat(rows).extracting(Row::status).containsExactly(Status.MATCH, Status.OVER_CAPACITY,
                Status.OVER_CAPACITY, Status.MATCH, Status.OVER_CAPACITY);
        assertThat(rows.get(2).actualCount()).isEqualTo(47);
    }

    @Test
    void capacityFlagsAreReportedEvenWhenTheOtherCountIsMissing() {
        stop(50, 0, null, null);
        Row r = run().get(0);
        assertThat(r.status()).isEqualTo(Status.NO_SENSOR_COUNT);
        assertThat(r.actualOverCapacity()).isTrue();
        assertThat(r.actualOverCapacityBy()).isEqualTo(6);
    }

    @Test
    void reportedBmsCountDifferingFromTheChainIsNoted() {
        trip.add(visit(0, new Bms(100, 1, 12, 0, 13, T0, 2), new Ir(1, 1, 12, 0, T0)));
        Row r = run().get(0);
        assertThat(r.actualCount()).isEqualTo(12); // the formula, not the stored 13
        assertThat(r.notes()).contains(PassengerLedger.BMS_REPORTED_COUNT_DIFFERS, PassengerLedger.MULTIPLE_BMS_ROWS);
    }
}
