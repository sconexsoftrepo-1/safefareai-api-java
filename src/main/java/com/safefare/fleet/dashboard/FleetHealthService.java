package com.safefare.fleet.dashboard;

import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fleet health card (BFF feature): the devices behind each health problem, from the last stored live state and the
 * device record. The counts are also in GET /api/v1/dashboard/device-health.
 */
@Service
public class FleetHealthService {

    public record Issue(long deviceId, String deviceName, String terminalNo,
                        @Schema(allowableValues = {"OFFLINE_LONG", "NEVER_ONLINE", "LOW_BATTERY", "EXPIRED", "EXPIRING"})
                        String issue, String detail, Instant since) {
    }

    public record FleetHealthDto(Instant generatedAt, int offlineHours, int lowBatteryPct, int expiringDays, int deviceCount,
                                 int healthyCount, Map<String, Integer> counts, List<Issue> issues) {
    }

    private static final int MAX_PER_ISSUE = 100;

    private final NamedParameterJdbcTemplate jdbc;

    public FleetHealthService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A device can appear under several issues; healthyCount counts devices with none. */
    @Transactional(readOnly = true)
    public FleetHealthDto health(long tenantId, int offlineHours, int lowBatteryPct, int expiringDays) {
        Instant now = Times.now();
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT d.id, d.name, d.terminal_no, d.expires_at, s.received_at, s.battery_pct, s.status_code
                FROM dbo.devices d LEFT JOIN dbo.device_latest_state s ON s.device_id = d.id
                WHERE (:tenantId = 0 OR d.tenant_id = :tenantId) AND d.deleted_at IS NULL
                """, p);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String k : List.of("OFFLINE_LONG", "NEVER_ONLINE", "LOW_BATTERY", "EXPIRED", "EXPIRING")) {
            counts.put(k, 0);
        }
        List<Issue> issues = new ArrayList<>();
        int healthy = 0;
        Instant stale = now.minus(Duration.ofHours(offlineHours));
        Instant expiring = now.plus(Duration.ofDays(expiringDays));
        for (Map<String, Object> r : rows) {
            long id = Rows.id(r, "id");
            String name = Rows.str(r, "name");
            String terminal = Rows.str(r, "terminal_no");
            Instant received = Rows.instant(r, "received_at");
            Short status = Rows.small(r, "status_code");
            Short battery = Rows.small(r, "battery_pct");
            Instant expires = Rows.instant(r, "expires_at");
            int before = counts.values().stream().mapToInt(Integer::intValue).sum();
            if (received == null || (status != null && status == 3)) {
                add(issues, counts, new Issue(id, name, terminal, "NEVER_ONLINE", "No position received yet", null));
            } else if (received.isBefore(stale)) {
                add(issues, counts, new Issue(id, name, terminal, "OFFLINE_LONG",
                        "No data for " + Duration.between(received, now).toHours() + " h", received));
            }
            if (battery != null && battery < lowBatteryPct) {
                add(issues, counts, new Issue(id, name, terminal, "LOW_BATTERY", "Battery " + battery + "%", received));
            }
            if (expires != null && expires.isBefore(now)) {
                add(issues, counts, new Issue(id, name, terminal, "EXPIRED", "Service expired", expires));
            } else if (expires != null && expires.isBefore(expiring)) {
                add(issues, counts, new Issue(id, name, terminal, "EXPIRING",
                        "Service expires in " + Duration.between(now, expires).toDays() + " days", expires));
            }
            if (counts.values().stream().mapToInt(Integer::intValue).sum() == before) {
                healthy++;
            }
        }
        return new FleetHealthDto(now, offlineHours, lowBatteryPct, expiringDays, rows.size(), healthy, counts, issues);
    }

    /** Counts every issue; lists at most MAX_PER_ISSUE devices per issue. */
    private static void add(List<Issue> issues, Map<String, Integer> counts, Issue issue) {
        int n = counts.merge(issue.issue(), 1, Integer::sum);
        if (n <= MAX_PER_ISSUE) {
            issues.add(issue);
        }
    }
}
