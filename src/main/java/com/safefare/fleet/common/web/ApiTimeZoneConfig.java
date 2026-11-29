package com.safefare.fleet.common.web;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Writes every {@link Instant} in JSON in the fleet's local zone with its offset, e.g. {@code 2026-11-17T18:01:48+05:30}
 * instead of {@code 2026-11-17T12:31:48Z}. Same instant, so clients that parse it are unaffected, and clients that show
 * the text as it is show IST. Storage stays UTC; request parameters still accept {@code Z} or any offset.
 */
@Configuration
public class ApiTimeZoneConfig {

    /** Spring Boot registers Module beans after the built-in JavaTimeModule, so this serializer wins. */
    @Bean
    SimpleModule apiTimeZoneModule(@Value("${fleet.api.time-zone:Asia/Kolkata}") ZoneId zone) {
        SimpleModule module = new SimpleModule("ApiTimeZone");
        module.addSerializer(Instant.class, new ZonedInstantSerializer(zone));
        return module;
    }

    static final class ZonedInstantSerializer extends StdSerializer<Instant> {

        private final DateTimeFormatter format;

        ZonedInstantSerializer(ZoneId zone) {
            super(Instant.class);
            this.format = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(zone);
        }

        @Override
        public void serialize(Instant value, JsonGenerator gen, SerializerProvider provider) throws IOException {
            gen.writeString(format.format(value));
        }
    }
}
