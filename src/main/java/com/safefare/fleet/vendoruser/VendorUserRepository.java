package com.safefare.fleet.vendoruser;

import com.safefare.fleet.common.persistence.Times;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * dbo.vendor_users: vendor platform accounts (6.x), keyed by (tenant_id, vendor_user_id). A vendor field
 * that is null never overwrites a stored value; a user the vendor returns again is revived.
 */
@Repository
public class VendorUserRepository {

    public record Row(long id, long vendorUserId, Long parentVendorUserId, String userName, String name, String email,
                      String phone, String whiteIp, String remark, Integer weight, boolean keyOwner, Instant syncedAt) {
    }

    /** Vendor values for one user; {@code keyOwner} marks the account that owns the API key (6.6). */
    public record Values(long vendorUserId, Long parentVendorUserId, String userName, String name, String email,
                         String phone, String whiteIp, String remark, Integer weight, boolean keyOwner) {
    }

    private static final String MERGE = """
            MERGE dbo.vendor_users WITH (HOLDLOCK) AS t
            USING (SELECT :tenantId AS tenant_id, :vendorUserId AS vendor_user_id) AS s
               ON t.tenant_id = s.tenant_id AND t.vendor_user_id = s.vendor_user_id
            WHEN MATCHED THEN UPDATE SET
                parent_vendor_user_id = COALESCE(:parentId, t.parent_vendor_user_id),
                user_name = COALESCE(:userName, t.user_name),
                name = COALESCE(:name, t.name),
                email = COALESCE(:email, t.email),
                phone = COALESCE(:phone, t.phone),
                white_ip = COALESCE(:whiteIp, t.white_ip),
                remark = COALESCE(:remark, t.remark),
                weight = COALESCE(:weight, t.weight),
                is_key_owner = CASE WHEN :keyOwner = 1 THEN 1 ELSE t.is_key_owner END,
                synced_at = :now, deleted_at = NULL
            WHEN NOT MATCHED THEN INSERT
                (tenant_id, vendor_user_id, parent_vendor_user_id, user_name, name, email, phone, white_ip, remark,
                 weight, is_key_owner, synced_at)
            VALUES (:tenantId, :vendorUserId, :parentId, :userName, :name, :email, :phone, :whiteIp, :remark,
                    :weight, :keyOwner, :now);
            """;

    private static final String COLUMNS = """
            SELECT id, vendor_user_id, parent_vendor_user_id, user_name, name, email, phone, white_ip, remark, weight,
                   is_key_owner, synced_at FROM dbo.vendor_users
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public VendorUserRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsert(long tenantId, Values v) {
        jdbc.update(MERGE, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT)
                .addValue("vendorUserId", v.vendorUserId(), Types.BIGINT)
                .addValue("parentId", v.parentVendorUserId(), Types.BIGINT)
                .addValue("userName", truncate(v.userName(), 100), Types.VARCHAR)
                .addValue("name", truncate(v.name(), 150), Types.VARCHAR)
                .addValue("email", truncate(v.email(), 320), Types.NVARCHAR)
                .addValue("phone", truncate(v.phone(), 30), Types.VARCHAR)
                .addValue("whiteIp", truncate(v.whiteIp(), 300), Types.VARCHAR)
                .addValue("remark", truncate(v.remark(), 500), Types.VARCHAR)
                .addValue("weight", v.weight(), Types.INTEGER)
                .addValue("keyOwner", v.keyOwner() ? 1 : 0, Types.BIT)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    public List<Row> findActive(long tenantId) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL ORDER BY user_name, id",
                Map.of("tenantId", tenantId)).stream().map(VendorUserRepository::row).toList();
    }

    public Optional<Row> findActive(long tenantId, long id) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND deleted_at IS NULL",
                Map.of("tenantId", tenantId, "id", id)).stream().findFirst().map(VendorUserRepository::row);
    }

    public Optional<Row> findByVendorId(long tenantId, long vendorUserId) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND vendor_user_id = :vendorUserId",
                Map.of("tenantId", tenantId, "vendorUserId", vendorUserId)).stream().findFirst().map(VendorUserRepository::row);
    }

    public Optional<Row> findKeyOwner(long tenantId) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND is_key_owner = 1 AND deleted_at IS NULL",
                Map.of("tenantId", tenantId)).stream().findFirst().map(VendorUserRepository::row);
    }

    /** Soft-deletes active users that are not in {@code keep} (a full 6.4 tree was received). */
    public int softDeleteMissing(long tenantId, Collection<Long> keepVendorIds) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP)
                .addValue("keep", keepVendorIds.isEmpty() ? List.of(-1L) : keepVendorIds);
        return jdbc.update("""
                UPDATE dbo.vendor_users SET deleted_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND is_key_owner = 0
                  AND vendor_user_id NOT IN (:keep)
                """, p);
    }

    public void softDelete(long tenantId, Collection<Long> vendorUserIds) {
        if (vendorUserIds.isEmpty()) {
            return;
        }
        jdbc.update("UPDATE dbo.vendor_users SET deleted_at = :now WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND vendor_user_id IN (:ids)",
                new MapSqlParameterSource("tenantId", tenantId).addValue("ids", vendorUserIds)
                        .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    private static Row row(Map<String, Object> r) {
        return new Row(((Number) r.get("id")).longValue(), ((Number) r.get("vendor_user_id")).longValue(),
                r.get("parent_vendor_user_id") == null ? null : ((Number) r.get("parent_vendor_user_id")).longValue(),
                (String) r.get("user_name"), (String) r.get("name"), (String) r.get("email"), (String) r.get("phone"),
                (String) r.get("white_ip"), (String) r.get("remark"),
                r.get("weight") == null ? null : ((Number) r.get("weight")).intValue(),
                Boolean.TRUE.equals(r.get("is_key_owner")), Times.fromJdbc(r.get("synced_at")));
    }

    static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
