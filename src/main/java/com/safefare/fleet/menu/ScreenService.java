package com.safefare.fleet.menu;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.role.PermissionRepository;
import com.safefare.fleet.security.AuthPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Global screens (menu_items) with their operations (menu_operations), and the caller's effective view of them.
 *
 * Frontend flow: GET /me/permissions returns the screens the caller can open (the menu item's required permission
 * is held, and one of its View operations if it has any) and, per screen, which operations are allowed (the
 * permission mapped to the operation is held). Buttons follow {@code allowed}; the backend still checks the exact permission on every API call.
 */
@Service
public class ScreenService {

    public record OperationDto(String operation, String permissionCode, String label, int sortOrder) {
        static OperationDto of(MenuOperation o) {
            return new OperationDto(o.getOperation(), o.getPermissionCode(), o.getLabel(), o.getSortOrder());
        }
    }

    public record ScreenDto(Long id, Long parentId, String menuKey, String title, String routePath, String icon,
                            String requiredPermissionCode, int sortOrder, boolean active, boolean visible,
                            List<OperationDto> operations) {
    }

    /** One operation as seen by the caller. */
    public record AllowedOperationDto(String operation, String permissionCode, String label, boolean allowed) {
    }

    /** Per resource (label): which of READ / CREATE / UPDATE / DELETE the caller may perform (null: not offered). */
    public record ResourceAccessDto(String label, Boolean read, Boolean create, Boolean update, Boolean delete) {
    }

    public record MyScreenDto(String menuKey, String title, String routePath, String icon, Long parentId,
                              boolean readOnly, List<ResourceAccessDto> resources, List<AllowedOperationDto> operations) {
    }

    public record MyPermissionsDto(long userId, boolean platform, Long homeTenantId, Long tenantId, long roleId,
                                   String roleCode, Set<String> permissions, List<MyScreenDto> screens) {
    }

    public record OperationRequest(@NotNull @Pattern(regexp = "READ|CREATE|UPDATE|DELETE|ACTION") String operation,
                                   @NotBlank @Size(max = 60) String permissionCode,
                                   @NotBlank @Size(max = 120) String label,
                                   Integer sortOrder) {
    }

    public record OperationsRequest(@NotNull @Size(max = 50) List<@Valid OperationRequest> operations) {
    }

    private final MenuItemRepository menus;
    private final MenuOperationRepository operations;
    private final PermissionRepository permissions;
    private final AuditService audit;

    public ScreenService(MenuItemRepository menus, MenuOperationRepository operations, PermissionRepository permissions,
                         AuditService audit) {
        this.menus = menus;
        this.operations = operations;
        this.permissions = permissions;
        this.audit = audit;
    }

    /** Every global screen with its operations (for the role-permission UI and platform administration). */
    @Transactional(readOnly = true)
    public List<ScreenDto> screens() {
        Map<Long, List<OperationDto>> ops = operationsByMenu();
        return menus.findAllOrdered().stream()
                .map(m -> new ScreenDto(m.getId(), m.getParentId(), m.getMenuKey(), m.getTitle(), m.getRoutePath(),
                        m.getIcon(), m.getRequiredPermissionCode(), m.getSortOrder(), m.isActive(), m.isVisible(),
                        ops.getOrDefault(m.getId(), List.of())))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<OperationDto> operations(String menuKey) {
        MenuItem menu = menus.findAllOrdered().stream().filter(m -> m.getMenuKey().equals(menuKey)).findFirst()
                .orElseThrow(() -> ApiException.notFound("Screen"));
        return operations.findByMenu(menu.getId()).stream().map(OperationDto::of).toList();
    }

    /** Platform: replaces the operations of one screen. */
    @Transactional
    public List<OperationDto> replaceOperations(AuthPrincipal actor, long menuId, List<OperationRequest> req) {
        menus.findById(menuId).orElseThrow(() -> ApiException.notFound("Menu item"));
        Set<String> codes = req.stream().map(OperationRequest::permissionCode).collect(Collectors.toSet());
        if (codes.size() != req.size()) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "A permission code can appear only once per screen");
        }
        Set<String> known = new HashSet<>();
        permissions.findAllById(codes).forEach(p -> known.add(p.getCode()));
        if (!known.containsAll(codes)) {
            Set<String> unknown = new TreeSet<>(codes);
            unknown.removeAll(known);
            throw new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown permission code: " + unknown);
        }
        List<OperationDto> before = operations.findByMenu(menuId).stream().map(OperationDto::of).toList();
        operations.deleteByMenu(menuId);
        int i = 0;
        for (OperationRequest o : req) {
            i++;
            operations.save(new MenuOperation(menuId, o.operation(), o.permissionCode(), o.label().trim(),
                    o.sortOrder() == null ? i * 10 : o.sortOrder()));
        }
        operations.flush();
        List<OperationDto> after = operations.findByMenu(menuId).stream().map(OperationDto::of).toList();
        audit.record(actor.tenantIdOrNull(), actor.userId(), "MENU_OPERATIONS", "MENU_ITEM", menuId, before, after);
        return after;
    }

    /** The caller's role, permissions, visible screens and allowed operations. */
    @Transactional(readOnly = true)
    public MyPermissionsDto forUser(AuthPrincipal me) {
        Set<String> held = me.permissions();
        return new MyPermissionsDto(me.userId(), me.isPlatform(), me.homeTenantId(), me.tenantIdOrNull(), me.roleId(),
                me.roleCode(), new TreeSet<>(held), screensFor(held));
    }

    /**
     * The menus a holder of {@code held} can open, in menu order, each with its allowed operations (also returned by
     * the login and refresh responses).
     */
    @Transactional(readOnly = true)
    public List<MyScreenDto> screensFor(Set<String> held) {
        Map<Long, List<OperationDto>> ops = operationsByMenu();
        List<MyScreenDto> screens = new ArrayList<>();
        for (MenuItem m : menus.findAllOrdered()) {
            if (!m.isActive() || !m.isVisible()
                    || (m.getRequiredPermissionCode() != null && !held.contains(m.getRequiredPermissionCode()))) {
                continue;
            }
            List<AllowedOperationDto> allowed = ops.getOrDefault(m.getId(), List.of()).stream()
                    .map(o -> new AllowedOperationDto(o.operation(), o.permissionCode(), o.label(),
                            held.contains(o.permissionCode())))
                    .toList();
            if (!canView(allowed)) {
                continue;
            }
            screens.add(new MyScreenDto(m.getMenuKey(), m.getTitle(), m.getRoutePath(), m.getIcon(), m.getParentId(),
                    readOnly(allowed), resources(allowed), allowed));
        }
        return screens;
    }

    /** A screen with View operations opens only for a holder of one of them (driver.app alone shows no driver screen). */
    private static boolean canView(List<AllowedOperationDto> ops) {
        return ops.stream().noneMatch(o -> "READ".equals(o.operation()))
                || ops.stream().anyMatch(o -> o.allowed() && "READ".equals(o.operation()));
    }

    /** Read-only: the screen offers no CREATE / UPDATE / DELETE / ACTION the caller may perform. */
    private static boolean readOnly(List<AllowedOperationDto> ops) {
        return ops.stream().noneMatch(o -> o.allowed() && !"READ".equals(o.operation()));
    }

    /** Groups CRUD operations by resource; an operation the screen does not offer is null. */
    private static List<ResourceAccessDto> resources(List<AllowedOperationDto> ops) {
        Map<String, Map<String, Boolean>> byLabel = new LinkedHashMap<>();
        for (AllowedOperationDto o : ops) {
            if (!"ACTION".equals(o.operation())) {
                byLabel.computeIfAbsent(o.label(), k -> new LinkedHashMap<>())
                        .merge(o.operation(), o.allowed(), Boolean::logicalOr);
            }
        }
        List<ResourceAccessDto> result = new ArrayList<>();
        byLabel.forEach((label, m) -> result.add(new ResourceAccessDto(label, m.get("READ"), m.get("CREATE"),
                m.get("UPDATE"), m.get("DELETE"))));
        return result;
    }

    private Map<Long, List<OperationDto>> operationsByMenu() {
        Map<Long, List<OperationDto>> result = new LinkedHashMap<>();
        operations.findAllOrdered().forEach(o ->
                result.computeIfAbsent(o.getMenuId(), k -> new ArrayList<>()).add(OperationDto.of(o)));
        return result;
    }
}
