package com.safefare.fleet.auth;

import com.safefare.fleet.menu.ScreenService.MyScreenDto;
import com.safefare.fleet.user.UserDtos.CurrentUserDto;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public final class AuthDtos {

    private AuthDtos() {
    }

    /** tenantCode: the tenant of a tenant user; leave empty to sign in as the Safe-Fare Admin (platform). */
    public record LoginRequest(@Size(max = 50) String tenantCode,
                               @NotBlank @Size(max = 320) String login,
                               @NotBlank @Size(max = 72) String password) {
    }

    public record RefreshRequest(@NotBlank @Size(max = 200) String refreshToken) {
    }

    public record TokenResponse(String accessToken, String tokenType, long expiresIn,
                                String refreshToken, long refreshExpiresIn, CurrentUserDto user,
                                @Schema(description = "Menus the user can open (from the role's permissions in the "
                                        + "tenant), in menu order, with the allowed operations per menu and resource. "
                                        + "Same as GET /api/v1/me/permissions -> screens")
                                List<MyScreenDto> menus) {
    }
}
