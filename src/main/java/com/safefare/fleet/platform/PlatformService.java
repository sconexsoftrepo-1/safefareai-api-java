package com.safefare.fleet.platform;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.security.FleetJwtAuthenticationConverter;
import com.safefare.fleet.security.PermissionResolver;
import com.safefare.fleet.tenant.Tenant;
import com.safefare.fleet.tenant.TenantRepository;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Safe-Fare Admin access to every tenant: tenant create / read / update / close, and tenant selection. The
 * Safe-Fare Admin is one user without a tenant (users.tenant_id NULL); there are no per-tenant shadow accounts. To
 * work in a tenant the frontend sends the tenant id in the {@code X-Tenant-Id} header; switching tenants is changing
 * that header (no new token, no logout). The header is validated on every request (tenant must exist and be ACTIVE);
 * tenant users can never use it to reach another tenant.
 */
@Service
public class PlatformService {

    public record TenantDto(long id, String code, String name,
                            @Schema(allowableValues = {"ACTIVE", "SUSPENDED", "CLOSED"}) String status,
                            String timezone, String s3Prefix, long users, long devices, long drivers, boolean current,
                            Instant createdAt, Instant updatedAt) {
    }

    public record CreateTenantRequest(
            @NotBlank @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9-]{1,49}$",
                    message = "2-50 letters, digits or '-' (stored in upper case)") String code,
            @NotBlank @Size(max = 200) String name,
            @Schema(description = "IANA time zone, e.g. Asia/Kolkata. Default UTC") @Size(max = 50) String timezone,
            @Schema(allowableValues = {"ACTIVE", "SUSPENDED"}, description = "Default ACTIVE")
            @Pattern(regexp = "ACTIVE|SUSPENDED") String status,
            @Schema(description = "Storage prefix. Default safefare/<code in lower case>/") @Size(max = 100) String s3Prefix,
            @Schema(description = "Copy every role's permissions from this tenant. Default: only DRIVER gets "
                    + "driver.app, own.data.read and the driver.app.* operations (ADMIN always has full tenant access)")
            Long copyRolePermissionsFromTenantId) {
    }

    public record UpdateTenantRequest(
            @NotBlank @Size(max = 200) String name,
            @Schema(description = "IANA time zone. Empty means UTC") @Size(max = 50) String timezone,
            @NotNull @Schema(allowableValues = {"ACTIVE", "SUSPENDED", "CLOSED"})
            @Pattern(regexp = "ACTIVE|SUSPENDED|CLOSED") String status) {
    }

    /** The tenant to work in and how to select it on later requests. */
    public record TenantSelectionDto(long tenantId, String code, String name, String header) {
    }

    private static final String SELECT_TENANTS = """
            SELECT t.id, t.code, t.name, t.status, t.timezone, t.s3_prefix, t.created_at, t.updated_at,
                   (SELECT COUNT(*) FROM dbo.users u WHERE u.tenant_id = t.id AND u.deleted_at IS NULL) AS users,
                   (SELECT COUNT(*) FROM dbo.devices d WHERE d.tenant_id = t.id AND d.deleted_at IS NULL) AS devices,
                   (SELECT COUNT(*) FROM dbo.drivers r WHERE r.tenant_id = t.id AND r.deleted_at IS NULL) AS drivers
            FROM dbo.tenants t""";

    private final TenantRepository tenants;
    private final AuditService audit;
    private final NamedParameterJdbcTemplate jdbc;
    private final PermissionResolver resolver;

    public PlatformService(TenantRepository tenants, AuditService audit, NamedParameterJdbcTemplate jdbc,
                           PermissionResolver resolver) {
        this.tenants = tenants;
        this.audit = audit;
        this.jdbc = jdbc;
        this.resolver = resolver;
    }

    /** Every tenant, optionally only one status. */
    @Transactional(readOnly = true)
    public List<TenantDto> tenants(AuthPrincipal actor, String status) {
        requirePlatform(actor);
        MapSqlParameterSource params = new MapSqlParameterSource("status", status);
        return jdbc.queryForList(SELECT_TENANTS + " WHERE (:status IS NULL OR t.status = :status) ORDER BY t.code",
                        params)
                .stream().map(r -> dto(r, actor.tenantIdOrNull())).toList();
    }

    @Transactional(readOnly = true)
    public TenantDto tenant(AuthPrincipal actor, long id) {
        requirePlatform(actor);
        return load(id, actor.tenantIdOrNull());
    }

    /**
     * Creates a tenant (ACTIVE unless another status is given). Role permissions are tenant-specific, so the new
     * tenant starts either with a copy of another tenant's role permissions or, by default, with only the DRIVER
     * role's driver-app permissions (driver.app cannot be granted through the API because no caller holds it).
     * ADMIN needs no rows: it has every tenant permission by policy.
     */
    @Transactional
    public TenantDto createTenant(AuthPrincipal actor, CreateTenantRequest req) {
        requirePlatform(actor);
        String code = req.code().trim().toUpperCase(Locale.ROOT);
        if (tenants.existsByCode(code)) {
            throw new ApiException(ErrorCode.TENANT_CODE_TAKEN);
        }
        String prefix = Rows.trimToNull(req.s3Prefix());
        prefix = prefix == null ? "safefare/" + code.toLowerCase(Locale.ROOT) + "/" : prefix;
        if (tenants.existsByS3Prefix(prefix)) {
            throw new ApiException(ErrorCode.DUPLICATE, "S3 prefix is already used by another tenant");
        }
        Long copyFrom = req.copyRolePermissionsFromTenantId();
        if (copyFrom != null && !tenants.existsById(copyFrom)) {
            throw new ApiException(ErrorCode.INVALID_REFERENCE, "copyRolePermissionsFromTenantId: tenant not found");
        }
        Tenant tenant = new Tenant(code, req.name().trim(), prefix);
        tenant.setTimezone(timezone(req.timezone()));
        tenant.setStatus(req.status() == null ? Tenant.ACTIVE : req.status());
        tenants.saveAndFlush(tenant);

        MapSqlParameterSource ids = new MapSqlParameterSource("id", tenant.getId()).addValue("from", copyFrom);
        if (copyFrom != null) {
            jdbc.update("""
                    INSERT INTO dbo.role_permissions (tenant_id, role_id, permission_code)
                    SELECT :id, rp.role_id, rp.permission_code FROM dbo.role_permissions rp
                    JOIN dbo.permissions p ON p.code = rp.permission_code AND p.scope = 'TENANT'
                    WHERE rp.tenant_id = :from""", ids);
        } else {
            jdbc.update("""
                    INSERT INTO dbo.role_permissions (tenant_id, role_id, permission_code)
                    SELECT :id, r.role_id, p.code FROM dbo.roles r
                    JOIN dbo.permissions p ON p.scope = 'TENANT'
                        AND (p.code IN ('driver.app', 'own.data.read') OR p.code LIKE 'driver.app.%')
                    WHERE r.code = 'DRIVER'""", ids);
        }
        resolver.invalidateTenant(tenant.getId());
        audit.record(tenant.getId(), actor.userId(), "TENANT_CREATE", "TENANT", tenant.getId(), null,
                snapshot(tenant, copyFrom));
        return load(tenant.getId(), actor.tenantIdOrNull());
    }

    /**
     * Updates name, timezone and status. The code (used at login) and the S3 prefix (storage location) never change.
     * While a tenant is not ACTIVE its users cannot sign in or refresh tokens, their access tokens are rejected, and
     * it cannot be selected with X-Tenant-Id. Setting it ACTIVE again restores access.
     */
    @Transactional
    public TenantDto updateTenant(AuthPrincipal actor, long id, UpdateTenantRequest req) {
        requirePlatform(actor);
        Tenant tenant = tenants.findById(id).orElseThrow(() -> ApiException.notFound("Tenant"));
        Map<String, Object> before = snapshot(tenant, null);
        tenant.setName(req.name().trim());
        tenant.setTimezone(timezone(req.timezone()));
        tenant.setStatus(req.status());
        tenants.flush();
        resolver.invalidateTenant(id);
        audit.record(id, actor.userId(), "TENANT_UPDATE", "TENANT", id, before, snapshot(tenant, null));
        return load(id, actor.tenantIdOrNull());
    }

    /**
     * Soft delete: the tenant becomes CLOSED and all of its data is kept (users, devices, trips, audit log). Its
     * users can no longer sign in. Reopen it with PUT status=ACTIVE. Closing a closed tenant changes nothing.
     */
    @Transactional
    public void closeTenant(AuthPrincipal actor, long id) {
        requirePlatform(actor);
        Tenant tenant = tenants.findById(id).orElseThrow(() -> ApiException.notFound("Tenant"));
        if (Tenant.CLOSED.equals(tenant.getStatus())) {
            return;
        }
        Map<String, Object> before = snapshot(tenant, null);
        tenant.setStatus(Tenant.CLOSED);
        tenants.flush();
        resolver.invalidateTenant(id);
        audit.record(id, actor.userId(), "TENANT_CLOSE", "TENANT", id, before, snapshot(tenant, null));
    }

    /**
     * Validates and records the Safe-Fare Admin's tenant selection. The selection itself travels in the
     * X-Tenant-Id header of later requests, so the session and token stay the same.
     */
    @Transactional
    public TenantSelectionDto selectTenant(AuthPrincipal actor, long tenantId) {
        requirePlatform(actor);
        Tenant target = tenants.findById(tenantId).filter(Tenant::isActive)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_TENANT));
        audit.record(tenantId, actor.userId(), "TENANT_SELECT", "TENANT", tenantId, null,
                Map.of("tenantCode", target.getCode(), "fromTenantId", String.valueOf(actor.tenantIdOrNull())));
        return new TenantSelectionDto(target.getId(), target.getCode(), target.getName(),
                FleetJwtAuthenticationConverter.TENANT_HEADER);
    }

    private TenantDto load(long id, Long current) {
        return jdbc.queryForList(SELECT_TENANTS + " WHERE t.id = :id", Map.of("id", id)).stream()
                .map(r -> dto(r, current)).findFirst().orElseThrow(() -> ApiException.notFound("Tenant"));
    }

    private static TenantDto dto(Map<String, Object> r, Long current) {
        return new TenantDto(Rows.id(r, "id"), Rows.str(r, "code"), Rows.str(r, "name"), Rows.str(r, "status"),
                Rows.str(r, "timezone"), Rows.str(r, "s3_prefix"), Rows.count(r, "users"), Rows.count(r, "devices"),
                Rows.count(r, "drivers"), Objects.equals(Rows.id(r, "id"), current), Rows.instant(r, "created_at"),
                Rows.instant(r, "updated_at"));
    }

    private static Map<String, Object> snapshot(Tenant t, Long copyFrom) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", t.getCode());
        m.put("name", t.getName());
        m.put("status", t.getStatus());
        m.put("timezone", t.getTimezone());
        m.put("s3Prefix", t.getS3Prefix());
        if (copyFrom != null) {
            m.put("copyRolePermissionsFromTenantId", copyFrom);
        }
        return m;
    }

    private static String timezone(String value) {
        String zone = Rows.trimToNull(value);
        if (zone == null) {
            return "UTC";
        }
        try {
            return ZoneId.of(zone).getId();
        } catch (DateTimeException e) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "timezone: unknown time zone '" + zone + "'");
        }
    }

    private static void requirePlatform(AuthPrincipal actor) {
        if (!actor.isPlatform()) {
            throw ApiException.forbidden("Only the Safe-Fare Admin can access other tenants");
        }
    }
}
