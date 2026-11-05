package com.safefare.fleet.geofence;

import com.safefare.fleet.common.persistence.Times;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * dbo.geofences keyed by (tenant_id, vendor_path_id), with dbo.geofence_points (ordered vertices) and
 * dbo.geofence_bindings (local group / device ids). Points and bindings are replaced as a whole when the
 * vendor returns them; a null vendor field never overwrites a stored value.
 */
@Repository
public class GeofenceRepository {

    public record Values(long vendorPathId, String name, String shapeType, String color, Short areaType,
                         String ruleTypes, Short ruleParam, Integer maxSpeed, String paramText, Short selectType,
                         String selectIds, Short threshold, String issued, Boolean global, Long vendorUserId) {
    }

    public record Point(double lat, double lon) {
    }

    public record Binding(String targetType, long targetId) {
    }

    public record Row(long id, Long vendorPathId, String name, String shapeType, String color, short areaType,
                      String ruleTypes, Short ruleParam, Integer maxSpeed, String paramText, Short selectType,
                      String selectIds, Short threshold, String issued, Boolean global, Long vendorUserId,
                      Instant syncedAt, List<Point> points, List<Binding> bindings) {
    }

    private static final String COLUMNS = """
            SELECT id, vendor_path_id, name, shape_type, color, area_type, rule_types, rule_param, max_speed, param_text,
                   select_type, select_ids, threshold, issued, is_global, vendor_user_id, synced_at FROM dbo.geofences
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public GeofenceRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts or updates by vendor path id and returns the local id. */
    public long upsert(long tenantId, Long createdBy, Values v) {
        return jdbc.queryForObject("""
                MERGE dbo.geofences WITH (HOLDLOCK) AS t
                USING (SELECT :tenantId AS tenant_id, :pathId AS vendor_path_id) AS s
                   ON t.tenant_id = s.tenant_id AND t.vendor_path_id = s.vendor_path_id
                WHEN MATCHED THEN UPDATE SET name = COALESCE(:name, t.name), shape_type = COALESCE(:shape, t.shape_type),
                     color = COALESCE(:color, t.color), area_type = COALESCE(:areaType, t.area_type),
                     rule_types = COALESCE(:ruleTypes, t.rule_types), rule_param = COALESCE(:ruleParam, t.rule_param),
                     max_speed = COALESCE(:maxSpeed, t.max_speed), param_text = COALESCE(:paramText, t.param_text),
                     select_type = COALESCE(:selectType, t.select_type), select_ids = COALESCE(:selectIds, t.select_ids),
                     threshold = COALESCE(:threshold, t.threshold), issued = COALESCE(:issued, t.issued),
                     is_global = COALESCE(:global, t.is_global), vendor_user_id = COALESCE(:userId, t.vendor_user_id),
                     synced_at = :now, updated_at = :now, deleted_at = NULL
                WHEN NOT MATCHED THEN INSERT (tenant_id, vendor_path_id, name, shape_type, color, area_type, rule_types,
                                              rule_param, max_speed, param_text, select_type, select_ids, threshold,
                                              issued, is_global, vendor_user_id, created_by, synced_at)
                     VALUES (:tenantId, :pathId, COALESCE(:name, CONCAT('Fence ', :pathId)), COALESCE(:shape, 'AREA'),
                             COALESCE(:color, '#1e90ff'), COALESCE(:areaType, 0), :ruleTypes, :ruleParam, :maxSpeed,
                             :paramText, :selectType, :selectIds, :threshold, :issued, :global, :userId, :createdBy, :now)
                OUTPUT inserted.id;
                """, new MapSqlParameterSource()
                .addValue("tenantId", tenantId, Types.BIGINT).addValue("pathId", v.vendorPathId(), Types.BIGINT)
                .addValue("name", truncate(v.name(), 150), Types.VARCHAR).addValue("shape", v.shapeType(), Types.VARCHAR)
                .addValue("color", v.color(), Types.VARCHAR).addValue("areaType", v.areaType(), Types.SMALLINT)
                .addValue("ruleTypes", truncate(v.ruleTypes(), 30), Types.VARCHAR)
                .addValue("ruleParam", v.ruleParam(), Types.SMALLINT).addValue("maxSpeed", v.maxSpeed(), Types.INTEGER)
                .addValue("paramText", truncate(v.paramText(), 400), Types.NVARCHAR)
                .addValue("selectType", v.selectType(), Types.SMALLINT).addValue("selectIds", v.selectIds(), Types.NVARCHAR)
                .addValue("threshold", v.threshold(), Types.SMALLINT).addValue("issued", v.issued(), Types.NVARCHAR)
                .addValue("global", v.global(), Types.BIT).addValue("userId", v.vendorUserId(), Types.BIGINT)
                .addValue("createdBy", createdBy, Types.BIGINT)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP), Long.class);
    }

    public void replacePoints(long geofenceId, List<Point> points) {
        jdbc.update("DELETE FROM dbo.geofence_points WHERE geofence_id = :id", Map.of("id", geofenceId));
        short seq = 1;
        for (Point p : points) {
            jdbc.update("INSERT INTO dbo.geofence_points (geofence_id, seq, lon, lat) VALUES (:id, :seq, :lon, :lat)",
                    new MapSqlParameterSource("id", geofenceId).addValue("seq", seq++, Types.SMALLINT)
                            .addValue("lon", p.lon(), Types.DOUBLE).addValue("lat", p.lat(), Types.DOUBLE));
        }
    }

    public void replaceBindings(long geofenceId, List<Binding> bindings) {
        jdbc.update("DELETE FROM dbo.geofence_bindings WHERE geofence_id = :id", Map.of("id", geofenceId));
        for (Binding b : bindings.stream().distinct().toList()) {
            jdbc.update("INSERT INTO dbo.geofence_bindings (geofence_id, target_type, target_id) VALUES (:id, :type, :target)",
                    new MapSqlParameterSource("id", geofenceId).addValue("type", b.targetType(), Types.VARCHAR)
                            .addValue("target", b.targetId(), Types.BIGINT));
        }
    }

    /** Active fences, optionally of one shape and with a name containing {@code name}. */
    public List<Row> findActive(long tenantId, String shapeType, String name) {
        List<Map<String, Object>> rows = jdbc.queryForList(COLUMNS + """
                 WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND (:shape IS NULL OR shape_type = :shape)
                   AND (:name IS NULL OR name LIKE :name)
                 ORDER BY name, id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("shape", shapeType, Types.VARCHAR)
                .addValue("name", name == null ? null : "%" + name + "%", Types.VARCHAR));
        return withDetails(rows);
    }

    public Optional<Row> findActive(long tenantId, long id) {
        return withDetails(jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND deleted_at IS NULL",
                Map.of("tenantId", tenantId, "id", id))).stream().findFirst();
    }

    public Optional<Row> findByVendorId(long tenantId, long vendorPathId) {
        return withDetails(jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND vendor_path_id = :pathId",
                Map.of("tenantId", tenantId, "pathId", vendorPathId))).stream().findFirst();
    }

    public boolean existsVendorId(long tenantId, long vendorPathId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.geofences WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND vendor_path_id = :pathId",
                Map.of("tenantId", tenantId, "pathId", vendorPathId), Long.class);
        return n != null && n > 0;
    }

    /** After a complete 10.1 list: fences the vendor no longer returns are soft-deleted. */
    public void softDeleteMissing(long tenantId, Collection<Long> keepVendorIds) {
        jdbc.update("""
                UPDATE dbo.geofences SET deleted_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND vendor_path_id IS NOT NULL
                  AND vendor_path_id NOT IN (:keep)
                """, new MapSqlParameterSource("tenantId", tenantId)
                .addValue("keep", keepVendorIds.isEmpty() ? List.of(-1L) : keepVendorIds)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    public void softDelete(long tenantId, long id) {
        jdbc.update("UPDATE dbo.geofences SET deleted_at = :now WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id",
                new MapSqlParameterSource("tenantId", tenantId).addValue("id", id)
                        .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    private List<Row> withDetails(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<Long, List<Point>> points = new LinkedHashMap<>();
        jdbc.queryForList("SELECT geofence_id, lat, lon FROM dbo.geofence_points WHERE geofence_id IN (:ids) ORDER BY geofence_id, seq",
                Map.of("ids", ids)).forEach(r -> points.computeIfAbsent(((Number) r.get("geofence_id")).longValue(),
                k -> new ArrayList<>()).add(new Point((Double) r.get("lat"), (Double) r.get("lon"))));
        Map<Long, List<Binding>> bindings = new LinkedHashMap<>();
        jdbc.queryForList("SELECT geofence_id, target_type, target_id FROM dbo.geofence_bindings WHERE geofence_id IN (:ids)",
                Map.of("ids", ids)).forEach(r -> bindings.computeIfAbsent(((Number) r.get("geofence_id")).longValue(),
                k -> new ArrayList<>()).add(new Binding((String) r.get("target_type"), ((Number) r.get("target_id")).longValue())));
        return rows.stream().map(r -> {
            long id = ((Number) r.get("id")).longValue();
            return new Row(id, r.get("vendor_path_id") == null ? null : ((Number) r.get("vendor_path_id")).longValue(),
                    (String) r.get("name"), (String) r.get("shape_type"), (String) r.get("color"),
                    ((Number) r.get("area_type")).shortValue(), (String) r.get("rule_types"), small(r.get("rule_param")),
                    r.get("max_speed") == null ? null : ((Number) r.get("max_speed")).intValue(),
                    (String) r.get("param_text"), small(r.get("select_type")), (String) r.get("select_ids"),
                    small(r.get("threshold")), (String) r.get("issued"), (Boolean) r.get("is_global"),
                    r.get("vendor_user_id") == null ? null : ((Number) r.get("vendor_user_id")).longValue(),
                    Times.fromJdbc(r.get("synced_at")), points.getOrDefault(id, List.of()), bindings.getOrDefault(id, List.of()));
        }).toList();
    }

    private static Short small(Object o) {
        return o == null ? null : ((Number) o).shortValue();
    }

    static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
