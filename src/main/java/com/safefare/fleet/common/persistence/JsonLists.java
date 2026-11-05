package com.safefare.fleet.common.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import java.util.List;

/** JSON array columns ({@code nvarchar(max)}, default {@code N'[]'}) mapped to Java lists. */
public final class JsonLists {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonLists() {
    }

    static String write(List<?> value) {
        try {
            return MAPPER.writeValueAsString(value == null ? List.of() : value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot serialize JSON list", e);
        }
    }

    static <T> List<T> read(String json, TypeReference<List<T>> type) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored JSON list is malformed", e);
        }
    }

    @Converter
    public static class StringListConverter implements AttributeConverter<List<String>, String> {
        private static final TypeReference<List<String>> TYPE = new TypeReference<>() { };

        @Override
        public String convertToDatabaseColumn(List<String> attribute) {
            return write(attribute);
        }

        @Override
        public List<String> convertToEntityAttribute(String dbData) {
            return read(dbData, TYPE);
        }
    }

    @Converter
    public static class IntegerListConverter implements AttributeConverter<List<Integer>, String> {
        private static final TypeReference<List<Integer>> TYPE = new TypeReference<>() { };

        @Override
        public String convertToDatabaseColumn(List<Integer> attribute) {
            return write(attribute);
        }

        @Override
        public List<Integer> convertToEntityAttribute(String dbData) {
            return read(dbData, TYPE);
        }
    }
}
