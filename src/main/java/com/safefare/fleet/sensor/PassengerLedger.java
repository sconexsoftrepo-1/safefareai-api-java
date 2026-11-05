package com.safefare.fleet.sensor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Stop-by-stop passenger counts from two independent sources. Pure calculation (no I/O), so every rule is unit-tested.
 *
 * <pre>
 * actualCount = previousActualCount + bmsBoarded    - bmsAlighted      (BMS: ground truth)
 * sensorCount = previousSensorCount + sensorBoarded - sensorAlighted   (IR door counter)
 * difference  = sensorCount - actualCount
 * </pre>
 * Each count carries forward only its own previous value; one source never feeds the other.
 *
 * <p><b>Trips.</b> A trip starts at a stop visit whose BMS row has stop_sequence 1: both counts start from 0 there (the
 * bus leaves the first stop of its route with only the people who boarded there). A trip whose start cannot be seen
 * has an UNKNOWN starting count, never 0: the first visits loaded, a visit after a gap longer than {@code tripGap}, or
 * a BMS sequence that goes back without restarting at 1. Counts of an unknown trip stay null until the next
 * stop_sequence 1. A previous trip's count is never carried into the next trip.
 *
 * <p><b>Missing data is never zero.</b>
 * <ul>
 *   <li>BMS: a visit without a BMS row has no actual count (NO_BMS). The actual chain continues when the next BMS row
 *       follows in sequence (the BMS did not report that visit as a route stop); a gap in stop_sequence means a BMS stop
 *       is missing, so the actual count is unknown until the next trip.</li>
 *   <li>IR: boarded / alighted are the sums of "in" / "out" of every active IR reading from the visit until the next
 *       visit. No readings, or a reading without both "in" and "out", makes that stop's movement unknown: the sensor
 *       count is unknown from there until the next trip.</li>
 *   <li>A count that would go below 0 is invalid input: it is reported as null (with a note), never clamped.</li>
 * </ul>
 *
 * <p><b>Capacity</b> is monitored, never enforced: counts above it are kept as they are and flagged.
 *
 * <p><b>Status precedence:</b> NO_BMS (no actual count) &gt; NO_SENSOR_COUNT (no sensor count) &gt;
 * OVER_CAPACITY_MISMATCH &gt; OVER_CAPACITY &gt; MISMATCH &gt; MATCH. A missing count is therefore never reported as
 * MATCH, and the capacity flags are returned separately even when a count is missing.
 */
public final class PassengerLedger {

    public enum Status { MATCH, MISMATCH, NO_BMS, NO_SENSOR_COUNT, OVER_CAPACITY, OVER_CAPACITY_MISMATCH }

    /** Notes explaining a null count or a data problem at a stop. */
    public static final String TRIP_START = "TRIP_START";
    public static final String TRIP_START_UNKNOWN = "TRIP_START_UNKNOWN";
    public static final String BMS_MISSING = "BMS_MISSING";
    public static final String BMS_SEQUENCE_GAP = "BMS_SEQUENCE_GAP";
    public static final String BMS_SEQUENCE_RESTART = "BMS_SEQUENCE_RESTART";
    public static final String MULTIPLE_BMS_ROWS = "MULTIPLE_BMS_ROWS";
    public static final String BMS_REPORTED_COUNT_DIFFERS = "BMS_REPORTED_COUNT_DIFFERS";
    public static final String ACTUAL_COUNT_UNKNOWN = "ACTUAL_COUNT_UNKNOWN";
    public static final String NEGATIVE_ACTUAL_COUNT = "NEGATIVE_ACTUAL_COUNT";
    public static final String SENSOR_READINGS_MISSING = "SENSOR_READINGS_MISSING";
    public static final String SENSOR_IN_OUT_MISSING = "SENSOR_IN_OUT_MISSING";
    public static final String SENSOR_COUNT_UNKNOWN = "SENSOR_COUNT_UNKNOWN";
    public static final String NEGATIVE_SENSOR_COUNT = "NEGATIVE_SENSOR_COUNT";

    /** The BMS row linked to a visit (latest one when several exist; {@code rows} = how many). */
    public record Bms(long bmsId, int stopSequence, int boarded, int alighted, int reportedCount, Instant recordedAt,
                      int rows) {
    }

    /**
     * IR readings from the visit until the next visit: {@code readings} active IR readings, of which
     * {@code withInOut} carry both "in" and "out"; {@code in} / {@code out} are their sums.
     */
    public record Ir(int readings, int withInOut, Integer in, Integer out, Instant lastReadingAt) {

        boolean complete() {
            return readings > 0 && withInOut == readings && in != null && out != null;
        }
    }

    /** One stop visit (dbo.stops) with its BMS row (may be null) and IR window. Input is in chronological order. */
    public record Visit(long stopId, String stopName, BigDecimal lat, BigDecimal lon, Instant stopVisitTime,
                        Integer countOfPeople, Bms bms, Ir ir) {
    }

    /** Computed counts of one visit. */
    public record Row(Visit visit, Long tripStartStopId, Integer actualCount, Integer sensorCount, Integer difference,
                      int busCapacity, boolean actualOverCapacity, boolean sensorOverCapacity, int actualOverCapacityBy,
                      int sensorOverCapacityBy, Status status, List<String> notes,
                      boolean actualCapacityAlert, boolean sensorCapacityAlert, boolean mismatchAlert) {

        public Integer bmsBoarded() {
            return visit.bms() == null ? null : visit.bms().boarded();
        }

        public Integer bmsAlighted() {
            return visit.bms() == null ? null : visit.bms().alighted();
        }

        /** Sensor boarded / alighted are reported only when every IR reading of the window carried them. */
        public Integer sensorBoarded() {
            return visit.ir().complete() ? visit.ir().in() : null;
        }

        public Integer sensorAlighted() {
            return visit.ir().complete() ? visit.ir().out() : null;
        }

        public boolean compared() {
            return actualCount != null && sensorCount != null;
        }
    }

    private final int capacity;
    private final Duration tripGap;
    private final int mismatchThreshold;

    public PassengerLedger(int capacity, Duration tripGap, int mismatchThreshold) {
        this.capacity = capacity;
        this.tripGap = tripGap;
        this.mismatchThreshold = mismatchThreshold;
    }

    public List<Row> compute(List<Visit> visits) {
        List<Row> out = new ArrayList<>(visits.size());
        Visit previous = null;
        Long tripStart = null;
        Integer actual = null;      // onboard after the last visit, BMS chain; null = unknown
        Integer sensor = null;      // onboard after the last visit, IR chain; null = unknown
        Integer lastSequence = null;
        int lastDifference = 0;     // difference at the last compared visit of the trip
        boolean actualWasOver = false;
        boolean sensorWasOver = false;

        for (Visit v : visits) {
            List<String> notes = new ArrayList<>();
            Bms bms = v.bms();
            boolean gap = previous != null && Duration.between(previous.stopVisitTime(), v.stopVisitTime()).compareTo(tripGap) > 0;

            // 1. Trip boundaries.
            if (bms != null && bms.stopSequence() == 1) {
                tripStart = v.stopId();
                actual = 0;
                sensor = 0;
                lastSequence = null;
                lastDifference = 0;
                actualWasOver = false;
                sensorWasOver = false;
                notes.add(TRIP_START);
            } else if (previous == null || gap
                    || (bms != null && lastSequence != null && bms.stopSequence() <= lastSequence)) {
                if (previous != null && !gap) {
                    notes.add(BMS_SEQUENCE_RESTART);
                }
                tripStart = null;
                actual = null;
                sensor = null;
                lastSequence = null;
                lastDifference = 0;
                actualWasOver = false;
                sensorWasOver = false;
            }
            if (tripStart == null) {
                notes.add(TRIP_START_UNKNOWN);
            }

            // 2. Actual count (BMS chain only).
            Integer actualCount = null;
            if (bms == null) {
                notes.add(BMS_MISSING);
            } else {
                if (bms.rows() > 1) {
                    notes.add(MULTIPLE_BMS_ROWS);
                }
                if (lastSequence != null && bms.stopSequence() > lastSequence + 1) {
                    notes.add(BMS_SEQUENCE_GAP); // a BMS stop is missing: its boardings are unknown
                    actual = null;
                }
                lastSequence = bms.stopSequence();
                if (actual == null) {
                    if (tripStart != null) {
                        notes.add(ACTUAL_COUNT_UNKNOWN);
                    }
                } else {
                    int next = actual + bms.boarded() - bms.alighted();
                    if (next < 0) {
                        notes.add(NEGATIVE_ACTUAL_COUNT);
                        actual = null;
                    } else {
                        actualCount = next;
                        actual = next;
                        if (next != bms.reportedCount()) {
                            notes.add(BMS_REPORTED_COUNT_DIFFERS);
                        }
                    }
                }
            }

            // 3. Sensor count (IR chain only).
            Integer sensorCount = null;
            Ir ir = v.ir();
            if (ir.readings() == 0) {
                notes.add(SENSOR_READINGS_MISSING);
                sensor = null;
            } else if (!ir.complete()) {
                notes.add(SENSOR_IN_OUT_MISSING);
                sensor = null;
            } else if (sensor == null) {
                if (tripStart != null) {
                    notes.add(SENSOR_COUNT_UNKNOWN);
                }
            } else {
                int next = sensor + ir.in() - ir.out();
                if (next < 0) {
                    notes.add(NEGATIVE_SENSOR_COUNT);
                    sensor = null;
                } else {
                    sensorCount = next;
                    sensor = next;
                }
            }

            // 4. Comparison and capacity (counts are never changed).
            Integer difference = actualCount != null && sensorCount != null ? sensorCount - actualCount : null;
            boolean actualOver = actualCount != null && actualCount > capacity;
            boolean sensorOver = sensorCount != null && sensorCount > capacity;
            Status status;
            if (actualCount == null) {
                status = Status.NO_BMS;
            } else if (sensorCount == null) {
                status = Status.NO_SENSOR_COUNT;
            } else if (actualOver || sensorOver) {
                status = difference != 0 ? Status.OVER_CAPACITY_MISMATCH : Status.OVER_CAPACITY;
            } else {
                status = difference != 0 ? Status.MISMATCH : Status.MATCH;
            }

            // 5. Alert triggers: entering over-capacity; a new discrepancy at this stop.
            boolean actualAlert = actualOver && !actualWasOver;
            boolean sensorAlert = sensorOver && !sensorWasOver;
            boolean mismatchAlert = difference != null && Math.abs(difference) >= mismatchThreshold
                    && difference != lastDifference;
            if (actualCount != null) {
                actualWasOver = actualOver;
            }
            if (sensorCount != null) {
                sensorWasOver = sensorOver;
            }
            if (difference != null) {
                lastDifference = difference;
            }

            out.add(new Row(v, tripStart, actualCount, sensorCount, difference, capacity, actualOver, sensorOver,
                    actualCount == null ? 0 : Math.max(0, actualCount - capacity),
                    sensorCount == null ? 0 : Math.max(0, sensorCount - capacity),
                    status, List.copyOf(notes), actualAlert, sensorAlert, mismatchAlert));
            previous = v;
        }
        return out;
    }
}
