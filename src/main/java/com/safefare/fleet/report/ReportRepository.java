package com.safefare.fleet.report;

import com.safefare.fleet.common.persistence.Times;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Report data from the vendor (5.2, 5.3, 5.5, 5.6), each keyed so that re-reading a period updates rows:
 * activity periods by (device, kind, start), mileage by (device, period), media by (device, file path).
 */
@Repository
public class ReportRepository {

    public record ActivityRow(long id, long deviceId, String terminalNo, String deviceName, String kind,
                              Instant startTime, Instant endTime, Integer durationSeconds, String durationText,
                              String deviceType) {
    }

    public record MileageRow(long id, long deviceId, String terminalNo, String deviceName, LocalDate periodStart,
                             LocalDate periodEnd, BigDecimal distanceKm, BigDecimal startMileageKm,
                             BigDecimal endMileageKm, String plateColor) {
    }

    public record MediaRow(long id, long deviceId, String terminalNo, String deviceName, Integer channel, int mediaType,
                           Integer triggerType, String operatorUser, Instant capturedAt, Double lat, Double lon,
                           Instant startTime, Instant endTime, String filePath, String previewUrl) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public ReportRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- 5.2 / 5.5 ----------------------------------------------------------------------------------

    public void upsertActivity(long tenantId, long deviceId, String kind, Instant start, Instant end,
                               Integer durationSeconds, String durationText, String deviceType) {
        jdbc.update("""
                MERGE dbo.device_activity_periods WITH (HOLDLOCK) AS t
                USING (SELECT :deviceId AS device_id, :kind AS kind, :start AS start_time) AS s
                   ON t.device_id = s.device_id AND t.kind = s.kind AND t.start_time = s.start_time
                WHEN MATCHED THEN UPDATE SET end_time = COALESCE(:end, t.end_time),
                     duration_seconds = COALESCE(:seconds, t.duration_seconds),
                     duration_text = COALESCE(:text, t.duration_text), device_type = COALESCE(:deviceType, t.device_type),
                     synced_at = :now
                WHEN NOT MATCHED THEN INSERT (tenant_id, device_id, kind, start_time, end_time, duration_seconds,
                                              duration_text, device_type, synced_at)
                     VALUES (:tenantId, :deviceId, :kind, :start, :end, :seconds, :text, :deviceType, :now);
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("kind", kind, Types.VARCHAR).addValue("start", Times.utc(start), Types.TIMESTAMP)
                .addValue("end", Times.utc(end), Types.TIMESTAMP).addValue("seconds", durationSeconds, Types.INTEGER)
                .addValue("text", truncate(durationText, 40), Types.VARCHAR)
                .addValue("deviceType", truncate(deviceType, 60), Types.VARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    public Page<ActivityRow> activities(long tenantId, String kind, Collection<Long> deviceIds, Instant from, Instant to,
                                        int pageNumber, int pageSize) {
        String where = """
                 FROM dbo.device_activity_periods a JOIN dbo.devices d ON d.tenant_id = a.tenant_id AND d.id = a.device_id
                 WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.kind = :kind AND a.device_id IN (:deviceIds)
                   AND a.start_time >= :from AND a.start_time < :to
                """;
        MapSqlParameterSource p = paged(tenantId, deviceIds, pageNumber, pageSize)
                .addValue("kind", kind, Types.VARCHAR).addValue("from", Times.utc(from), Types.TIMESTAMP)
                .addValue("to", Times.utc(to), Types.TIMESTAMP);
        long total = jdbc.queryForObject("SELECT COUNT(*)" + where, p, Long.class);
        List<ActivityRow> rows = jdbc.queryForList("""
                SELECT a.id, a.device_id, d.terminal_no, d.name, a.kind, a.start_time, a.end_time, a.duration_seconds,
                       a.duration_text, a.device_type""" + where
                + " ORDER BY a.start_time DESC, a.id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p).stream()
                .map(r -> new ActivityRow(num(r.get("id")), num(r.get("device_id")), (String) r.get("terminal_no"),
                        (String) r.get("name"), (String) r.get("kind"), Times.fromJdbc(r.get("start_time")),
                        Times.fromJdbc(r.get("end_time")), integer(r.get("duration_seconds")),
                        (String) r.get("duration_text"), (String) r.get("device_type"))).toList();
        return new PageImpl<>(rows, PageRequest.of(pageNumber - 1, pageSize), total);
    }

    // ---- 5.6 ----------------------------------------------------------------------------------------

    public void upsertMileage(long tenantId, long deviceId, LocalDate start, LocalDate end, BigDecimal distance,
                              BigDecimal startMileage, BigDecimal endMileage, String plateColor) {
        jdbc.update("""
                MERGE dbo.device_mileage_reports WITH (HOLDLOCK) AS t
                USING (SELECT :deviceId AS device_id, :start AS period_start, :end AS period_end) AS s
                   ON t.device_id = s.device_id AND t.period_start = s.period_start AND t.period_end = s.period_end
                WHEN MATCHED THEN UPDATE SET distance_km = COALESCE(:distance, t.distance_km),
                     start_mileage_km = COALESCE(:startMileage, t.start_mileage_km),
                     end_mileage_km = COALESCE(:endMileage, t.end_mileage_km),
                     plate_color = COALESCE(:plateColor, t.plate_color), synced_at = :now
                WHEN NOT MATCHED THEN INSERT (tenant_id, device_id, period_start, period_end, distance_km, start_mileage_km,
                                              end_mileage_km, plate_color, synced_at)
                     VALUES (:tenantId, :deviceId, :start, :end, :distance, :startMileage, :endMileage, :plateColor, :now);
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("start", Date.valueOf(start), Types.DATE).addValue("end", Date.valueOf(end), Types.DATE)
                .addValue("distance", distance, Types.DECIMAL).addValue("startMileage", startMileage, Types.DECIMAL)
                .addValue("endMileage", endMileage, Types.DECIMAL).addValue("plateColor", truncate(plateColor, 30), Types.VARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    public List<MileageRow> mileage(long tenantId, Collection<Long> deviceIds, LocalDate start, LocalDate end) {
        return jdbc.queryForList("""
                SELECT m.id, m.device_id, d.terminal_no, d.name, m.period_start, m.period_end, m.distance_km,
                       m.start_mileage_km, m.end_mileage_km, m.plate_color
                FROM dbo.device_mileage_reports m JOIN dbo.devices d ON d.tenant_id = m.tenant_id AND d.id = m.device_id
                WHERE (:tenantId = 0 OR m.tenant_id = :tenantId) AND m.device_id IN (:deviceIds) AND m.period_start = :start AND m.period_end = :end
                ORDER BY d.name, m.id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("deviceIds", ids(deviceIds))
                .addValue("start", Date.valueOf(start), Types.DATE).addValue("end", Date.valueOf(end), Types.DATE))
                .stream().map(r -> new MileageRow(num(r.get("id")), num(r.get("device_id")), (String) r.get("terminal_no"),
                        (String) r.get("name"), ((Date) r.get("period_start")).toLocalDate(),
                        ((Date) r.get("period_end")).toLocalDate(), (BigDecimal) r.get("distance_km"),
                        (BigDecimal) r.get("start_mileage_km"), (BigDecimal) r.get("end_mileage_km"),
                        (String) r.get("plate_color"))).toList();
    }

    // ---- 5.3 ----------------------------------------------------------------------------------------

    public void upsertMedia(long tenantId, long deviceId, Integer channel, int mediaType, Integer triggerType,
                            String operatorUser, Instant capturedAt, Double lat, Double lon, Instant start, Instant end,
                            String filePath, String previewUrl) {
        jdbc.update("""
                MERGE dbo.device_media WITH (HOLDLOCK) AS t
                USING (SELECT :deviceId AS device_id, :filePath AS file_path) AS s
                   ON t.device_id = s.device_id AND t.file_path = s.file_path
                WHEN MATCHED THEN UPDATE SET channel = COALESCE(:channel, t.channel), media_type = :mediaType,
                     trigger_type = COALESCE(:triggerType, t.trigger_type),
                     operator_user = COALESCE(:operatorUser, t.operator_user),
                     captured_at = COALESCE(:capturedAt, t.captured_at), lat = COALESCE(:lat, t.lat),
                     lon = COALESCE(:lon, t.lon), start_time = COALESCE(:start, t.start_time),
                     end_time = COALESCE(:end, t.end_time), preview_url = COALESCE(:previewUrl, t.preview_url),
                     synced_at = :now
                WHEN NOT MATCHED THEN INSERT (tenant_id, device_id, channel, media_type, trigger_type, operator_user,
                                              captured_at, lat, lon, start_time, end_time, file_path, preview_url, synced_at)
                     VALUES (:tenantId, :deviceId, :channel, :mediaType, :triggerType, :operatorUser, :capturedAt, :lat,
                             :lon, :start, :end, :filePath, :previewUrl, :now);
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("channel", channel == null ? null : channel.shortValue(), Types.SMALLINT)
                .addValue("mediaType", (short) mediaType, Types.SMALLINT)
                .addValue("triggerType", triggerType == null ? null : triggerType.shortValue(), Types.SMALLINT)
                .addValue("operatorUser", truncate(operatorUser, 100), Types.VARCHAR)
                .addValue("capturedAt", Times.utc(capturedAt), Types.TIMESTAMP)
                .addValue("lat", lat, Types.DOUBLE).addValue("lon", lon, Types.DOUBLE)
                .addValue("start", Times.utc(start), Types.TIMESTAMP).addValue("end", Times.utc(end), Types.TIMESTAMP)
                .addValue("filePath", filePath, Types.VARCHAR).addValue("previewUrl", truncate(previewUrl, 1000), Types.VARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    public Page<MediaRow> media(long tenantId, Collection<Long> deviceIds, int mediaType, Instant from, Instant to,
                                int pageNumber, int pageSize) {
        String where = """
                 FROM dbo.device_media m JOIN dbo.devices d ON d.tenant_id = m.tenant_id AND d.id = m.device_id
                 WHERE (:tenantId = 0 OR m.tenant_id = :tenantId) AND m.device_id IN (:deviceIds) AND m.media_type = :mediaType
                   AND m.captured_at >= :from AND m.captured_at < :to
                """;
        MapSqlParameterSource p = paged(tenantId, deviceIds, pageNumber, pageSize)
                .addValue("mediaType", (short) mediaType, Types.SMALLINT)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP);
        long total = jdbc.queryForObject("SELECT COUNT(*)" + where, p, Long.class);
        List<MediaRow> rows = jdbc.queryForList("""
                SELECT m.id, m.device_id, d.terminal_no, d.name, m.channel, m.media_type, m.trigger_type, m.operator_user,
                       m.captured_at, m.lat, m.lon, m.start_time, m.end_time, m.file_path, m.preview_url""" + where
                + " ORDER BY m.captured_at DESC, m.id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p).stream()
                .map(r -> new MediaRow(num(r.get("id")), num(r.get("device_id")), (String) r.get("terminal_no"),
                        (String) r.get("name"), integer(r.get("channel")), ((Number) r.get("media_type")).intValue(),
                        integer(r.get("trigger_type")), (String) r.get("operator_user"),
                        Times.fromJdbc(r.get("captured_at")), (Double) r.get("lat"), (Double) r.get("lon"),
                        Times.fromJdbc(r.get("start_time")), Times.fromJdbc(r.get("end_time")),
                        (String) r.get("file_path"), (String) r.get("preview_url"))).toList();
        return new PageImpl<>(rows, PageRequest.of(pageNumber - 1, pageSize), total);
    }

    private static MapSqlParameterSource paged(long tenantId, Collection<Long> deviceIds, int pageNumber, int pageSize) {
        return new MapSqlParameterSource("tenantId", tenantId).addValue("deviceIds", ids(deviceIds))
                .addValue("offset", (pageNumber - 1) * pageSize).addValue("size", pageSize);
    }

    private static Collection<Long> ids(Collection<Long> deviceIds) {
        return deviceIds.isEmpty() ? List.of(-1L) : deviceIds;
    }

    private static long num(Object o) {
        return ((Number) o).longValue();
    }

    private static Integer integer(Object o) {
        return o == null ? null : ((Number) o).intValue();
    }

    static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
