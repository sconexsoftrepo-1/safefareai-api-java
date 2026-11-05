package com.safefare.fleet.user;

import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class UserIntegrationTest extends IntegrationTestBase {

    private Map<String, Object> newUser(String email, long roleId) {
        Map<String, Object> m = new HashMap<>();
        m.put("displayName", "New User");
        m.put("email", email);
        m.put("password", "NewUserPass1");
        m.put("roleId", roleId);
        return m;
    }

    private long roleId(String code) {
        return role(code).getId();
    }

    @Test
    void crudLifecycleStoresBcryptHashAndSoftDeletes() throws Exception {
        Session admin = session("ADMIN");
        JsonNode created = body(postJson("/api/v1/users", admin.token(), newUser("new@it.test", roleId("OPERATOR")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value(201))
                .andExpect(jsonPath("$.data.parentUserId").value(admin.user().getId())));
        long id = created.at("/data/id").asLong();
        String hash = jdbc.queryForObject("SELECT password_hash FROM dbo.users WHERE id = ?", String.class, id);
        assertThat(hash).startsWith("$2").doesNotContain("NewUserPass1");

        mvc.perform(get("/api/v1/users").param("keyword", "new@").header("Authorization", admin.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));

        Map<String, Object> update = newUser("renamed@it.test", roleId("FLEET OWNER"));
        update.remove("password");
        update.put("displayName", "Renamed");
        update.put("parentUserId", admin.user().getId());
        mvc.perform(put("/api/v1/users/" + id).header("Authorization", admin.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(update)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.displayName").value("Renamed"))
                .andExpect(jsonPath("$.data.role.code").value("FLEET OWNER"));

        mvc.perform(delete("/api/v1/users/" + id).header("Authorization", admin.bearer())).andExpect(status().isOk());
        mvc.perform(get("/api/v1/users/" + id).header("Authorization", admin.bearer())).andExpect(status().isNotFound());
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND deleted_at IS NOT NULL", id)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.audit_log WHERE tenant_id = ? AND action IN ('USER_CREATE','USER_UPDATE','USER_DELETE')",
                admin.tenantId())).isEqualTo(3);
    }

    @Test
    void validationErrorsUseTheSharedEnvelope() throws Exception {
        Session admin = session("ADMIN");
        Map<String, Object> noContact = newUser(null, roleId("OPERATOR"));
        postJson("/api/v1/users", admin.token(), noContact)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("CONTACT_REQUIRED"));

        Map<String, Object> weak = newUser("weak@it.test", roleId("OPERATOR"));
        weak.put("password", "short");
        postJson("/api/v1/users", admin.token(), weak)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.extend.errorCode").value("PASSWORD_POLICY"));

        Map<String, Object> badEmail = newUser("not-an-email", roleId("OPERATOR"));
        postJson("/api/v1/users", admin.token(), badEmail)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.extend.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.extend.fieldErrors[0].field").value("email"));
    }

    @Test
    void authorizationAndNoPrivilegeEscalation() throws Exception {
        Session operator = session("OPERATOR");
        mvc.perform(get("/api/v1/users").header("Authorization", operator.bearer())).andExpect(status().isForbidden());

        // A user who may create users but holds only some permissions cannot hand out the (full-access) ADMIN role.
        Session creator = sessionWith("FLEET OWNER", "user.read", "user.create");
        postJson("/api/v1/users", creator.token(), newUser("pa@it.test", roleId("ADMIN")))
                .andExpect(status().isForbidden());

        Session admin = session("ADMIN");
        mvc.perform(delete("/api/v1/users/" + admin.user().getId()).header("Authorization", admin.bearer()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.extend.errorCode").value("OPERATION_NOT_ALLOWED"));
    }

    @Test
    void tenantIsolationReturnsNotFound() throws Exception {
        Session a = session("ADMIN");
        Session b = session("ADMIN");
        mvc.perform(get("/api/v1/users/" + b.user().getId()).header("Authorization", a.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/users").header("Authorization", a.bearer()))
                .andExpect(jsonPath("$.total").value(1));
    }

    @Test
    void duplicateEmailMapsTheFilteredUniqueIndexTo409() throws Exception {
        Session admin = session("ADMIN");
        postJson("/api/v1/users", admin.token(), newUser(admin.user().getEmail(), roleId("OPERATOR")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.extend.errorCode").value("EMAIL_TAKEN"));
    }
}
