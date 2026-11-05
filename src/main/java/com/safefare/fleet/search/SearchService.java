package com.safefare.fleet.search;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.security.AuthPrincipal;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Global Search across vehicles, drivers, alerts (last 30 days), geofences and users. Each section is returned only
 * when the caller may read it (alerts: alarm.read; drivers: driver.read; users: user.read).
 */
@Service
public class SearchService {

    public record Hit(String type, long id, String title, String subtitle, Instant time) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public SearchService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** {@code q} needs at least 2 characters; at most {@code limit} hits per section. */
    @Transactional(readOnly = true)
    public Map<String, List<Hit>> search(AuthPrincipal me, String q, int limit) {
        String term = q == null ? "" : q.trim();
        if (term.length() < 2) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "q must have at least 2 characters");
        }
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", me.tenantId())
                .addValue("kw", "%" + escape(term.toLowerCase()) + "%", Types.VARCHAR).addValue("limit", limit)
                .addValue("since", Times.utc(Times.now().minus(Duration.ofDays(30))), Types.TIMESTAMP);
        Map<String, List<Hit>> result = new LinkedHashMap<>();
        result.put("vehicles", jdbc.queryForList("""
                SELECT TOP (:limit) id, name, terminal_no, sim_number, driver_name FROM dbo.devices
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL
                  AND (LOWER(name) LIKE :kw ESCAPE '\\' OR terminal_no LIKE :kw ESCAPE '\\' OR sim_number LIKE :kw ESCAPE '\\'
                       OR LOWER(driver_name) LIKE :kw ESCAPE '\\' OR LOWER(frame_no) LIKE :kw ESCAPE '\\')
                ORDER BY name, id
                """, p).stream().map(r -> new Hit("VEHICLE", Rows.id(r, "id"), Rows.str(r, "name"),
                join("Device " + Rows.str(r, "terminal_no"), Rows.str(r, "driver_name")), null)).toList());
        if (me.has("driver.read")) {
            result.put("drivers", jdbc.queryForList("""
                    SELECT TOP (:limit) id, name, phone, licence_no, status FROM dbo.drivers
                    WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL
                      AND (LOWER(name) LIKE :kw ESCAPE '\\' OR phone LIKE :kw ESCAPE '\\' OR LOWER(licence_no) LIKE :kw ESCAPE '\\'
                           OR LOWER(ic_card_no) LIKE :kw ESCAPE '\\' OR LOWER(email) LIKE :kw ESCAPE '\\')
                    ORDER BY name, id
                    """, p).stream().map(r -> new Hit("DRIVER", Rows.id(r, "id"), Rows.str(r, "name"),
                    join(Rows.str(r, "phone"), Rows.str(r, "licence_no"), Rows.str(r, "status")), null)).toList());
        }
        if (me.has("alarm.read")) {
            result.put("alerts", jdbc.queryForList("""
                    SELECT TOP (:limit) a.id, t.label, d.name AS device_name, a.alarm_time, a.handling_status
                    FROM dbo.alarms a JOIN dbo.devices d ON d.id = a.device_id JOIN dbo.alarm_types t ON t.id = a.alarm_type_id
                    WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.alarm_time >= :since
                      AND (LOWER(t.label) LIKE :kw ESCAPE '\\' OR LOWER(d.name) LIKE :kw ESCAPE '\\'
                           OR d.terminal_no LIKE :kw ESCAPE '\\' OR a.vendor_alarm_id LIKE :kw ESCAPE '\\')
                    ORDER BY a.alarm_time DESC
                    """, p).stream().map(r -> new Hit("ALERT", Rows.id(r, "id"), Rows.str(r, "label"),
                    join(Rows.str(r, "device_name"), Rows.str(r, "handling_status")), Rows.instant(r, "alarm_time"))).toList());
        }
        result.put("geofences", jdbc.queryForList("""
                SELECT TOP (:limit) id, name, shape_type FROM dbo.geofences
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND LOWER(name) LIKE :kw ESCAPE '\\'
                ORDER BY name, id
                """, p).stream().map(r -> new Hit("GEOFENCE", Rows.id(r, "id"), Rows.str(r, "name"),
                Rows.str(r, "shape_type"), null)).toList());
        if (me.has("user.read")) {
            result.put("users", jdbc.queryForList("""
                    SELECT TOP (:limit) id, display_name, email, phone, status FROM dbo.users
                    WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL
                      AND (LOWER(display_name) LIKE :kw ESCAPE '\\' OR LOWER(email) LIKE :kw ESCAPE '\\' OR phone LIKE :kw ESCAPE '\\')
                    ORDER BY display_name, id
                    """, p).stream().map(r -> new Hit("USER", Rows.id(r, "id"), Rows.str(r, "display_name"),
                    join(Rows.str(r, "email"), Rows.str(r, "status")), null)).toList());
        }
        return result;
    }

    /** Escapes LIKE wildcards so user input matches literally. */
    static String escape(String term) {
        return term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("[", "\\[");
    }

    private static String join(String... parts) {
        return String.join(" | ", Arrays.stream(parts).filter(s -> s != null && !s.isBlank()).toList());
    }
}
