package com.safefare.fleet.menu;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.menu.MenuDtos.MenuItemRequest;
import com.safefare.fleet.menu.MenuDtos.MenuNodeDto;
import com.safefare.fleet.role.PermissionRepository;
import com.safefare.fleet.security.AuthPrincipal;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/** Global navigation (no tenant_id); writes require {@code menu.manage}. */
@Service
public class MenuService {

    private final MenuItemRepository menus;
    private final PermissionRepository permissions;
    private final AuditService audit;

    public MenuService(MenuItemRepository menus, PermissionRepository permissions, AuditService audit) {
        this.menus = menus;
        this.permissions = permissions;
        this.audit = audit;
    }

    /** Active, visible items the user may see; parents without visible children or a route are hidden. */
    @Transactional(readOnly = true)
    public List<MenuNodeDto> forUser(Set<String> userPermissions) {
        List<MenuNodeDto> tree = tree(m -> m.isActive() && m.isVisible()
                && (m.getRequiredPermissionCode() == null || userPermissions.contains(m.getRequiredPermissionCode())));
        return prune(tree);
    }

    /** Full tree for administration, including inactive and hidden items. */
    @Transactional(readOnly = true)
    public List<MenuNodeDto> all() {
        return tree(m -> true);
    }

    @Transactional(readOnly = true)
    public MenuNodeDto get(long id) {
        return MenuNodeDto.of(load(id));
    }

    @Transactional
    public MenuNodeDto create(AuthPrincipal actor, MenuItemRequest req) {
        MenuItem item = new MenuItem();
        apply(item, req);
        menus.saveAndFlush(item);
        audit.record(actor.tenantIdOrNull(), actor.userId(), "MENU_CREATE", "MENU_ITEM", item.getId(), null, req);
        return MenuNodeDto.of(item);
    }

    @Transactional
    public MenuNodeDto update(AuthPrincipal actor, long id, MenuItemRequest req) {
        MenuItem item = load(id);
        apply(item, req);
        menus.flush();
        audit.record(actor.tenantIdOrNull(), actor.userId(), "MENU_UPDATE", "MENU_ITEM", id, null, req);
        return MenuNodeDto.of(item);
    }

    @Transactional
    public void delete(AuthPrincipal actor, long id) {
        MenuItem item = load(id);
        if (menus.existsByParentId(id)) {
            throw new ApiException(ErrorCode.MENU_HAS_CHILDREN);
        }
        menus.delete(item);
        audit.record(actor.tenantIdOrNull(), actor.userId(), "MENU_DELETE", "MENU_ITEM", id, Map.of("menuKey", item.getMenuKey()), null);
    }

    private void apply(MenuItem item, MenuItemRequest req) {
        if (req.parentId() != null) {
            validateParent(item.getId(), req.parentId());
        }
        if (req.requiredPermissionCode() != null && !permissions.existsById(req.requiredPermissionCode())) {
            throw new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown permission code");
        }
        item.setParentId(req.parentId());
        item.setMenuKey(req.menuKey());
        item.setTitle(req.title().trim());
        item.setRouteKey(req.routeKey());
        item.setRoutePath(req.routePath());
        item.setIcon(req.icon());
        item.setRequiredPermissionCode(req.requiredPermissionCode());
        item.setSortOrder(req.sortOrder() == null ? 0 : req.sortOrder());
        item.setVisible(req.visible() == null || req.visible());
        item.setActive(req.active() == null || req.active());
    }

    /** The parent must exist and must not be the item itself or one of its descendants. */
    private void validateParent(Long itemId, Long parentId) {
        Map<Long, Long> parents = new HashMap<>();
        menus.findAll().forEach(m -> parents.put(m.getId(), m.getParentId()));
        if (!parents.containsKey(parentId)) {
            throw new ApiException(ErrorCode.INVALID_PARENT, "Parent menu item does not exist");
        }
        for (Long current = parentId; current != null; current = parents.get(current)) {
            if (Objects.equals(current, itemId)) {
                throw new ApiException(ErrorCode.INVALID_PARENT, "Parent would create a cycle");
            }
        }
    }

    private List<MenuNodeDto> tree(Predicate<MenuItem> include) {
        Map<Long, MenuNodeDto> nodes = new LinkedHashMap<>();
        List<MenuItem> items = menus.findAllOrdered().stream().filter(include).toList();
        items.forEach(m -> nodes.put(m.getId(), MenuNodeDto.of(m)));
        List<MenuNodeDto> roots = new ArrayList<>();
        for (MenuItem m : items) {
            MenuNodeDto parent = m.getParentId() == null ? null : nodes.get(m.getParentId());
            if (m.getParentId() == null) {
                roots.add(nodes.get(m.getId()));
            } else if (parent != null) {
                parent.children().add(nodes.get(m.getId()));
            }
        }
        return roots;
    }

    private static List<MenuNodeDto> prune(List<MenuNodeDto> nodes) {
        List<MenuNodeDto> kept = new ArrayList<>();
        for (MenuNodeDto n : nodes) {
            List<MenuNodeDto> children = prune(n.children());
            n.children().clear();
            n.children().addAll(children);
            if (!children.isEmpty() || n.routePath() != null) {
                kept.add(n);
            }
        }
        return kept;
    }

    private MenuItem load(long id) {
        return menus.findById(id).orElseThrow(() -> ApiException.notFound("Menu item"));
    }
}
