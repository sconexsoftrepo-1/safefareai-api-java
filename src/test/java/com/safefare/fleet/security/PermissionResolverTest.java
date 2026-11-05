package com.safefare.fleet.security;

import com.safefare.fleet.security.PermissionResolver.UserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Permission resolution rules and cache behaviour (tenant in every key, invalidation, platform separation). */
class PermissionResolverTest {

    private NamedParameterJdbcTemplate jdbc;
    private PermissionResolver resolver;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        String[][] catalog = {{"user.read", "TENANT"}, {"user.create", "TENANT"}, {"driver.app", "TENANT"},
                {"tenant.all", "PLATFORM"}, {"role.manage", "PLATFORM"}};
        doAnswer(inv -> {
            RowCallbackHandler handler = inv.getArgument(2);
            for (String[] row : catalog) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getString("code")).thenReturn(row[0]);
                when(rs.getString("scope")).thenReturn(row[1]);
                handler.processRow(rs);
            }
            return null;
        }).when(jdbc).query(startsWith("SELECT code, scope"), anyMap(), any(RowCallbackHandler.class));
        resolver = new PermissionResolver(jdbc, Duration.ofMinutes(5));
    }

    @Test
    void tenantRolePermissionsNeverContainPlatformCodes() {
        when(jdbc.queryForList(contains("role_permissions"), anyMap(), eq(String.class)))
                .thenReturn(List.of("user.read", "tenant.all", "role.manage"));
        assertThat(resolver.tenantRolePermissions(1, 10, "DISPATCHER")).containsExactly("user.read");
    }

    @Test
    void adminHasEveryTenantCodeExceptDriverAppAndNoPlatformCode() {
        assertThat(resolver.tenantRolePermissions(1, 1, "ADMIN")).containsExactlyInAnyOrder("user.read", "user.create");
    }

    @Test
    void platformUserHasEveryCodeExceptDriverApp() {
        assertThat(resolver.platformPermissions())
                .containsExactlyInAnyOrder("user.read", "user.create", "tenant.all", "role.manage");
    }

    @Test
    void cacheKeyIncludesTheTenantAndInvalidationReloads() {
        when(jdbc.queryForList(contains("role_permissions"), eq(Map.of("tenantId", 1L, "roleId", 10L)), eq(String.class)))
                .thenReturn(List.of("user.read"), List.of("user.read", "user.create"));
        when(jdbc.queryForList(contains("role_permissions"), eq(Map.of("tenantId", 2L, "roleId", 10L)), eq(String.class)))
                .thenReturn(List.of("user.create"));

        assertThat(resolver.tenantRolePermissions(1, 10, "DISPATCHER")).containsExactly("user.read");
        assertThat(resolver.tenantRolePermissions(1, 10, "DISPATCHER")).containsExactly("user.read"); // cached
        assertThat(resolver.tenantRolePermissions(2, 10, "DISPATCHER")).containsExactly("user.create"); // other tenant
        verify(jdbc, times(1)).queryForList(contains("role_permissions"), eq(Map.of("tenantId", 1L, "roleId", 10L)), eq(String.class));

        resolver.invalidateRole(1, 10);
        assertThat(resolver.tenantRolePermissions(1, 10, "DISPATCHER")).containsExactlyInAnyOrder("user.read", "user.create");
        // Tenant 2 is untouched by tenant 1's invalidation.
        assertThat(resolver.tenantRolePermissions(2, 10, "DISPATCHER")).containsExactly("user.create");
        verify(jdbc, times(1)).queryForList(contains("role_permissions"), eq(Map.of("tenantId", 2L, "roleId", 10L)), eq(String.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void userInvalidationPicksUpRoleAndStatusChanges() {
        when(jdbc.query(contains("FROM dbo.users"), anyMap(), any(RowMapper.class)))
                .thenReturn(List.of(new UserAccess(5, 1L, 10, "DISPATCHER", true)),
                        List.of(new UserAccess(5, 1L, 11, "VIEWER", false)));
        assertThat(resolver.user(5).orElseThrow().roleCode()).isEqualTo("DISPATCHER");
        assertThat(resolver.user(5).orElseThrow().roleCode()).isEqualTo("DISPATCHER"); // cached
        resolver.invalidateUser(5);
        UserAccess changed = resolver.user(5).orElseThrow();
        assertThat(changed.roleCode()).isEqualTo("VIEWER");
        assertThat(changed.active()).isFalse();
    }

    @Test
    void zeroTtlDisablesCaching() {
        PermissionResolver uncached = new PermissionResolver(jdbc, Duration.ZERO);
        when(jdbc.queryForList(contains("role_permissions"), anyMap(), eq(String.class)))
                .thenReturn(List.of("user.read"), List.of("user.create"));
        assertThat(uncached.tenantRolePermissions(1, 10, "DISPATCHER")).containsExactly("user.read");
        assertThat(uncached.tenantRolePermissions(1, 10, "DISPATCHER")).containsExactly("user.create");
    }
}
