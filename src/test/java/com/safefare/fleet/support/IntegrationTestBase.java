package com.safefare.fleet.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.role.Role;
import com.safefare.fleet.role.RoleRepository;
import com.safefare.fleet.security.PermissionResolver;
import com.safefare.fleet.tenant.Tenant;
import com.safefare.fleet.tenant.TenantRepository;
import com.safefare.fleet.user.User;
import com.safefare.fleet.user.UserRepository;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorResult;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Runs against the real SQL Server schema (validates the JPA mappings with ddl-auto=validate).
 * Every test is wrapped in a transaction that is rolled back, so no data is left behind.
 * The vendor is replaced by a Mockito stub.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@ActiveProfiles("it")
public abstract class IntegrationTestBase {

    protected static final String PASSWORD = "Integration1Pass";
    protected static final String TENANT_HEADER = "X-Tenant-Id";

    /**
     * Role permissions are tenant-specific: a new test tenant starts with none. These are the granular equivalents
     * of the former global defaults (migration V10 mapping), granted when a user of the role is created.
     * ADMIN needs none (full access within its tenant by policy).
     */
    protected static final Map<String, Set<String>> DEFAULT_GRANTS = Map.of(
            "FLEET OWNER", Set.of("alarm.handle", "alarm.read", "alarm.rule.read", "alarm.rule.create", "alarm.rule.update",
                    "alarm.rule.delete", "command.send", "voice.read", "voice.create", "device.read", "device.create",
                    "device.update", "device.delete", "group.read", "group.create", "group.update", "group.delete",
                    "maintenance.read", "maintenance.create", "maintenance.update", "driver.read", "driver.create",
                    "driver.update", "driver.delete", "dispatch.read", "dispatch.create", "dispatch.update",
                    "workforce.read", "workforce.create", "workforce.update", "geofence.read", "geofence.create",
                    "geofence.update", "geofence.delete", "own.data.read", "report.read", "report.schedule",
                    "track.read", "trip.create", "trip.update", "trip.delete", "video.live", "video.playback",
                    "vehicle.read", "vehicle.create", "vehicle.update", "vehicle.delete"),
            "OPERATOR", Set.of("alarm.handle", "alarm.read", "alarm.rule.read", "command.send", "voice.read",
                    "voice.create", "device.read", "group.read", "maintenance.read", "driver.read", "dispatch.read",
                    "geofence.read", "own.data.read", "report.read", "track.read", "video.live", "video.playback",
                    "vehicle.read"),
            "DRIVER", Set.of("own.data.read", "driver.app", "driver.app.work.read", "driver.app.work.respond",
                    "driver.app.work.execute", "driver.app.swap.create", "driver.app.shift.read", "driver.app.shift.start",
                    "driver.app.shift.end", "driver.app.leave.read", "driver.app.leave.create", "driver.app.leave.cancel",
                    "driver.app.checklist.read", "driver.app.checklist.submit", "driver.app.safety.read",
                    "driver.app.profile.read", "driver.app.profile.update"));

    /** Skipped (not failed) unless the database connection is configured; runs before the Spring context loads. */
    @BeforeAll
    static void requireDatabase() {
        Assumptions.assumeTrue(System.getenv("SAFEFARE_DB_HOST") != null && System.getenv("SAFEFARE_DB_PASSWORD") != null,
                "SAFEFARE_DB_* not set: database integration tests skipped");
    }

    @Autowired
    protected MockMvc mvc;
    @Autowired
    protected ObjectMapper json;
    @Autowired
    protected TenantRepository tenants;
    @Autowired
    protected UserRepository users;
    @Autowired
    protected RoleRepository roles;
    @Autowired
    protected PasswordEncoder passwordEncoder;
    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected PermissionResolver permissionResolver;
    @PersistenceContext
    protected EntityManager entityManager;

    @MockitoBean
    protected VendorClient vendor;

    /** Unless a test stubs a call, the vendor behaves as "not configured" (the current real state). */
    @BeforeEach
    void vendorNotConfiguredByDefault() {
        doReturn(VendorResult.notConfigured()).when(vendor).get(anyLong(), anyString(), anyMap(), any());
        doReturn(VendorResult.notConfigured()).when(vendor).post(anyLong(), anyString(), any(), any());
    }

    protected Tenant tenant() {
        String code = "IT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        return tenants.save(new Tenant(code, "Integration " + code, code.toLowerCase() + "/"));
    }

    /** A user of the tenant; the role's default permissions (if any) are granted in that tenant. */
    protected User user(Tenant tenant, String roleCode, String email) {
        grant(tenant, roleCode, DEFAULT_GRANTS.getOrDefault(roleCode, Set.of()).toArray(String[]::new));
        return userWithoutGrants(tenant, roleCode, email);
    }

    protected User userWithoutGrants(Tenant tenant, String roleCode, String email) {
        User u = new User(tenant.getId(), "IT " + roleCode, role(roleCode));
        u.setEmail(email);
        u.setPasswordHash(passwordEncoder.encode(PASSWORD));
        return users.save(u);
    }

    protected Role role(String code) {
        return roles.findByCode(code).orElseThrow();
    }

    /** Grants codes to a global role in one tenant only (role_permissions is tenant-specific). */
    protected void grant(Tenant tenant, String roleCode, String... codes) {
        long roleId = role(roleCode).getId();
        for (String code : codes) {
            jdbc.update("""
                    INSERT INTO dbo.role_permissions (tenant_id, role_id, permission_code)
                    SELECT ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM dbo.role_permissions
                                                     WHERE tenant_id = ? AND role_id = ? AND permission_code = ?)""",
                    tenant.getId(), roleId, code, tenant.getId(), roleId, code);
        }
        permissionResolver.invalidateRole(tenant.getId(), roleId);
    }

    protected List<String> granted(Tenant tenant, String roleCode) {
        return jdbc.queryForList("""
                SELECT permission_code FROM dbo.role_permissions WHERE tenant_id = ? AND role_id = ?
                ORDER BY permission_code""", String.class, tenant.getId(), role(roleCode).getId());
    }

    /** A user of a global role holding exactly the given permissions in a fresh tenant, signed in. */
    protected Session sessionWith(String roleCode, String... codes) throws Exception {
        Tenant t = tenant();
        grant(t, roleCode, codes);
        User u = userWithoutGrants(t, roleCode, roleCode.toLowerCase().replace(' ', '.') + "@" + t.getCode().toLowerCase() + ".test");
        return new Session(t, u, login(t, u.getEmail()));
    }

    /** A Safe-Fare Admin (tenant_id NULL, role ADMIN), signed in without a tenant code. */
    protected PlatformSession platform() throws Exception {
        String email = "safefare." + UUID.randomUUID().toString().substring(0, 8) + "@platform.test";
        User u = new User(null, "IT Safe-Fare Admin", role("ADMIN"));
        u.setEmail(email);
        u.setPasswordHash(passwordEncoder.encode(PASSWORD));
        users.save(u);
        String token = body(postJson("/api/v1/auth/login", null, Map.of("login", email, "password", PASSWORD))
                .andExpect(status().isOk())).at("/data/accessToken").asText();
        return new PlatformSession(u, token);
    }

    protected String login(Tenant tenant, String email) throws Exception {
        return body(postJson("/api/v1/auth/login", null,
                Map.of("tenantCode", tenant.getCode(), "login", email, "password", PASSWORD))
                .andExpect(status().isOk())).at("/data/accessToken").asText();
    }

    /** A tenant with one user of the given role, signed in. */
    protected Session session(String roleCode) throws Exception {
        Tenant t = tenant();
        User u = user(t, roleCode, roleCode.toLowerCase().replace(' ', '.') + "@" + t.getCode().toLowerCase() + ".test");
        return new Session(t, u, login(t, u.getEmail()));
    }

    protected ResultActions postJson(String url, String token, Object body) throws Exception {
        var request = post(url).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return mvc.perform(request);
    }

    protected JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    /** Flushes pending JPA changes first so plain SQL sees everything written in this test transaction. */
    protected long count(String sql, Object... args) {
        entityManager.flush();
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    public record PlatformSession(User user, String token) {
        public String bearer() {
            return "Bearer " + token;
        }
    }

    public record Session(Tenant tenant, User user, String token) {
        public String bearer() {
            return "Bearer " + token;
        }

        public long tenantId() {
            return tenant.getId();
        }
    }
}
