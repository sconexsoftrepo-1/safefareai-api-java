package com.safefare.fleet.security;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * For the Safe-Fare Admin without X-Tenant-Id: finds the tenant of the record a request is about
 * ({@code /api/v1/<resource>/<id>...}), so reads and writes of one record run in that record's tenant, exactly as
 * if the tenant had been selected. Only used for the platform user, who may access every tenant.
 */
@Component
public class RecordTenantResolver {

    /** Resolution outcome: not a record path, a record of a tenant, or a record that does not exist. */
    public record Result(boolean recordPath, Long tenantId) {
        static final Result NOT_A_RECORD = new Result(false, null);
    }

    private record Route(Pattern pattern, String table) {
    }

    /** Path prefix (followed by a numeric id) -> table holding id and tenant_id. */
    private static final List<Route> ROUTES = List.of(
            route("users", "users"),
            route("devices", "devices"),
            route("groups", "device_groups"),
            route("drivers", "drivers"),
            route("dispatches", "dispatches"),
            route("swap-requests", "dispatch_swap_requests"),
            route("leave-requests", "driver_leave_requests"),
            route("geofences", "geofences"),
            route("trips", "trips"),
            route("alarm-rules", "alarm_rules"),
            route("alerts", "alarms"),
            route("maintenance-reminders", "maintenance_reminders"),
            route("report-schedules", "report_schedules"),
            route("vendor-users", "vendor_users"),
            route("commands", "commands"),
            route("video/exports", "video_export_jobs"));

    private static Route route(String prefix, String table) {
        return new Route(Pattern.compile("^/api/v1/" + Pattern.quote(prefix) + "/(\\d+)(/.*)?$"), table);
    }

    private final NamedParameterJdbcTemplate jdbc;

    public RecordTenantResolver(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Result resolve(String path) {
        if (path == null) {
            return Result.NOT_A_RECORD;
        }
        for (Route r : ROUTES) {
            Matcher m = r.pattern().matcher(path);
            if (m.matches()) {
                long id;
                try {
                    id = Long.parseLong(m.group(1));
                } catch (NumberFormatException e) {
                    return new Result(true, null);
                }
                // Table names are constants above, never request input.
                Optional<Long> tenant = jdbc.queryForList("SELECT TOP 1 tenant_id FROM dbo." + r.table() + " WHERE id = :id",
                        Map.of("id", id), Long.class).stream().filter(t -> t != null).findFirst();
                return new Result(true, tenant.orElse(null));
            }
        }
        return Result.NOT_A_RECORD;
    }
}
