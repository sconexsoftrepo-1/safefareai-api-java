package com.safefare.fleet.video;

import com.safefare.fleet.common.persistence.Times;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** dbo.device_video_files (4.1) and dbo.video_export_jobs (4.4 / 4.5). */
@Repository
public class VideoRepository {

    public record FileRow(long id, long deviceId, short channel, Instant beginTime, Instant endTime, short dataType,
                          short streamType, BigDecimal fileSizeMb) {
    }

    public record ExportRow(long id, long deviceId, Long requestedBy, short channel, Instant startTime, Instant endTime,
                            short dataType, short streamType, String vendorUuid, String status, Short vendorStatus,
                            String vendorUrl, String error, Instant createdAt, Instant readyAt, Instant checkedAt) {
    }

    private static final String EXPORT_COLUMNS = """
            SELECT id, device_id, requested_by, channel, start_time, end_time, data_type, stream_type, vendor_uuid,
                   status, vendor_status, vendor_url, error, created_at, ready_at, checked_at FROM dbo.video_export_jobs
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public VideoRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsertFile(long tenantId, long deviceId, short channel, Instant begin, Instant end, short dataType,
                           short streamType, BigDecimal sizeMb) {
        jdbc.update("""
                MERGE dbo.device_video_files WITH (HOLDLOCK) AS t
                USING (SELECT :deviceId AS device_id, :channel AS channel, :begin AS begin_time, :end AS end_time,
                              :dataType AS data_type, :streamType AS stream_type) AS s
                   ON t.device_id = s.device_id AND t.channel = s.channel AND t.begin_time = s.begin_time
                  AND t.end_time = s.end_time AND t.data_type = s.data_type AND t.stream_type = s.stream_type
                WHEN MATCHED THEN UPDATE SET file_size_mb = COALESCE(:size, t.file_size_mb), synced_at = :now
                WHEN NOT MATCHED THEN INSERT (tenant_id, device_id, channel, begin_time, end_time, data_type, stream_type,
                                              file_size_mb, synced_at)
                     VALUES (:tenantId, :deviceId, :channel, :begin, :end, :dataType, :streamType, :size, :now);
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("channel", channel, Types.SMALLINT).addValue("begin", Times.utc(begin), Types.TIMESTAMP)
                .addValue("end", Times.utc(end), Types.TIMESTAMP).addValue("dataType", dataType, Types.SMALLINT)
                .addValue("streamType", streamType, Types.SMALLINT).addValue("size", sizeMb, Types.DECIMAL)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    /** Files overlapping [from, to), optionally on one channel. */
    public List<FileRow> files(long tenantId, long deviceId, Integer channel, Instant from, Instant to) {
        return jdbc.queryForList("""
                SELECT id, device_id, channel, begin_time, end_time, data_type, stream_type, file_size_mb
                FROM dbo.device_video_files
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId AND (:channel IS NULL OR channel = :channel)
                  AND begin_time < :to AND end_time > :from
                ORDER BY begin_time, channel
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("channel", channel == null ? null : channel.shortValue(), Types.SMALLINT)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP))
                .stream().map(r -> new FileRow(num(r.get("id")), num(r.get("device_id")), small(r.get("channel")),
                        Times.fromJdbc(r.get("begin_time")), Times.fromJdbc(r.get("end_time")), small(r.get("data_type")),
                        small(r.get("stream_type")), (BigDecimal) r.get("file_size_mb"))).toList();
    }

    public long insertExport(long tenantId, long deviceId, long requestedBy, short channel, Instant start, Instant end,
                             short dataType, short streamType, String vendorUuid) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.video_export_jobs (tenant_id, device_id, requested_by, channel, start_time, end_time,
                                                   data_type, stream_type, vendor_uuid, status)
                OUTPUT INSERTED.id
                VALUES (:tenantId, :deviceId, :requestedBy, :channel, :start, :end, :dataType, :streamType, :uuid, 'UPLOADING')
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("requestedBy", requestedBy, Types.BIGINT).addValue("channel", channel, Types.SMALLINT)
                .addValue("start", Times.utc(start), Types.TIMESTAMP).addValue("end", Times.utc(end), Types.TIMESTAMP)
                .addValue("dataType", dataType, Types.SMALLINT).addValue("streamType", streamType, Types.SMALLINT)
                .addValue("uuid", vendorUuid, Types.VARCHAR), Long.class);
    }

    public Optional<ExportRow> findExport(long tenantId, long id) {
        return jdbc.queryForList(EXPORT_COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id",
                Map.of("tenantId", tenantId, "id", id)).stream().findFirst().map(VideoRepository::export);
    }

    public Page<ExportRow> exports(long tenantId, Long deviceId, int pageNumber, int pageSize) {
        String where = " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND (:deviceId IS NULL OR device_id = :deviceId)";
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("offset", (pageNumber - 1) * pageSize).addValue("size", pageSize);
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.video_export_jobs" + where, p, Long.class);
        List<ExportRow> rows = jdbc.queryForList(EXPORT_COLUMNS + where
                + " ORDER BY created_at DESC, id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(VideoRepository::export).toList();
        return new PageImpl<>(rows, PageRequest.of(pageNumber - 1, pageSize), total);
    }

    /** Jobs still waiting for the terminal's upload, oldest first (status polling). */
    public List<Long> openExportIds(long tenantId, Instant createdAfter, int limit) {
        return jdbc.queryForList("""
                SELECT TOP (:limit) id FROM dbo.video_export_jobs
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND status IN ('REQUESTED', 'UPLOADING') AND vendor_uuid IS NOT NULL
                  AND created_at >= :createdAfter
                ORDER BY created_at, id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("limit", limit)
                .addValue("createdAfter", Times.utc(createdAfter), Types.TIMESTAMP), Long.class);
    }

    public void updateExport(long tenantId, long id, String status, Short vendorStatus, String url, String error) {
        jdbc.update("""
                UPDATE dbo.video_export_jobs
                SET status = :status, vendor_status = :vendorStatus, vendor_url = COALESCE(:url, vendor_url),
                    error = :error, checked_at = :now,
                    ready_at = CASE WHEN :status = 'READY' AND ready_at IS NULL THEN :now ELSE ready_at END
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("id", id, Types.BIGINT)
                .addValue("status", status, Types.VARCHAR).addValue("vendorStatus", vendorStatus, Types.SMALLINT)
                .addValue("url", url == null || url.length() > 1000 ? null : url, Types.VARCHAR)
                .addValue("error", error, Types.VARCHAR).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    private static ExportRow export(Map<String, Object> r) {
        return new ExportRow(num(r.get("id")), num(r.get("device_id")),
                r.get("requested_by") == null ? null : num(r.get("requested_by")), small(r.get("channel")),
                Times.fromJdbc(r.get("start_time")), Times.fromJdbc(r.get("end_time")), small(r.get("data_type")),
                small(r.get("stream_type")), (String) r.get("vendor_uuid"), (String) r.get("status"),
                r.get("vendor_status") == null ? null : small(r.get("vendor_status")), (String) r.get("vendor_url"),
                (String) r.get("error"), Times.fromJdbc(r.get("created_at")), Times.fromJdbc(r.get("ready_at")),
                Times.fromJdbc(r.get("checked_at")));
    }

    private static long num(Object o) {
        return ((Number) o).longValue();
    }

    private static short small(Object o) {
        return ((Number) o).shortValue();
    }
}
