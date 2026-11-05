package com.safefare.fleet.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.IntegrationTestBase;
import com.safefare.fleet.tenant.Tenant;
import com.safefare.fleet.user.User;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuthIntegrationTest extends IntegrationTestBase {

    @Test
    void loginIssuesTokensStoresOnlyHashAndMeHidesSecrets() throws Exception {
        Tenant t = tenant();
        User u = user(t, "ADMIN", "admin@it.test");

        JsonNode login = body(postJson("/api/v1/auth/login", null,
                Map.of("tenantCode", t.getCode(), "login", "admin@it.test", "password", PASSWORD))
                .andExpect(status().isOk()));
        String refresh = login.at("/data/refreshToken").asText();
        assertThat(login.at("/data/tokenType").asText()).isEqualTo("Bearer");
        assertThat(login.at("/data/user/permissions").toString()).contains("user.read", "user.create", "user.update", "user.delete")
                .doesNotContain("tenant.all", "role.manage", "\"driver.app\"");
        assertThat(count("SELECT COUNT(*) FROM dbo.user_refresh_tokens WHERE user_id = ? AND token_hash = ?",
                u.getId(), AuthService.sha256(refresh))).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.user_refresh_tokens WHERE token_hash = ?", refresh)).isZero();

        String me = mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + login.at("/data/accessToken").asText()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value("admin@it.test"))
                .andReturn().getResponse().getContentAsString();
        assertThat(me).doesNotContain("password").doesNotContain("Hash");
    }

    @Test
    void wrongPasswordUnknownUserAndUnknownTenantLookTheSame() throws Exception {
        Tenant t = tenant();
        user(t, "ADMIN", "admin@it.test");
        for (Map<String, String> attempt : new Map[]{
                Map.of("tenantCode", t.getCode(), "login", "admin@it.test", "password", "WrongPass123"),
                Map.of("tenantCode", t.getCode(), "login", "nobody@it.test", "password", PASSWORD),
                Map.of("tenantCode", "NO-SUCH-TENANT", "login", "admin@it.test", "password", PASSWORD)}) {
            postJson("/api/v1/auth/login", null, attempt)
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.extend.errorCode").value("INVALID_CREDENTIALS"));
        }
    }

    @Test
    void accountLocksAfterMaxFailedLogins() throws Exception {
        Tenant t = tenant();
        user(t, "ADMIN", "admin@it.test");
        for (int i = 0; i < 5; i++) {
            postJson("/api/v1/auth/login", null,
                    Map.of("tenantCode", t.getCode(), "login", "admin@it.test", "password", "WrongPass123"))
                    .andExpect(status().isUnauthorized());
        }
        postJson("/api/v1/auth/login", null,
                Map.of("tenantCode", t.getCode(), "login", "admin@it.test", "password", PASSWORD))
                .andExpect(status().isUnauthorized());
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE tenant_id = ? AND locked_until > SYSUTCDATETIME()", t.getId()))
                .isEqualTo(1);
    }

    @Test
    void refreshRotatesAndReuseRevokesEverySession() throws Exception {
        Tenant t = tenant();
        User u = user(t, "ADMIN", "admin@it.test");
        String first = body(postJson("/api/v1/auth/login", null,
                Map.of("tenantCode", t.getCode(), "login", "admin@it.test", "password", PASSWORD))).at("/data/refreshToken").asText();

        String second = body(postJson("/api/v1/auth/refresh", null, Map.of("refreshToken", first))
                .andExpect(status().isOk())).at("/data/refreshToken").asText();
        assertThat(second).isNotEqualTo(first);

        postJson("/api/v1/auth/refresh", null, Map.of("refreshToken", first))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.extend.errorCode").value("INVALID_TOKEN"));
        postJson("/api/v1/auth/refresh", null, Map.of("refreshToken", second)).andExpect(status().isUnauthorized());
        assertThat(count("SELECT COUNT(*) FROM dbo.user_refresh_tokens WHERE user_id = ? AND revoked_at IS NULL", u.getId()))
                .isZero();
    }

    @Test
    void protectedEndpointsRequireAValidToken() throws Exception {
        mvc.perform(get("/api/v1/me")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        mvc.perform(get("/api/v1/me").header("Authorization", "Bearer not-a-jwt")).andExpect(status().isUnauthorized());
    }
}
