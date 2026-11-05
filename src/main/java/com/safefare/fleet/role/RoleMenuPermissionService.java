package com.safefare.fleet.role;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.menu.MenuItem;
import com.safefare.fleet.menu.MenuItemRepository;
import com.safefare.fleet.menu.MenuOperation;
import com.safefare.fleet.menu.MenuOperationRepository;
import com.safefare.fleet.role.RoleService.RolePermissionsDto;
import com.safefare.fleet.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Role permissions shown as a menu grid (role-permission screen): one entry per menu with a module-access checkbox and,
 * per resource of the menu, View / Add / Edit / Delete checkboxes plus action checkboxes. Every checkbox is a TENANT
 * permission code, so a code used by several menus (e.g. device.read) is ticked or unticked everywhere at once.
 * Reads and writes the caller's tenant only (the Safe-Fare Admin selects one with X-Tenant-Id).
 */
@Service
public class RoleMenuPermissionService {

    @Schema(description = "One checkbox. null in a View/Add/Edit/Delete column = the resource has no such operation")
    public record CellDto(String permissionCode, boolean granted,
                          @Schema(description = "false: the role is ADMIN (full access), or the caller does not hold this "
                                  + "code / role.permission.update") boolean editable) {
    }

    public record ActionCellDto(String label, String permissionCode, boolean granted, boolean editable) {
    }

    @Schema(description = "One resource (row) of a menu, e.g. Vehicles & Assets > Device groups")
    public record ResourceRowDto(String label, CellDto view, CellDto add, CellDto edit, CellDto delete,
                                 List<ActionCellDto> actions) {
    }

    public record MenuRowDto(long menuId, String menuKey, String title, String icon, Long parentId, int sortOrder,
                             @Schema(description = "Module checkbox (#): the permission that shows the menu; null when the "
                                     + "menu needs none") CellDto access,
                             List<ResourceRowDto> resources) {
    }

    public record RoleMenuPermissionsDto(long tenantId, long roleId, String roleCode,
                                         @Schema(description = "ADMIN: every permission by policy, not editable")
                                         boolean fullAccess, boolean editable, List<MenuRowDto> menus,
                                         @Schema(description = "Permissions of the role that no menu checkbox shows; kept "
                                                 + "unchanged when the grid is saved")
                                         Set<String> otherPermissionCodes) {
    }

    @Schema(description = "Submit: the permission codes of every ticked checkbox (module and operation boxes). Grid "
            + "codes not listed are removed from the role; codes not on the grid are kept")
    public record MenuPermissionsRequest(@NotNull @Size(max = 300) Set<@NotBlank String> permissionCodes) {
    }

    private static final Map<String, String> COLUMN = Map.of("READ", "view", "CREATE", "add", "UPDATE", "edit",
            "DELETE", "delete");

    private final RoleService roles;
    private final MenuItemRepository menus;
    private final MenuOperationRepository operations;
    private final PermissionRepository permissions;

    public RoleMenuPermissionService(RoleService roles, MenuItemRepository menus, MenuOperationRepository operations,
                                     PermissionRepository permissions) {
        this.roles = roles;
        this.menus = menus;
        this.operations = operations;
        this.permissions = permissions;
    }

    @Transactional(readOnly = true)
    public RoleMenuPermissionsDto grid(AuthPrincipal actor, long roleId) {
        return build(actor, roles.rolePermissions(actor, roleId));
    }

    /** Saves the ticked checkboxes of the grid for the role in the caller's tenant. */
    @Transactional
    public RoleMenuPermissionsDto save(AuthPrincipal actor, long roleId, Set<String> ticked) {
        RolePermissionsDto current = roles.rolePermissions(actor, roleId);
        Set<String> grid = gridCodes();
        Set<String> outside = new TreeSet<>(ticked);
        outside.removeAll(grid);
        if (!outside.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_VALUE,
                    "Not a checkbox of the menu grid: " + outside + " (use /roles/{id}/permissions for these)");
        }
        Set<String> after = new TreeSet<>(current.permissionCodes());
        after.removeAll(grid);
        after.addAll(ticked);
        // Validation, no-escalation check (changed codes only), ADMIN protection, audit and cache refresh.
        RolePermissionsDto saved = roles.replacePermissions(actor, roleId, after);
        return build(actor, saved);
    }

    // ---- grid -------------------------------------------------------------------------------------------------

    private RoleMenuPermissionsDto build(AuthPrincipal actor, RolePermissionsDto role) {
        Set<String> tenantCodes = tenantCodes();
        Set<String> granted = role.permissionCodes();
        boolean canEdit = role.editable();
        Map<Long, List<MenuOperation>> ops = new LinkedHashMap<>();
        operations.findAllOrdered().forEach(o -> ops.computeIfAbsent(o.getMenuId(), k -> new ArrayList<>()).add(o));

        Set<String> shown = new HashSet<>();
        List<MenuRowDto> rows = new ArrayList<>();
        for (MenuItem m : menus.findAllOrdered()) {
            String access = m.getRequiredPermissionCode();
            if (!m.isActive() || (access != null && !tenantCodes.contains(access))) {
                continue; // inactive, or a platform screen: not assignable to tenant roles
            }
            CellDto accessCell = access == null ? null : cell(access, granted, canEdit, actor);
            if (access != null) {
                shown.add(access);
            }
            Map<String, Map<String, CellDto>> cells = new LinkedHashMap<>();
            Map<String, List<ActionCellDto>> actions = new LinkedHashMap<>();
            for (MenuOperation o : ops.getOrDefault(m.getId(), List.of())) {
                String code = o.getPermissionCode();
                if (!tenantCodes.contains(code)) {
                    continue;
                }
                shown.add(code);
                String label = o.getLabel();
                Map<String, CellDto> row = cells.computeIfAbsent(label, k -> new LinkedHashMap<>());
                actions.computeIfAbsent(label, k -> new ArrayList<>());
                String column = COLUMN.get(o.getOperation());
                if (column != null && !row.containsKey(column)) {
                    row.put(column, cell(code, granted, canEdit, actor));
                } else {
                    // ACTION, or a second operation of the same kind on one resource: an extra checkbox.
                    actions.get(label).add(new ActionCellDto(column == null ? label : label + " (" + o.getOperation() + ")",
                            code, granted.contains(code), canEdit && actor.has(code)));
                }
            }
            List<ResourceRowDto> resources = new ArrayList<>();
            cells.forEach((label, r) -> resources.add(new ResourceRowDto(label, r.get("view"), r.get("add"),
                    r.get("edit"), r.get("delete"), List.copyOf(actions.get(label)))));
            rows.add(new MenuRowDto(m.getId(), m.getMenuKey(), m.getTitle(), m.getIcon(), m.getParentId(),
                    m.getSortOrder(), accessCell, resources));
        }
        Set<String> other = new TreeSet<>(granted);
        other.removeAll(shown);
        return new RoleMenuPermissionsDto(role.tenantId(), role.roleId(), role.roleCode(), role.fullAccess(), canEdit,
                rows, other);
    }

    private static CellDto cell(String code, Set<String> granted, boolean canEdit, AuthPrincipal actor) {
        return new CellDto(code, granted.contains(code), canEdit && actor.has(code));
    }

    /** Every TENANT code a checkbox of the grid stands for. */
    private Set<String> gridCodes() {
        Set<String> tenantCodes = tenantCodes();
        Set<Long> activeMenus = new HashSet<>();
        Set<String> codes = new LinkedHashSet<>();
        for (MenuItem m : menus.findAllOrdered()) {
            String access = m.getRequiredPermissionCode();
            if (m.isActive() && (access == null || tenantCodes.contains(access))) {
                activeMenus.add(m.getId());
                if (access != null) {
                    codes.add(access);
                }
            }
        }
        for (MenuOperation o : operations.findAllOrdered()) {
            if (activeMenus.contains(o.getMenuId()) && tenantCodes.contains(o.getPermissionCode())) {
                codes.add(o.getPermissionCode());
            }
        }
        return codes;
    }

    private Set<String> tenantCodes() {
        Set<String> codes = new HashSet<>();
        permissions.findByScopeOrdered(Permission.TENANT).forEach(p -> codes.add(p.getCode()));
        return codes;
    }
}
