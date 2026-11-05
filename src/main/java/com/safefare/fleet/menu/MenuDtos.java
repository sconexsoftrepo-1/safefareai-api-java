package com.safefare.fleet.menu;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.ArrayList;
import java.util.List;

public final class MenuDtos {

    private MenuDtos() {
    }

    public record MenuNodeDto(Long id, Long parentId, String menuKey, String title, String routeKey, String routePath,
                              String icon, String requiredPermissionCode, int sortOrder, boolean visible,
                              boolean active, List<MenuNodeDto> children) {
        static MenuNodeDto of(MenuItem m) {
            return new MenuNodeDto(m.getId(), m.getParentId(), m.getMenuKey(), m.getTitle(), m.getRouteKey(),
                    m.getRoutePath(), m.getIcon(), m.getRequiredPermissionCode(), m.getSortOrder(), m.isVisible(),
                    m.isActive(), new ArrayList<>());
        }
    }

    public record MenuItemRequest(Long parentId,
                                  @NotBlank @Pattern(regexp = "^[a-z0-9._-]{1,100}$") String menuKey,
                                  @NotBlank @Size(max = 120) String title,
                                  @Size(max = 100) String routeKey,
                                  @Size(max = 255) @Pattern(regexp = "^/.*") String routePath,
                                  @Size(max = 100) String icon,
                                  @Size(max = 60) String requiredPermissionCode,
                                  Integer sortOrder,
                                  Boolean visible,
                                  Boolean active) {
    }
}
