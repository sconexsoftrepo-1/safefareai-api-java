package com.safefare.fleet.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Resolves effective permissions from the database (the access token's "perms" claim is informational only).
 *
 * <ul>
 *   <li>Tenant user: role_permissions rows for (the user's authenticated tenant, the user's global role), limited
 *       to TENANT-scope codes. The ADMIN role always has every TENANT code except driver.app (protected policy).</li>
 *   <li>Safe-Fare Admin (users.tenant_id NULL): every code, TENANT and PLATFORM, except driver.app.</li>
 * </ul>
 *
 * Results are cached per user, per (tenant, role) and for the catalog, for at most {@code fleet.security.permission-cache-ttl}
 * (default 30 s). Writes through the API invalidate the affected entries immediately on this instance; other
 * instances see the change within the TTL.
 */
@Service
public class PermissionResolver {

    public static final String ADMIN_ROLE = "ADMIN";
    public static final String DRIVER_APP = "driver.app";
    public static final String SCOPE_TENANT = "TENANT";
    public static final String SCOPE_PLATFORM = "PLATFORM";

    /** The parts of a user that decide access. */
    public record UserAccess(long userId, Long tenantId, long roleId, String roleCode, boolean active) {
    }

    /** Global permission catalog by scope. */
    public record Catalog(Set<String> tenantCodes, Set<String> platformCodes) {
    }

    private record Entry<T>(T value, long expiresAt) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final long ttlNanos;
    private final Map<Long, Entry<Optional<UserAccess>>> users = new ConcurrentHashMap<>();
    private final Map<String, Entry<Set<String>>> rolePermissions = new ConcurrentHashMap<>();
    private final Map<Long, Entry<Boolean>> tenantActive = new ConcurrentHashMap<>();
    private volatile Entry<Catalog> catalog;

    public PermissionResolver(NamedParameterJdbcTemplate jdbc,
                              @Value("${fleet.security.permission-cache-ttl:30s}") Duration ttl) {
        this.jdbc = jdbc;
        this.ttlNanos = ttl.toNanos();
    }

    public Optional<UserAccess> user(long userId) {
        return cached(users, userId, () -> jdbc.query("""
                SELECT u.id, u.tenant_id, u.role_id, r.code, u.status, u.deleted_at
                FROM dbo.users u JOIN dbo.roles r ON r.role_id = u.role_id
                WHERE u.id = :id""", Map.of("id", userId), (rs, i) -> {
            Number tenant = (Number) rs.getObject("tenant_id");
            return new UserAccess(rs.getLong("id"), tenant == null ? null : tenant.longValue(), rs.getLong("role_id"),
                    rs.getString("code"), "ACTIVE".equals(rs.getString("status")) && rs.getTimestamp("deleted_at") == null);
        }).stream().findFirst());
    }

    /** Effective permissions of a user (platform or tenant). */
    public Set<String> effectivePermissions(UserAccess user) {
        return user.tenantId() == null ? platformPermissions()
                : tenantRolePermissions(user.tenantId(), user.roleId(), user.roleCode());
    }

    /** Every code except driver.app: the Safe-Fare Admin's permissions. */
    public Set<String> platformPermissions() {
        Catalog c = catalog();
        Set<String> all = new HashSet<>(c.tenantCodes());
        all.addAll(c.platformCodes());
        all.remove(DRIVER_APP);
        return Set.copyOf(all);
    }

    /** Permissions of a global role inside one tenant. Never contains a PLATFORM code. */
    public Set<String> tenantRolePermissions(long tenantId, long roleId, String roleCode) {
        if (ADMIN_ROLE.equals(roleCode)) {
            Set<String> all = new HashSet<>(catalog().tenantCodes());
            all.remove(DRIVER_APP);
            return Set.copyOf(all);
        }
        Set<String> tenantCodes = catalog().tenantCodes();
        return cached(rolePermissions, tenantId + ":" + roleId, () -> {
            List<String> codes = jdbc.queryForList("""
                    SELECT permission_code FROM dbo.role_permissions
                    WHERE tenant_id = :tenantId AND role_id = :roleId""",
                    Map.of("tenantId", tenantId, "roleId", roleId), String.class);
            Set<String> result = new HashSet<>(codes);
            result.retainAll(tenantCodes); // defence in depth: a platform code never leaks into a tenant role
            return Set.copyOf(result);
        });
    }

    public Catalog catalog() {
        Entry<Catalog> e = catalog;
        if (e != null && e.expiresAt() - System.nanoTime() > 0) {
            return e.value();
        }
        Map<String, Set<String>> byScope = new HashMap<>();
        jdbc.query("SELECT code, scope FROM dbo.permissions", Map.of(), rs -> {
            byScope.computeIfAbsent(rs.getString("scope"), k -> new HashSet<>()).add(rs.getString("code"));
        });
        Catalog c = new Catalog(Set.copyOf(byScope.getOrDefault(SCOPE_TENANT, Set.of())),
                Set.copyOf(byScope.getOrDefault(SCOPE_PLATFORM, Set.of())));
        catalog = new Entry<>(c, System.nanoTime() + ttlNanos);
        return c;
    }

    public boolean isTenantActive(long tenantId) {
        return cached(tenantActive, tenantId, () -> Boolean.TRUE.equals(jdbc.query(
                "SELECT status FROM dbo.tenants WHERE id = :id", Map.of("id", tenantId),
                rs -> rs.next() && "ACTIVE".equals(rs.getString(1)))));
    }

    public void invalidateUser(long userId) {
        users.remove(userId);
    }

    public void invalidateRole(long tenantId, long roleId) {
        rolePermissions.remove(tenantId + ":" + roleId);
    }

    /** A role changed in every tenant (deleted, or a permission removed from the catalog). */
    public void invalidateAllRoles() {
        rolePermissions.clear();
    }

    public void invalidateCatalog() {
        catalog = null;
        rolePermissions.clear();
    }

    public void invalidateTenant(long tenantId) {
        tenantActive.remove(tenantId);
    }

    private <K, T> T cached(Map<K, Entry<T>> cache, K key, Supplier<T> loader) {
        long now = System.nanoTime();
        Entry<T> e = cache.get(key);
        if (e != null && e.expiresAt() - now > 0) {
            return e.value();
        }
        T value = loader.get();
        cache.put(key, new Entry<>(value, now + ttlNanos));
        return value;
    }
}
