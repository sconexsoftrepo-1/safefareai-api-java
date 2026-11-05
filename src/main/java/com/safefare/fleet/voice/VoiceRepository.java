package com.safefare.fleet.voice;

import com.safefare.fleet.common.persistence.Times;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** dbo.custom_voices rows from the vendor (9.2, 10.6), keyed by (tenant_id, vendor_voice_id). */
@Repository
public class VoiceRepository {

    public record Row(long id, Long vendorVoiceId, String name, BigDecimal fileSizeMb, String vendorPath,
                      String ftpBaseUrl, Long vendorUserId, Short importType, Instant vendorCreatedAt, Instant syncedAt) {
    }

    private static final String COLUMNS = """
            SELECT id, vendor_voice_id, name, file_size_mb, vendor_path, ftp_base_url, vendor_user_id, import_type,
                   vendor_created_at, synced_at FROM dbo.custom_voices
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public VoiceRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsert(long tenantId, long vendorVoiceId, String name, BigDecimal sizeMb, String path, String ftpBaseUrl,
                       Long vendorUserId, Integer importType, Instant createdAt) {
        jdbc.update("""
                MERGE dbo.custom_voices WITH (HOLDLOCK) AS t
                USING (SELECT :tenantId AS tenant_id, :voiceId AS vendor_voice_id) AS s
                   ON t.tenant_id = s.tenant_id AND t.vendor_voice_id = s.vendor_voice_id
                WHEN MATCHED THEN UPDATE SET name = COALESCE(:name, t.name), file_size_mb = COALESCE(:size, t.file_size_mb),
                     vendor_path = COALESCE(:path, t.vendor_path), ftp_base_url = COALESCE(:ftp, t.ftp_base_url),
                     vendor_user_id = COALESCE(:userId, t.vendor_user_id), import_type = COALESCE(:importType, t.import_type),
                     vendor_created_at = COALESCE(:createdAt, t.vendor_created_at), synced_at = :now, deleted_at = NULL
                WHEN NOT MATCHED THEN INSERT (tenant_id, vendor_voice_id, name, file_size_mb, vendor_path, ftp_base_url,
                                              vendor_user_id, import_type, vendor_created_at, source, synced_at)
                     VALUES (:tenantId, :voiceId, COALESCE(:name, CONCAT('Voice ', :voiceId)), :size, :path, :ftp, :userId,
                             :importType, :createdAt, 'VENDOR', :now);
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("voiceId", vendorVoiceId, Types.BIGINT)
                .addValue("name", truncate(name, 120), Types.VARCHAR).addValue("size", sizeMb, Types.DECIMAL)
                .addValue("path", truncate(path, 500), Types.VARCHAR).addValue("ftp", truncate(ftpBaseUrl, 300), Types.VARCHAR)
                .addValue("userId", vendorUserId, Types.BIGINT)
                .addValue("importType", importType == null ? null : importType.shortValue(), Types.SMALLINT)
                .addValue("createdAt", Times.utc(createdAt), Types.TIMESTAMP)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    /** Active vendor voices, optionally of one vendor user. */
    public List<Row> findActive(long tenantId, Long vendorUserId) {
        return jdbc.queryForList(COLUMNS + """
                 WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND vendor_voice_id IS NOT NULL
                   AND (:userId IS NULL OR vendor_user_id = :userId)
                 ORDER BY name, id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("userId", vendorUserId, Types.BIGINT))
                .stream().map(VoiceRepository::row).toList();
    }

    public Optional<Row> findActive(long tenantId, long id) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND deleted_at IS NULL",
                Map.of("tenantId", tenantId, "id", id)).stream().findFirst().map(VoiceRepository::row);
    }

    public Optional<Row> findByVendorId(long tenantId, long vendorVoiceId) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND vendor_voice_id = :voiceId",
                Map.of("tenantId", tenantId, "voiceId", vendorVoiceId)).stream().findFirst().map(VoiceRepository::row);
    }

    /** After a full 9.2 list of one vendor user: voices of that user it no longer contains are soft-deleted. */
    public void softDeleteMissing(long tenantId, long vendorUserId, Collection<Long> keep) {
        jdbc.update("""
                UPDATE dbo.custom_voices SET deleted_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND vendor_user_id = :userId AND deleted_at IS NULL
                  AND vendor_voice_id IS NOT NULL AND vendor_voice_id NOT IN (:keep)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("userId", vendorUserId, Types.BIGINT)
                .addValue("keep", keep.isEmpty() ? List.of(-1L) : keep)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    private static Row row(Map<String, Object> r) {
        return new Row(((Number) r.get("id")).longValue(),
                r.get("vendor_voice_id") == null ? null : ((Number) r.get("vendor_voice_id")).longValue(),
                (String) r.get("name"), (BigDecimal) r.get("file_size_mb"), (String) r.get("vendor_path"),
                (String) r.get("ftp_base_url"),
                r.get("vendor_user_id") == null ? null : ((Number) r.get("vendor_user_id")).longValue(),
                r.get("import_type") == null ? null : ((Number) r.get("import_type")).shortValue(),
                Times.fromJdbc(r.get("vendor_created_at")), Times.fromJdbc(r.get("synced_at")));
    }

    static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
