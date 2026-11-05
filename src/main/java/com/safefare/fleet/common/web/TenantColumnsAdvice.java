package com.safefare.fleet.common.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.security.FleetAuthentication;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Adds {@code tenantId} and {@code tenantName} to every row of the tenant-data list APIs ({@link #LISTS}), so the
 * Safe-Fare Admin can see which tenant a row belongs to and send that id back as {@code ?tenantId=}.
 *
 * <ul>
 *   <li>One tenant in scope (tenant user, or the admin with a tenant selected): the list query is already scoped to
 *       that tenant, so every row gets it without another query.</li>
 *   <li>Admin reading all tenants: each row's tenant is read from the table the row comes from
 *       ({@code SELECT id, tenant_id ... WHERE id IN (...)}, one query per table per page).</li>
 * </ul>
 * Global, reference and per-user lists (roles, permissions, menus, reference data, notifications) are not listed.
 */
@RestControllerAdvice
public class TenantColumnsAdvice implements ResponseBodyAdvice<Object> {

    public static final String TENANT_ID = "tenantId";
    public static final String TENANT_NAME = "tenantName";

    /** Where a row's tenant comes from: the row's {@code field} is an id of {@code table}. */
    record Source(String field, String table) {
    }

    private static Source src(String field, String table) {
        return new Source(field, table);
    }

    /** List path -> sources tried in order (first non-null id that resolves wins). Table names are constants. */
    static final Map<String, List<Source>> LISTS = Map.ofEntries(
            Map.entry("/api/v1/alarm-rules", List.of(src("id", "alarm_rules"))),
            Map.entry("/api/v1/alarms/ai", List.of(src("id", "alarms"), src("deviceId", "devices"))),
            Map.entry("/api/v1/alarms/routine", List.of(src("id", "alarms"), src("deviceId", "devices"))),
            Map.entry("/api/v1/alarms/routine/recent", List.of(src("id", "alarms"), src("deviceId", "devices"))),
            Map.entry("/api/v1/alerts", List.of(src("id", "alarms"))),
            Map.entry("/api/v1/audit-logs", List.of(src("id", "audit_log"))),
            Map.entry("/api/v1/checklists", List.of(src("id", "driver_checklists"))),
            Map.entry("/api/v1/commands", List.of(src("id", "commands"))),
            Map.entry("/api/v1/devices", List.of(src("id", "devices"))),
            Map.entry("/api/v1/dispatches", List.of(src("id", "dispatches"))),
            Map.entry("/api/v1/dispatches/conflicts", List.of(src("dispatchId", "dispatches"))),
            Map.entry("/api/v1/drivers", List.of(src("id", "drivers"))),
            Map.entry("/api/v1/drivers/licence-expiries", List.of(src("id", "drivers"))),
            Map.entry("/api/v1/geofences", List.of(src("id", "geofences"))),
            Map.entry("/api/v1/geofences/events", List.of(src("id", "geofence_events"))),
            Map.entry("/api/v1/groups", List.of(src("id", "device_groups"))),
            Map.entry("/api/v1/leave-requests", List.of(src("id", "driver_leave_requests"))),
            Map.entry("/api/v1/maintenance-reminders", List.of(src("id", "maintenance_reminders"))),
            Map.entry("/api/v1/maintenance-reminders/upcoming",
                    List.of(src("reminderId", "maintenance_reminders"), src("deviceId", "devices"))),
            Map.entry("/api/v1/renewals", List.of(src("id", "device_renewals"))),
            Map.entry("/api/v1/report-schedules", List.of(src("id", "report_schedules"))),
            Map.entry("/api/v1/reports/driving", List.of(src("deviceId", "devices"))),
            Map.entry("/api/v1/reports/parking", List.of(src("deviceId", "devices"))),
            Map.entry("/api/v1/reports/mileage", List.of(src("deviceId", "devices"))),
            Map.entry("/api/v1/reports/media", List.of(src("deviceId", "devices"))),
            Map.entry("/api/v1/safety/scores/drivers", List.of(src("id", "drivers"))),
            Map.entry("/api/v1/safety/scores/vehicles", List.of(src("id", "devices"))),
            Map.entry("/api/v1/shifts", List.of(src("id", "driver_shifts"))),
            Map.entry("/api/v1/swap-requests", List.of(src("id", "dispatch_swap_requests"))),
            Map.entry("/api/v1/trips", List.of(src("id", "trips"))),
            Map.entry("/api/v1/users", List.of(src("id", "users"))),
            Map.entry("/api/v1/users/tree", List.of(src("id", "users"))),
            Map.entry("/api/v1/vehicles", List.of(src("id", "vehicles"))),
            Map.entry("/api/v1/vehicles/available", List.of(src("id", "vehicles"))),
            Map.entry("/api/v1/vendor-users", List.of(src("id", "vendor_users"))),
            Map.entry("/api/v1/video/exports", List.of(src("id", "video_export_jobs"))),
            Map.entry("/api/v1/voices", List.of(src("id", "custom_voices"))),
            Map.entry("/api/v1/voices/fence", List.of(src("id", "custom_voices"))),
            // Driver app: the driver's own rows (always one tenant).
            Map.entry("/api/v1/driver/checklists", List.of(src("id", "driver_checklists"))),
            Map.entry("/api/v1/driver/dispatches", List.of(src("id", "dispatches"))),
            Map.entry("/api/v1/driver/leave-requests", List.of(src("id", "driver_leave_requests"))),
            Map.entry("/api/v1/driver/safety-events", List.of(src("id", "alarms"))));

    /** Nested rows (user tree). */
    private static final String CHILDREN = "children";
    /** SQL Server allows 2100 parameters per statement. */
    private static final int CHUNK = 1000;

    private final ObjectMapper mapper;
    private final NamedParameterJdbcTemplate jdbc;

    public TenantColumnsAdvice(ObjectMapper mapper, NamedParameterJdbcTemplate jdbc) {
        this.mapper = mapper;
        this.jdbc = jdbc;
    }

    /** Paths whose rows carry tenantId / tenantName (used to document the fields in OpenAPI). */
    public static Set<String> paths() {
        return LISTS.keySet();
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
                                  Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request,
                                  ServerHttpResponse response) {
        if (!(body instanceof ApiResponse<?> api) || !(api.data() instanceof List<?> data) || data.isEmpty()
                || !(request instanceof ServletServerHttpRequest servlet)
                || !"GET".equals(servlet.getServletRequest().getMethod())) {
            return body;
        }
        List<Source> sources = LISTS.get(servlet.getServletRequest().getRequestURI());
        AuthPrincipal principal = principal();
        if (sources == null || principal == null) {
            return body;
        }
        ArrayNode rows = mapper.valueToTree(data);
        List<ObjectNode> all = new ArrayList<>();
        collect(rows, all);
        Map<ObjectNode, Long> tenantOf = principal.isAllTenants()
                ? resolve(all, sources)
                : sameTenant(all, principal.tenantId());
        Map<Long, String> names = names(new HashSet<>(tenantOf.values()));
        for (ObjectNode row : all) {
            Long tenant = tenantOf.get(row);
            ObjectNode withTenant = mapper.createObjectNode();
            withTenant.put(TENANT_ID, tenant);
            withTenant.put(TENANT_NAME, tenant == null ? null : names.get(tenant));
            row.setAll(withTenant);
        }
        return new ApiResponse<>(api.code(), api.msg(), rows, api.total(), api.extend());
    }

    private static void collect(JsonNode rows, List<ObjectNode> out) {
        for (JsonNode row : rows) {
            if (row instanceof ObjectNode obj) {
                out.add(obj);
                if (obj.get(CHILDREN) instanceof ArrayNode children) {
                    collect(children, out);
                }
            }
        }
    }

    private static Map<ObjectNode, Long> sameTenant(List<ObjectNode> rows, long tenantId) {
        Map<ObjectNode, Long> out = new java.util.IdentityHashMap<>();
        rows.forEach(r -> out.put(r, tenantId));
        return out;
    }

    /** All-tenant read: the tenant of each row from its source table. */
    private Map<ObjectNode, Long> resolve(List<ObjectNode> rows, List<Source> sources) {
        Map<ObjectNode, Long> out = new java.util.IdentityHashMap<>();
        for (Source source : sources) {
            Map<Long, List<ObjectNode>> byId = new LinkedHashMap<>();
            for (ObjectNode row : rows) {
                JsonNode id = row.get(source.field());
                if (!out.containsKey(row) && id != null && id.canConvertToLong()) {
                    byId.computeIfAbsent(id.asLong(), k -> new ArrayList<>()).add(row);
                }
            }
            for (Map.Entry<Long, Long> e : tenants(source.table(), byId.keySet()).entrySet()) {
                byId.get(e.getKey()).forEach(r -> out.put(r, e.getValue()));
            }
        }
        return out;
    }

    private Map<Long, Long> tenants(String table, Collection<Long> ids) {
        Map<Long, Long> out = new HashMap<>();
        List<Long> list = new ArrayList<>(ids);
        for (int i = 0; i < list.size(); i += CHUNK) {
            // Table names come from LISTS (constants), never from the request.
            jdbc.query("SELECT id, tenant_id FROM dbo." + table + " WHERE id IN (:ids) AND tenant_id IS NOT NULL",
                    Map.of("ids", list.subList(i, Math.min(list.size(), i + CHUNK))),
                    rs -> {
                        out.put(rs.getLong("id"), rs.getLong("tenant_id"));
                    });
        }
        return out;
    }

    private Map<Long, String> names(Set<Long> tenantIds) {
        tenantIds.remove(null);
        tenantIds.remove(AuthPrincipal.ALL_TENANTS);
        if (tenantIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> out = new HashMap<>();
        jdbc.query("SELECT id, name FROM dbo.tenants WHERE id IN (:ids)", Map.of("ids", tenantIds),
                rs -> {
                    out.put(rs.getLong("id"), rs.getString("name"));
                });
        return out;
    }

    private static AuthPrincipal principal() {
        return SecurityContextHolder.getContext().getAuthentication() instanceof FleetAuthentication auth
                ? auth.authPrincipal() : null;
    }
}
