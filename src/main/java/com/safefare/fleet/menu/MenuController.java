package com.safefare.fleet.menu;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.menu.MenuDtos.MenuItemRequest;
import com.safefare.fleet.menu.MenuDtos.MenuNodeDto;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/menus")
@PreAuthorize("hasAuthority('menu.manage')")
public class MenuController {

    private final MenuService menus;

    public MenuController(MenuService menus) {
        this.menus = menus;
    }

    @GetMapping
    public ApiResponse<List<MenuNodeDto>> all() {
        return ApiResponse.list(menus.all());
    }

    @GetMapping("/{id}")
    public ApiResponse<MenuNodeDto> get(@PathVariable long id) {
        return ApiResponse.ok(menus.get(id));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<MenuNodeDto> create(@Valid @RequestBody MenuItemRequest body) {
        return ApiResponse.created(menus.create(CurrentUser.get(), body));
    }

    @PutMapping("/{id}")
    public ApiResponse<MenuNodeDto> update(@PathVariable long id, @Valid @RequestBody MenuItemRequest body) {
        return ApiResponse.ok(menus.update(CurrentUser.get(), id, body));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable long id) {
        menus.delete(CurrentUser.get(), id);
        return ApiResponse.ok(null);
    }
}
