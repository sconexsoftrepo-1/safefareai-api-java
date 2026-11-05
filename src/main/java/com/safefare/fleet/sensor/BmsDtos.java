package com.safefare.fleet.sensor;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Actual passenger counts from dbo.BMS and their stop-wise comparison with the sensor counts. Times are UTC. */
public final class BmsDtos {

    private BmsDtos() {
    }

    /** One dbo.BMS row: the actual count at a stop visit, exactly as stored. */
    public record BmsRowDto(long bmsId, long tenantId, long deviceId, long stopId, int stopSequence, String stopName,
                            BigDecimal lat, BigDecimal lon, Instant stopVisitTime, int passengersBoarded,
                            int passengersAlighted,
                            @Schema(description = "Actual passengers on board after this stop") int passengerCount) {
    }

    public record DeviceBmsDto(long deviceId, String deviceName, String terminalNo, Instant fromUtc, Instant toUtc,
                               int rowCount, boolean truncated, List<BmsRowDto> rows) {
    }

    /**
     * What the IR sensor says for one stop visit.
     *
     * @param count       onboard value the sensor itself reported at the visit (dbo.stops.count_of_people); null when no
     *                    valid IR reading. Informational: the comparison uses sensorCount
     * @param boarded     sum of "in" of the IR readings from the visit until the next visit; null unless every reading
     *                    carries "in" and "out"
     * @param alighted    sum of "out" of those readings; null likewise
     * @param readings    number of active IR readings in that window
     * @param sensorCount passengers on board by the sensor's own chain: previous sensorCount + boarded - alighted
     *                    (0 before the first stop of a trip); null when unknown
     */
    public record SensorSideDto(Integer count, Integer boarded, Integer alighted, int readings, Integer sensorCount) {
    }

    /**
     * What BMS says for the visit (latest BMS row linked to it). rows &gt; 1 means several BMS rows point at the visit.
     *
     * @param passengerCount onboard count as recorded in the BMS row (unchanged source value)
     * @param actualCount    passengers on board by the BMS chain: previous actualCount + boarded - alighted (0 before
     *                       stop_sequence 1); null when unknown
     */
    public record BmsSideDto(long bmsId, int stopSequence, int boarded, int alighted, int passengerCount,
                             Instant recordedAt, int rows, Integer actualCount) {
    }

    /** sensor minus BMS (count = sensorCount - actualCount); null where either side is missing. */
    public record DifferenceDto(Integer count, Integer boarded, Integer alighted) {
    }

    /**
     * One stop visit. status and comparisonStatus carry the same value. Precedence: NO_BMS (no actual count) &gt;
     * NO_SENSOR_COUNT &gt; OVER_CAPACITY_MISMATCH &gt; OVER_CAPACITY &gt; MISMATCH &gt; MATCH.
     */
    public record StopComparisonDto(long stopId, String stopName, BigDecimal lat, BigDecimal lon, Instant stopVisitTime,
                                    @Schema(description = "stop_id of the trip's first stop (BMS stop_sequence 1); "
                                            + "null when the trip start is unknown") Long tripStartStopId,
                                    SensorSideDto sensor, BmsSideDto bms, DifferenceDto difference,
                                    @Schema(allowableValues = {"MATCH", "MISMATCH", "NO_BMS", "NO_SENSOR_COUNT",
                                            "OVER_CAPACITY", "OVER_CAPACITY_MISMATCH"}) String status,
                                    @Schema(allowableValues = {"MATCH", "MISMATCH", "NO_BMS", "NO_SENSOR_COUNT",
                                            "OVER_CAPACITY", "OVER_CAPACITY_MISMATCH"}) String comparisonStatus,
                                    PassengerDtos.CapacityDto capacity,
                                    @Schema(description = "Why a count is missing, or a data problem: TRIP_START, "
                                            + "TRIP_START_UNKNOWN, BMS_MISSING, BMS_SEQUENCE_GAP, BMS_SEQUENCE_RESTART, "
                                            + "MULTIPLE_BMS_ROWS, BMS_REPORTED_COUNT_DIFFERS, ACTUAL_COUNT_UNKNOWN, "
                                            + "NEGATIVE_ACTUAL_COUNT, SENSOR_READINGS_MISSING, SENSOR_IN_OUT_MISSING, "
                                            + "SENSOR_COUNT_UNKNOWN, NEGATIVE_SENSOR_COUNT")
                                    List<String> notes) {
    }

    /**
     * Accuracy of the sensor count against the BMS actual count over the visits that have both counts.
     * Boarded / alighted totals are sums of events (meaningful); onboard counts are never summed.
     */
    public record ComparisonSummaryDto(int visits, int visitsWithBms, int compared, int exactMatches, int mismatches,
                                       int overCapacityStops, int missingBmsStops, int missingSensorStops,
                                       @Schema(description = "exactMatches / compared * 100; null when nothing compared")
                                       Double matchRatePct,
                                       @Schema(description = "Mean |sensorCount - actualCount| over compared visits")
                                       Double meanAbsoluteError, Integer maxAbsoluteError,
                                       long bmsTotalBoarded, Long sensorTotalBoarded,
                                       long bmsTotalAlighted, Long sensorTotalAlighted) {
    }

    public record StopComparisonReportDto(long deviceId, String deviceName, String terminalNo, Instant fromUtc,
                                          Instant toUtc, int busCapacity,
                                          @Schema(allowableValues = {"VEHICLE", "DEFAULT"}) String capacitySource,
                                          ComparisonSummaryDto summary, boolean truncated,
                                          List<StopComparisonDto> stops) {
    }
}
