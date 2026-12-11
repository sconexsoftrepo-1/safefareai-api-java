package com.safefare.fleet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.safefare.fleet.support.OperationsTestBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Writes the OpenAPI (Swagger) contract to a file for the frontend / mobile teams. Opt-in:
 * {@code mvnw test -Dtest=OpenApiExportIntegrationTest -Dopenapi.export=docs/openapi.json}.
 */
@EnabledIfSystemProperty(named = "openapi.export", matches = ".+")
class OpenApiExportIntegrationTest extends OperationsTestBase {

    @Test
    void exportContract() throws Exception {
        JsonNode doc = json.readTree(mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(doc.path("paths").has("/api/v1/dispatches/{id}/journey")).isTrue();
        Path out = Path.of(System.getProperty("openapi.export"));
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out, json.copy().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(doc));
    }
}
