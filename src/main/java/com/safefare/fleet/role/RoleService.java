package com.safefare.fleet.role;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.security.PermissionResolver;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Global roles and tenant-specific role permissions.
 *
 * <ul>
 *   <li>Role definitions are global (one ADMIN, one MANAGER, ...). Create / rename / delete: Safe-Fare Admin only
 *       (role.manage, a PLATFORM permission that no role can hold).</li>
 *   <li>Role permissions belong to a tenant: role_permissions (tenant_id, role_id, permission_code). Every read and
 *       write uses the caller's tenant ({@link AuthPrincipal#tenantId()}: the user's own tenant, or the tenant the
 *       Safe-Fare Admin selected). One tenant's changes never touch another tenant's rows.</li>
 *   <li>Only TENANT-scope codes can be assigned. ADMIN cannot be edited: it has every TENANT code by policy.</li>
 *   <li>No escalation: a caller can only add or remove codes they hold themselves.</li>
 * </ul>
 */
@Service
public class RoleService {

    public record RoleDto(Long id, String code, String description, boolean protectedRole, boolean fullAccess,
                          Long tenantId, Set<String> permissionCodes, boolean assignable, Long activeUsers) {
    }

    public record PermissionDto(String code, String description, String scope) {
        static PermissionDto of(Permission p) {
            return new PermissionDto(p.getCode(), p.getDescription(), p.getScope());
        }
    }

    public record RolePermissionsDto(Long roleId, String roleCode, long tenantId, boolean fullAccess, boolean editable,
                                     Set<String> permissionCodes) {
    }

    public record PermissionMatrixDto(long tenantId, List<PermissionDto> permissions, List<RolePermissionsDto> roles) {
    }

    public record CreateRoleRequest(@NotBlank @Pattern(regexp = "^[A-Z][A-Z0-9_]{1,29}$") String code,
                                    @NotBlank @Size(max = 200) String description) {
    }

    public record UpdateRoleRequest(@NotBlank @Size(max = 200) String description) {
    }

    public record RolePermissionsRequest(@NotNull @Size(max = 300) Set<@NotBlank String> permissionCodes) {
    }

    public record CreatePermissionRequest(@NotBlank @Pattern(regexp = "^[a-z][a-z0-9_]*(\\.[a-z0-9_]+)+$") @Size(max = 60) String code,
                                          @NotBlank @Size(max = 200) String description,
                                          @NotNull @Pattern(regexp = "TENANT|PLATFORM") String scope) {
    }

    public record UpdatePermissionRequest(@NotBlank @Size(max = 200) String description,
                                          @NotNull @Pattern(regexp = "TENANT|PLATFORM") String scope) {
    }

    private final RoleRepository roles;
    private final PermissionRepository permissions;
    private final PermissionResolver resolver;
    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService audit;

    public RoleService(RoleRepository roles, PermissionRepository permissions, PermissionResolver resolver,
                       NamedParameterJdbcTemplate jdbc, AuditService audit) {
        this.roles = roles;
        this.permissions = permissions;
        this.resolver = resolver;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    // ---- global roles -------------------------------------------------------------------------------

    /** Global role definitions. With a tenant context, each role also carries its permissions in that tenant. */
    @Transactional(readOnly = true)
    public List<RoleDto> list(AuthPrincipal actor) {
        return roles.findAllOrdered().stream().map(r -> dto(r, actor)).toList();
    }

    @Transactional(readOnly = true)
    public RoleDto get(AuthPrincipal actor, long id) {
        return dto(load(id), actor);
    }

    @Transactional
    public RoleDto create(AuthPrincipal actor, CreateRoleRequest req) {
        requirePlatform(actor);
        if (roles.findByCode(req.code()).isPresent()) {
            throw new ApiException(ErrorCode.ROLE_CODE_TAKEN);
        }
        Role role = roles.saveAndFlush(new Role(req.code(), req.description().trim()));
        audit.record(actor.tenantIdOrNull(), actor.userId(), "ROLE_CREATE", "ROLE", role.getId(), null,
                Map.of("code", role.getCode()));
        return dto(role, actor);
    }

    @Transactional
    public RoleDto update(AuthPrincipal actor, long id, UpdateRoleRequest req) {
        requirePlatform(actor);
        Role role = load(id);
        String before = role.getDescription();
        role.setDescription(req.description().trim());
        audit.record(actor.tenantIdOrNull(), actor.userId(), "ROLE_UPDATE", "ROLE", id, Map.of("description", before),
                Map.of("description", role.getDescription()));
        return dto(role, actor);
    }

    /** Deletes a global role that no user in any tenant references; its assignments in every tenant go with it. */
    @Transactional
    public void delete(AuthPrincipal actor, long id) {
        requirePlatform(actor);
        Role role = load(id);
        if (role.isProtected()) {
            throw new ApiException(ErrorCode.PROTECTED_ROLE);
        }
        if (roles.countUsers(id) > 0) {
            throw new ApiException(ErrorCode.ROLE_IN_USE);
        }
        jdbc.update("DELETE FROM dbo.role_permissions WHERE role_id = :roleId", Map.of("roleId", id));
        roles.delete(role);
        roles.flush();
        resolver.invalidateAllRoles();
        audit.record(actor.tenantIdOrNull(), actor.userId(), "ROLE_DELETE", "ROLE", id, Map.of("code", role.getCode()), null);
    }

    // ---- tenant-specific role permissions -----------------------------------------------------------

    @Transactional(readOnly = true)
    public RolePermissionsDto rolePermissions(AuthPrincipal actor, long roleId) {
        return rolePermissions(actor, load(roleId), actor.requireTenant());
    }

    /** Every global role with its permissions in the caller's (or selected) tenant, plus the assignable catalog. */
    @Transactional(readOnly = true)
    public PermissionMatrixDto matrix(AuthPrincipal actor) {
        long tenantId = actor.requireTenant();
        List<RolePermissionsDto> rows = roles.findAllOrdered().stream()
                .map(r -> rolePermissions(actor, r, tenantId)).toList();
        List<PermissionDto> catalog = permissions.findByScopeOrdered(Permission.TENANT).stream()
                .map(PermissionDto::of).toList();
        return new PermissionMatrixDto(tenantId, catalog, rows);
    }

    /** Adds codes to the role in the caller's tenant. */
    @Transactional
    public RolePermissionsDto addPermissions(AuthPrincipal actor, long roleId, Set<String> codes) {
        Role role = editable(roleId);
        long tenantId = actor.requireTenant();
        Set<String> wanted = validCodes(codes);
        requireHeld(actor, wanted);
        Set<String> before = stored(tenantId, roleId);
        Set<String> after = new TreeSet<>(before);
        after.addAll(wanted);
        write(tenantId, roleId, before, after);
        audit.record(tenantId, actor.userId(), "ROLE_PERMISSIONS_ADD", "ROLE", roleId, new TreeSet<>(before), after);
        return rolePermissions(actor, role, tenantId);
    }

    /** Replaces the role's permissions in the caller's tenant. */
    @Transactional
    public RolePermissionsDto replacePermissions(AuthPrincipal actor, long roleId, Set<String> codes) {
        Role role = editable(roleId);
        long tenantId = actor.requireTenant();
        Set<String> after = new TreeSet<>(validCodes(codes));
        Set<String> before = stored(tenantId, roleId);
        Set<String> changed = new HashSet<>(before);
        changed.addAll(after);
        changed.removeAll(intersection(before, after));
        requireHeld(actor, changed);
        write(tenantId, roleId, before, after);
        audit.record(tenantId, actor.userId(), "ROLE_PERMISSIONS_REPLACE", "ROLE", roleId, new TreeSet<>(before), after);
        return rolePermissions(actor, role, tenantId);
    }

    /** Removes codes from the role in the caller's tenant. Codes the role does not have are ignored. */
    @Transactional
    public RolePermissionsDto removePermissions(AuthPrincipal actor, long roleId, Set<String> codes) {
        Role role = editable(roleId);
        long tenantId = actor.requireTenant();
        requireHeld(actor, codes);
        Set<String> before = stored(tenantId, roleId);
        Set<String> after = new TreeSet<>(before);
        after.removeAll(codes);
        write(tenantId, roleId, before, after);
        audit.record(tenantId, actor.userId(), "ROLE_PERMISSIONS_REMOVE", "ROLE", roleId, new TreeSet<>(before), after);
        return rolePermissions(actor, role, tenantId);
    }

    // ---- global permission catalog -------------------------------------------------------------------

    /** Tenant callers see the assignable (TENANT) codes; the Safe-Fare Admin sees the whole catalog. */
    @Transactional(readOnly = true)
    public List<PermissionDto> permissions(AuthPrincipal actor) {
        List<Permission> list = actor.isPlatform() ? permissions.findAllOrdered()
                : permissions.findByScopeOrdered(Permission.TENANT);
        return list.stream().map(PermissionDto::of).toList();
    }

    @Transactional
    public PermissionDto createPermission(AuthPrincipal actor, CreatePermissionRequest req) {
        requirePlatform(actor);
        if (permissions.existsById(req.code())) {
            throw new ApiException(ErrorCode.PERMISSION_CODE_TAKEN);
        }
        Permission p = permissions.saveAndFlush(new Permission(req.code(), req.description().trim(), req.scope()));
        resolver.invalidateCatalog();
        audit.record(actor.tenantIdOrNull(), actor.userId(), "PERMISSION_CREATE", "PERMISSION", p.getCode(), null,
                PermissionDto.of(p));
        return PermissionDto.of(p);
    }

    /** Changing a code to PLATFORM removes it from every tenant role. */
    @Transactional
    public PermissionDto updatePermission(AuthPrincipal actor, String code, UpdatePermissionRequest req) {
        requirePlatform(actor);
        Permission p = permissions.findById(code).orElseThrow(() -> ApiException.notFound("Permission"));
        PermissionDto before = PermissionDto.of(p);
        p.setDescription(req.description().trim());
        p.setScope(req.scope());
        permissions.flush();
        if (p.isPlatform()) {
            jdbc.update("DELETE FROM dbo.role_permissions WHERE permission_code = :code", Map.of("code", code));
        }
        resolver.invalidateCatalog();
        audit.record(actor.tenantIdOrNull(), actor.userId(), "PERMISSION_UPDATE", "PERMISSION", code, before,
                PermissionDto.of(p));
        return PermissionDto.of(p);
    }

    /** Only an unused code can be deleted (no role in any tenant, no menu, no screen operation). */
    @Transactional
    public void deletePermission(AuthPrincipal actor, String code) {
        requirePlatform(actor);
        Permission p = permissions.findById(code).orElseThrow(() -> ApiException.notFound("Permission"));
        Long uses = jdbc.queryForObject("""
                SELECT (SELECT COUNT(*) FROM dbo.role_permissions WHERE permission_code = :code)
                     + (SELECT COUNT(*) FROM dbo.menu_items WHERE required_permission_code = :code)
                     + (SELECT COUNT(*) FROM dbo.menu_operations WHERE permission_code = :code)""",
                Map.of("code", code), Long.class);
        if (uses != null && uses > 0) {
            throw new ApiException(ErrorCode.RESOURCE_IN_USE,
                    "Permission is assigned to roles or used by menus; remove those first");
        }
        permissions.delete(p);
        permissions.flush();
        resolver.invalidateCatalog();
        audit.record(actor.tenantIdOrNull(), actor.userId(), "PERMISSION_DELETE", "PERMISSION", code,
                PermissionDto.of(p), null);
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private RolePermissionsDto rolePermissions(AuthPrincipal actor, Role role, long tenantId) {
        Set<String> codes = new TreeSet<>(resolver.tenantRolePermissions(tenantId, role.getId(), role.getCode()));
        return new RolePermissionsDto(role.getId(), role.getCode(), tenantId, role.isAdmin(),
                !role.isAdmin() && actor.has("role.permission.update"), codes);
    }

    private RoleDto dto(Role r, AuthPrincipal actor) {
        Long tenantId = actor.tenantIdOrNull();
        if (tenantId == null) {
            return new RoleDto(r.getId(), r.getCode(), r.getDescription(), r.isProtected(), r.isAdmin(), null,
                    Set.of(), false, null);
        }
        Set<String> codes = new TreeSet<>(resolver.tenantRolePermissions(tenantId, r.getId(), r.getCode()));
        return new RoleDto(r.getId(), r.getCode(), r.getDescription(), r.isProtected(), r.isAdmin(), tenantId, codes,
                actor.permissions().containsAll(codes), roles.countActiveUsers(r.getId(), tenantId));
    }

    private Role load(long id) {
        return roles.findById(id).orElseThrow(() -> ApiException.notFound("Role"));
    }

    private Role editable(long roleId) {
        Role role = load(roleId);
        if (role.isAdmin()) {
            throw new ApiException(ErrorCode.PROTECTED_ROLE,
                    "ADMIN has full access within its tenant by policy; its permissions cannot be edited");
        }
        return role;
    }

    /** Codes must exist and be TENANT scope. */
    private Set<String> validCodes(Collection<String> codes) {
        Map<String, Permission> found = new LinkedHashMap<>();
        permissions.findAllById(codes).forEach(p -> found.put(p.getCode(), p));
        List<String> unknown = new ArrayList<>(codes);
        unknown.removeAll(found.keySet());
        if (!unknown.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown permission code: " + new TreeSet<>(unknown));
        }
        List<String> platform = found.values().stream().filter(Permission::isPlatform).map(Permission::getCode).toList();
        if (!platform.isEmpty()) {
            throw new ApiException(ErrorCode.PLATFORM_PERMISSION,
                    "Platform permissions cannot be assigned to tenant roles: " + new TreeSet<>(platform));
        }
        return found.keySet();
    }

    private static void requireHeld(AuthPrincipal actor, Collection<String> codes) {
        List<String> missing = codes.stream().filter(c -> !actor.has(c)).sorted().toList();
        if (!missing.isEmpty()) {
            throw ApiException.forbidden("You cannot grant or remove permissions you do not hold: " + missing);
        }
    }

    private static void requirePlatform(AuthPrincipal actor) {
        if (!actor.isPlatform()) {
            throw ApiException.forbidden("Only the Safe-Fare Admin can change global definitions");
        }
    }

    private Set<String> stored(long tenantId, long roleId) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT permission_code FROM dbo.role_permissions WHERE tenant_id = :tenantId AND role_id = :roleId""",
                Map.of("tenantId", tenantId, "roleId", roleId), String.class));
    }

    private void write(long tenantId, long roleId, Set<String> before, Set<String> after) {
        Set<String> removed = new HashSet<>(before);
        removed.removeAll(after);
        Set<String> added = new HashSet<>(after);
        added.removeAll(before);
        if (!removed.isEmpty()) {
            jdbc.update("""
                    DELETE FROM dbo.role_permissions
                    WHERE tenant_id = :tenantId AND role_id = :roleId AND permission_code IN (:codes)""",
                    new MapSqlParameterSource("tenantId", tenantId).addValue("roleId", roleId).addValue("codes", removed));
        }
        for (String code : added) {
            jdbc.update("""
                    INSERT INTO dbo.role_permissions (tenant_id, role_id, permission_code)
                    VALUES (:tenantId, :roleId, :code)""",
                    Map.of("tenantId", tenantId, "roleId", roleId, "code", code));
        }
        resolver.invalidateRole(tenantId, roleId);
    }

    private static Set<String> intersection(Set<String> a, Set<String> b) {
        Set<String> r = new HashSet<>(a);
        r.retainAll(b);
        return r;
    }
}
