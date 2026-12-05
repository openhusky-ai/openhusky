package dev.openhusky.ai.model;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.transport.ProviderConfig;

import java.io.IOException;

/**
 * Desired wire-level response format constraint for a {@link ChatRequest}.
 */
public sealed interface ResponseFormat
        permits ResponseFormat.Text, ResponseFormat.JsonObject, ResponseFormat.JsonSchema {

    /**
     * Unconstrained plain-text response (default).
     */
    record Text() implements ResponseFormat {
        public static final Text INSTANCE = new Text();
    }

    /**
     * Constrain the response to any valid JSON object.
     */
    record JsonObject() implements ResponseFormat {
        public static final JsonObject INSTANCE = new JsonObject();
    }

    /**
     * Constrain the response to a specific JSON Schema.
     */
    record JsonSchema(String name, String description, String schemaJson, boolean strict)
            implements ResponseFormat {

        public JsonSchema {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("ResponseFormat.JsonSchema name must not be blank");
            }
            name = name.trim();
            description = description == null ? "" : description.trim();
            if (schemaJson == null || schemaJson.isBlank()) {
                throw new IllegalArgumentException("ResponseFormat.JsonSchema schemaJson must not be blank");
            }
            JsonNode parsed = parseSchemaObject(schemaJson);
            schemaJson = parsed.toString();
        }

        public JsonNode schemaNode() {
            return parseSchemaObject(schemaJson);
        }

        private static JsonNode parseSchemaObject(String rawJson) {
            try {
                JsonNode node = ProviderConfig.sharedObjectMapper().readTree(rawJson);
                if (node == null || !node.isObject()) {
                    throw new IllegalArgumentException("ResponseFormat.JsonSchema schemaJson must be a JSON object");
                }
                return node;
            } catch (IOException e) {
                throw new IllegalArgumentException("Invalid ResponseFormat.JsonSchema JSON: " + e.getMessage(), e);
            }
        }
    }

    static Text text() {
        return Text.INSTANCE;
    }

    static JsonObject jsonObject() {
        return JsonObject.INSTANCE;
    }

    static JsonSchema jsonSchema(String name, String schemaJson) {
        return new JsonSchema(name, "", schemaJson, true);
    }

    static JsonSchema jsonSchema(String name, String description, String schemaJson, boolean strict) {
        return new JsonSchema(name, description, schemaJson, strict);
    }

    static JsonSchema jsonSchema(String name, String description, JsonNode schema, boolean strict) {
        if (schema == null || !schema.isObject()) {
            throw new IllegalArgumentException("ResponseFormat.JsonSchema schema must be a JSON object");
        }
        return new JsonSchema(name, description, schema.toString(), strict);
    }
}
