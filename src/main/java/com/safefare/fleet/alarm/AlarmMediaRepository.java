package com.safefare.fleet.alarm;

import com.safefare.fleet.vendor.MediaUrls;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Vendor attachment links (5.1 aviPath / imagePath) recorded in alarm_media with status PENDING.
 * Copying them to S3 is a later step; the vendor links may expire.
 */
@Repository
public class AlarmMediaRepository {

    public record MediaLinks(String videoUrl, String imageUrl) {
    }

    private static final String INSERT = """
            INSERT INTO dbo.alarm_media (tenant_id, alarm_id, alarm_time, media_type, vendor_url, status)
            SELECT :tenantId, :alarmId, :alarmTime, :mediaType, :url, 'PENDING'
            WHERE NOT EXISTS (SELECT 1 FROM dbo.alarm_media WITH (UPDLOCK, HOLDLOCK)
                              WHERE alarm_id = :alarmId AND alarm_time = :alarmTime
                                AND media_type = :mediaType AND vendor_url = :url)
            """;

    private static final String SELECT = """
            SELECT alarm_id, media_type, vendor_url FROM dbo.alarm_media
            WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND alarm_id IN (:ids) AND vendor_url IS NOT NULL
            """;

    private static final int MAX_URL = 1000;

    private final NamedParameterJdbcTemplate jdbc;
    private final MediaUrls urls;

    public AlarmMediaRepository(NamedParameterJdbcTemplate jdbc, MediaUrls urls) {
        this.jdbc = jdbc;
        this.urls = urls;
    }

    public void addLink(long tenantId, long alarmId, Instant alarmTime, String mediaType, String url) {
        if (url == null || url.isBlank() || url.length() > MAX_URL) {
            return;
        }
        jdbc.update(INSERT, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("alarmId", alarmId, Types.BIGINT)
                .addValue("alarmTime", LocalDateTime.ofInstant(alarmTime, ZoneOffset.UTC), Types.TIMESTAMP)
                .addValue("mediaType", mediaType, Types.VARCHAR).addValue("url", url, Types.VARCHAR));
    }

    public Map<Long, MediaLinks> links(long tenantId, Collection<Long> alarmIds) {
        Map<Long, MediaLinks> result = new HashMap<>();
        if (alarmIds.isEmpty()) {
            return result;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(SELECT,
                new MapSqlParameterSource("tenantId", tenantId).addValue("ids", alarmIds));
        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("alarm_id")).longValue();
            MediaLinks current = result.getOrDefault(id, new MediaLinks(null, null));
            String url = urls.resolve((String) row.get("vendor_url"));
            result.put(id, "VIDEO".equals(row.get("media_type"))
                    ? new MediaLinks(url, current.imageUrl()) : new MediaLinks(current.videoUrl(), url));
        }
        return result;
    }
}
