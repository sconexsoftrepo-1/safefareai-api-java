package com.safefare.fleet.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ApiTimeZoneConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
            .withUserConfiguration(ApiTimeZoneConfig.class);

    @Test
    void responsesShowIstWithOffsetAndStillParseBack() {
        runner.run(ctx -> {
            ObjectMapper mapper = ctx.getBean(ObjectMapper.class);
            Instant start = Instant.parse("2026-11-17T12:31:48Z");
            String json = mapper.writeValueAsString(Map.of("startTime", start));
            assertThat(json).isEqualTo("{\"startTime\":\"2026-11-17T18:01:48+05:30\"}");
            // the tree path used by TenantColumnsAdvice
            assertThat(mapper.valueToTree(Map.of("t", start)).get("t").asText()).isEqualTo("2026-11-17T18:01:48+05:30");
            assertThat(mapper.readValue("\"2026-11-17T18:01:48+05:30\"", Instant.class)).isEqualTo(start);
            assertThat(mapper.readValue("\"2026-11-17T12:31:48Z\"", Instant.class)).isEqualTo(start);
        });
    }

    @Test
    void zoneIsConfigurable() {
        runner.withPropertyValues("fleet.api.time-zone=UTC").run(ctx -> assertThat(ctx.getBean(ObjectMapper.class)
                .writeValueAsString(Instant.parse("2026-11-17T12:31:48.5Z"))).isEqualTo("\"2026-11-17T12:31:48.5Z\""));
    }
}
