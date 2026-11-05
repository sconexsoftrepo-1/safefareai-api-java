package com.safefare.fleet.support;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.HashMap;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** Request helpers for the RBAC and tenant-context tests (optional X-Tenant-Id on every call). */
public abstract class RbacTestSupport extends IntegrationTestBase {

    protected ResultActions call(String method, String url, String token, Long tenantHeader, Object body)
            throws Exception {
        MockHttpServletRequestBuilder request = switch (method) {
            case "GET" -> get(url);
            case "POST" -> post(url);
            case "PUT" -> put(url);
            case "PATCH" -> patch(url);
            case "DELETE" -> delete(url);
            default -> throw new IllegalArgumentException(method);
        };
        request.header("Authorization", "Bearer " + token);
        if (tenantHeader != null) {
            request.header(TENANT_HEADER, tenantHeader);
        }
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        return mvc.perform(request);
    }

    protected ResultActions get_(String url, String token) throws Exception {
        return call("GET", url, token, null, null);
    }

    protected ResultActions get_(String url, String token, Long tenant) throws Exception {
        return call("GET", url, token, tenant, null);
    }

    protected Map<String, Object> newUser(String email, long roleId) {
        Map<String, Object> m = new HashMap<>();
        m.put("displayName", "RBAC User");
        m.put("email", email);
        m.put("password", "NewUserPass1");
        m.put("roleId", roleId);
        return m;
    }

    protected Map<String, Object> userUpdate(String displayName, String email, long roleId) {
        Map<String, Object> m = new HashMap<>();
        m.put("displayName", displayName);
        m.put("email", email);
        m.put("roleId", roleId);
        return m;
    }

    protected String loginToken(com.safefare.fleet.tenant.Tenant tenant, String email) throws Exception {
        return login(tenant, email);
    }

    /** The screen with the given menu key from a /me/permissions response, or a missing node. */
    protected static JsonNode screen(JsonNode mePermissions, String menuKey) {
        for (JsonNode s : mePermissions.at("/data/screens")) {
            if (menuKey.equals(s.path("menuKey").asText())) {
                return s;
            }
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    protected static JsonNode resource(JsonNode screen, String label) {
        for (JsonNode r : screen.path("resources")) {
            if (label.equals(r.path("label").asText())) {
                return r;
            }
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }
}
