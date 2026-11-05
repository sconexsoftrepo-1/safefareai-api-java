package com.safefare.fleet.auth;

import com.safefare.fleet.auth.AuthDtos.LoginRequest;
import com.safefare.fleet.auth.AuthDtos.RefreshRequest;
import com.safefare.fleet.auth.AuthDtos.TokenResponse;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.web.ClientInfo;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.security.CurrentUser;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    /** Public: no bearer token. */
    @SecurityRequirements
    @PostMapping("/login")
    public ApiResponse<TokenResponse> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request) {
        return ApiResponse.ok(auth.login(body.tenantCode(), body.login(), body.password(), ClientInfo.from(request)));
    }

    /** Public: authenticated by the refresh token in the body. */
    @SecurityRequirements
    @PostMapping("/refresh")
    public ApiResponse<TokenResponse> refresh(@Valid @RequestBody RefreshRequest body, HttpServletRequest request) {
        return ApiResponse.ok(auth.refresh(body.refreshToken(), ClientInfo.from(request)));
    }

    /** Requires the bearer access token. */
    @PostMapping("/logout")
    public ApiResponse<Void> logout(@Valid @RequestBody RefreshRequest body) {
        AuthPrincipal me = CurrentUser.get();
        auth.logout(body.refreshToken(), me.userId());
        return ApiResponse.ok(null);
    }
}
