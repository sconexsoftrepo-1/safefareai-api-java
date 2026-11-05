package com.safefare.fleet.user;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.menu.MenuDtos.MenuNodeDto;
import com.safefare.fleet.menu.MenuService;
import com.safefare.fleet.menu.ScreenService;
import com.safefare.fleet.menu.ScreenService.MyPermissionsDto;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.user.UserDtos.ChangePasswordRequest;
import com.safefare.fleet.user.UserDtos.CurrentUserDto;
import com.safefare.fleet.user.UserDtos.PreferencesDto;
import com.safefare.fleet.user.UserDtos.UpdateMeRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/me")
public class MeController {

    private final MeService me;
    private final MenuService menus;
    private final ScreenService screens;

    public MeController(MeService me, MenuService menus, ScreenService screens) {
        this.me = me;
        this.menus = menus;
        this.screens = screens;
    }

    @GetMapping
    public ApiResponse<CurrentUserDto> get() {
        return ApiResponse.ok(me.me(CurrentUser.get()));
    }

    @PatchMapping
    public ApiResponse<CurrentUserDto> update(@Valid @RequestBody UpdateMeRequest body) {
        return ApiResponse.ok(me.update(CurrentUser.get(), body));
    }

    @PostMapping("/password")
    public ApiResponse<Void> changePassword(@Valid @RequestBody ChangePasswordRequest body) {
        me.changePassword(CurrentUser.get(), body.currentPassword(), body.newPassword());
        return ApiResponse.ok(null);
    }

    @GetMapping("/menus")
    public ApiResponse<List<MenuNodeDto>> menus() {
        return ApiResponse.list(menus.forUser(CurrentUser.get().permissions()));
    }

    /**
     * Role, effective permissions, visible screens and the allowed operations per screen (for showing or hiding
     * create / edit / delete buttons). The backend enforces the same permissions on every API.
     */
    @GetMapping("/permissions")
    public ApiResponse<MyPermissionsDto> permissions() {
        return ApiResponse.ok(screens.forUser(CurrentUser.get()));
    }

    @GetMapping("/preferences")
    public ApiResponse<PreferencesDto> preferences() {
        return ApiResponse.ok(me.preferences(CurrentUser.get()));
    }

    @PutMapping("/preferences")
    public ApiResponse<PreferencesDto> savePreferences(@Valid @RequestBody PreferencesDto body) {
        return ApiResponse.ok(me.savePreferences(CurrentUser.get(), body));
    }
}
