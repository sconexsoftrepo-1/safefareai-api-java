package com.safefare.fleet.role;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.role.RoleMenuPermissionService.MenuPermissionsRequest;
import com.safefare.fleet.role.RoleMenuPermissionService.RoleMenuPermissionsDto;
import com.safefare.fleet.role.RoleService.CreatePermissionRequest;
import com.safefare.fleet.role.RoleService.CreateRoleRequest;
import com.safefare.fleet.role.RoleService.PermissionDto;
import com.safefare.fleet.role.RoleService.PermissionMatrixDto;
import com.safefare.fleet.role.RoleService.RoleDto;
import com.safefare.fleet.role.RoleService.RolePermissionsDto;
import com.safefare.fleet.role.RoleService.RolePermissionsRequest;
import com.safefare.fleet.role.RoleService.UpdatePermissionRequest;
import com.safefare.fleet.role.RoleService.UpdateRoleRequest;
import com.safefare.fleet.security.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashSet;
import java.util.List;

/**
 * Global roles (platform: role.manage), the global permission catalog (platform: permission.manage) and
 * tenant-specific role permissions (role.permission.read / create / update / delete, in the caller's tenant or the
 * tenant the Safe-Fare Admin selected with X-Tenant-Id).
 */
@RestController
@RequestMapping("/api/v1")
@Validated
public class RoleController {

    private final RoleService roles;
    private final RoleMenuPermissionService menuPermissions;

    public RoleController(RoleService roles, RoleMenuPermissionService menuPermissions) {
        this.roles = roles;
        this.menuPermissions = menuPermissions;
    }

    // ---- global roles

    @GetMapping("/roles")
    @PreAuthorize("hasAuthority('role.read')")
    public ApiResponse<List<RoleDto>> list() {
        return ApiResponse.list(roles.list(CurrentUser.get()));
    }

    @GetMapping("/roles/{id}")
    @PreAuthorize("hasAuthority('role.read')")
    public ApiResponse<RoleDto> get(@PathVariable long id) {
        return ApiResponse.ok(roles.get(CurrentUser.get(), id));
    }

    @PostMapping("/roles")
    @PreAuthorize("hasAuthority('role.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<RoleDto> create(@Valid @RequestBody CreateRoleRequest body) {
        return ApiResponse.created(roles.create(CurrentUser.get(), body));
    }

    @PutMapping("/roles/{id}")
    @PreAuthorize("hasAuthority('role.manage')")
    public ApiResponse<RoleDto> update(@PathVariable long id, @Valid @RequestBody UpdateRoleRequest body) {
        return ApiResponse.ok(roles.update(CurrentUser.get(), id, body));
    }

    @DeleteMapping("/roles/{id}")
    @PreAuthorize("hasAuthority('role.manage')")
    public ApiResponse<Void> delete(@PathVariable long id) {
        roles.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }

    // ---- tenant-specific role permissions

    @GetMapping("/roles/permission-matrix")
    @PreAuthorize("hasAuthority('role.permission.read')")
    public ApiResponse<PermissionMatrixDto> matrix() {
        return ApiResponse.ok(roles.matrix(CurrentUser.get()));
    }

    @GetMapping("/roles/{id}/permissions")
    @PreAuthorize("hasAuthority('role.permission.read')")
    public ApiResponse<RolePermissionsDto> rolePermissions(@PathVariable long id) {
        return ApiResponse.ok(roles.rolePermissions(CurrentUser.get(), id));
    }

    @PostMapping("/roles/{id}/permissions")
    @PreAuthorize("hasAuthority('role.permission.create')")
    public ApiResponse<RolePermissionsDto> addPermissions(@PathVariable long id,
                                                          @Valid @RequestBody RolePermissionsRequest body) {
        return ApiResponse.ok(roles.addPermissions(CurrentUser.get(), id, body.permissionCodes()));
    }

    @PutMapping("/roles/{id}/permissions")
    @PreAuthorize("hasAuthority('role.permission.update')")
    public ApiResponse<RolePermissionsDto> replacePermissions(@PathVariable long id,
                                                              @Valid @RequestBody RolePermissionsRequest body) {
        return ApiResponse.ok(roles.replacePermissions(CurrentUser.get(), id, body.permissionCodes()));
    }

    @DeleteMapping("/roles/{id}/permissions")
    @PreAuthorize("hasAuthority('role.permission.delete')")
    public ApiResponse<RolePermissionsDto> removePermissions(@PathVariable long id,
                                                             @RequestParam @NotEmpty @Size(max = 300) List<String> codes) {
        return ApiResponse.ok(roles.removePermissions(CurrentUser.get(), id, new LinkedHashSet<>(codes)));
    }

    // ---- role permissions as a menu grid (role-permission screen)

    @Operation(summary = "Role permissions as a menu grid",
            description = """
                    The role-permission screen for one role in the caller's tenant (Safe-Fare Admin: X-Tenant-Id): every \
                    active tenant menu with its module checkbox (access) and, per resource, View / Add / Edit / Delete \
                    checkboxes (null = no such operation) and action checkboxes. Each checkbox is a permission code: a \
                    code shared by several menus (e.g. device.read) has the same state everywhere.""")
    @GetMapping("/roles/{id}/menu-permissions")
    @PreAuthorize("hasAuthority('role.permission.read')")
    public ApiResponse<RoleMenuPermissionsDto> menuPermissions(@PathVariable long id) {
        return ApiResponse.ok(menuPermissions.grid(CurrentUser.get(), id));
    }

    @Operation(summary = "Save the menu grid of a role",
            description = """
                    Submit: permissionCodes = the codes of every ticked checkbox. Grid codes that are not sent are removed \
                    from the role; permissions that no checkbox shows are kept. A code that is not on the grid answers \
                    400 INVALID_VALUE. ADMIN cannot be edited (409 PROTECTED_ROLE); only codes the caller holds can be \
                    changed (403). Returns the saved grid. Users of the role get the new menus at their next login or \
                    token refresh.""")
    @PutMapping("/roles/{id}/menu-permissions")
    @PreAuthorize("hasAuthority('role.permission.update')")
    public ApiResponse<RoleMenuPermissionsDto> saveMenuPermissions(@PathVariable long id,
                                                                   @Valid @RequestBody MenuPermissionsRequest body) {
        return ApiResponse.ok(menuPermissions.save(CurrentUser.get(), id, body.permissionCodes()));
    }

    // ---- global permission catalog

    @GetMapping("/permissions")
    @PreAuthorize("hasAnyAuthority('role.permission.read', 'permission.manage')")
    public ApiResponse<List<PermissionDto>> permissions() {
        return ApiResponse.list(roles.permissions(CurrentUser.get()));
    }

    @PostMapping("/permissions")
    @PreAuthorize("hasAuthority('permission.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<PermissionDto> createPermission(@Valid @RequestBody CreatePermissionRequest body) {
        return ApiResponse.created(roles.createPermission(CurrentUser.get(), body));
    }

    @PutMapping("/permissions/{code}")
    @PreAuthorize("hasAuthority('permission.manage')")
    public ApiResponse<PermissionDto> updatePermission(@PathVariable String code,
                                                       @Valid @RequestBody UpdatePermissionRequest body) {
        return ApiResponse.ok(roles.updatePermission(CurrentUser.get(), code, body));
    }

    @DeleteMapping("/permissions/{code}")
    @PreAuthorize("hasAuthority('permission.manage')")
    public ApiResponse<Void> deletePermission(@PathVariable String code) {
        roles.deletePermission(CurrentUser.get(), code);
        return ApiResponse.ok(null);
    }
}
