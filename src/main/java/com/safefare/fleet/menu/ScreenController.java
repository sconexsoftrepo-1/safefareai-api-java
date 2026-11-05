package com.safefare.fleet.menu;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.menu.ScreenService.OperationDto;
import com.safefare.fleet.menu.ScreenService.OperationsRequest;
import com.safefare.fleet.menu.ScreenService.ScreenDto;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Global screens and their operations. Reading them is needed to configure role permissions; writing is platform-only. */
@RestController
@RequestMapping("/api/v1")
public class ScreenController {

    private final ScreenService screens;

    public ScreenController(ScreenService screens) {
        this.screens = screens;
    }

    @GetMapping("/screens")
    @PreAuthorize("hasAnyAuthority('role.permission.read', 'menu.manage')")
    public ApiResponse<List<ScreenDto>> screens() {
        return ApiResponse.list(screens.screens());
    }

    @GetMapping("/screens/{menuKey}/operations")
    @PreAuthorize("hasAnyAuthority('role.permission.read', 'menu.manage')")
    public ApiResponse<List<OperationDto>> operations(@PathVariable String menuKey) {
        return ApiResponse.list(screens.operations(menuKey));
    }

    @PutMapping("/menus/{id}/operations")
    @PreAuthorize("hasAuthority('menu.manage')")
    public ApiResponse<List<OperationDto>> replaceOperations(@PathVariable long id,
                                                             @Valid @RequestBody OperationsRequest body) {
        return ApiResponse.list(screens.replaceOperations(CurrentUser.get(), id, body.operations()));
    }
}
