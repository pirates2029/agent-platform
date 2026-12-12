package com.pirates.gmail;

import org.junit.jupiter.api.Test;
import org.springframework.ai.google.genai.schema.JsonSchemaConverter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolSchemaSanitizerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static JsonNode read(String json) {
        return MAPPER.readTree(json);
    }

    private static String sanitizeToString(String json) {
        return ToolSchemaSanitizer.sanitize(json);
    }

    @Test
    void inlinesSimpleRefsAndStripsDefs() {
        String schema = """
                {
                  "type": "object",
                  "properties": {
                    "attachments": {
                      "type": "array",
                      "items": {"$ref": "#/$defs/Attachment"}
                    }
                  },
                  "$defs": {
                    "Attachment": {
                      "type": "object",
                      "properties": {"content": {"type": "string"}},
                      "required": ["content"]
                    }
                  }
                }
                """;

        JsonNode sanitized = read(sanitizeToString(schema));

        assertThat(sanitized.has("$defs")).isFalse();
        JsonNode items = sanitized.path("properties").path("attachments").path("items");
        assertThat(items.has("$ref")).isFalse();
        assertThat(items.path("properties").path("content").path("type").asText()).isEqualTo("string");
        assertThat(items.path("required").get(0).asText()).isEqualTo("content");
    }

    @Test
    void resolvesRefsNestedInsideDefs() {
        String schema = """
                {
                  "type": "object",
                  "properties": {"filter": {"$ref": "#/$defs/Filter"}},
                  "$defs": {
                    "Filter": {
                      "type": "object",
                      "properties": {"action": {"$ref": "#/$defs/Action"}}
                    },
                    "Action": {
                      "type": "object",
                      "properties": {"addLabelIds": {"type": "array", "items": {"type": "string"}}}
                    }
                  }
                }
                """;

        JsonNode sanitized = read(sanitizeToString(schema));

        JsonNode action = sanitized.path("properties").path("filter").path("properties").path("action");
        assertThat(action.path("properties").path("addLabelIds").path("type").asText()).isEqualTo("array");
        assertThat(sanitizeToString(schema)).doesNotContain("$defs").doesNotContain("$ref");
    }

    @Test
    void referenceCyclesDegradeToEmptySchemaInsteadOfHanging() {
        String schema = """
                {
                  "type": "object",
                  "properties": {"root": {"$ref": "#/$defs/Node"}},
                  "$defs": {
                    "Node": {
                      "type": "object",
                      "properties": {"next": {"$ref": "#/$defs/Node"}}
                    }
                  }
                }
                """;

        JsonNode sanitized = read(sanitizeToString(schema));

        assertThat(sanitized.path("properties").path("root").path("properties").has("next")).isTrue();
        assertThat(sanitizeToString(schema)).doesNotContain("$ref").doesNotContain("$defs");
    }

    @Test
    void schemasWithoutDefsAreStructurallyUnchanged() {
        String schema = "{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"}},\"required\":[\"q\"]}";

        assertThat(read(sanitizeToString(schema))).isEqualTo(read(schema));
    }

    @Test
    void invalidJsonFallsBackToOriginalText() {
        assertThat(ToolSchemaSanitizer.sanitize("not-json")).isEqualTo("not-json");
        assertThat(ToolSchemaSanitizer.sanitize("[1,2]")).isEqualTo("[1,2]");
        assertThat(ToolSchemaSanitizer.sanitize("")).isEqualTo("");
        assertThat(ToolSchemaSanitizer.sanitize(null)).isNull();
    }

    /**
     * Real Gmail tool schemas captured from the live server's tools/list: the raw
     * schemas with $defs must be rejected by Google's converter, the sanitized ones
     * must be accepted.
     */
    @Test
    void geminiConverterAcceptsSanitizedRealGmailSchemas() throws Exception {
        Map<String, String> schemas = loadSampleSchemas();
        assertThat(schemas).containsKeys("create_draft", "send_message", "update_label", "search_threads");

        for (Map.Entry<String, String> entry : schemas.entrySet()) {
            String toolName = entry.getKey();
            String original = entry.getValue();
            String sanitized = ToolSchemaSanitizer.sanitize(original);

            assertThat(sanitized).as(toolName).doesNotContain("$defs").doesNotContain("$ref");
            assertThatCode(() -> JsonSchemaConverter.convertToOpenApiSchema(
                    JsonSchemaConverter.fromJson(sanitized)))
                    .as("Gemini conversion of sanitized %s schema", toolName)
                    .doesNotThrowAnyException();

            if (original.contains("$defs")) {
                assertThatThrownBy(() -> JsonSchemaConverter.convertToOpenApiSchema(
                        JsonSchemaConverter.fromJson(original)))
                        .as("Gemini conversion of raw %s schema should be rejected", toolName)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    private static Map<String, String> loadSampleSchemas() throws Exception {
        try (InputStream in = ToolSchemaSanitizerTest.class.getResourceAsStream("/gmail/input-schemas.json")) {
            if (in == null) {
                throw new IllegalStateException("missing test resource /gmail/input-schemas.json");
            }
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            JsonNode root = MAPPER.readTree(json);
            Map<String, String> schemas = new java.util.LinkedHashMap<>();
            root.properties().forEach(entry ->
                    schemas.put(entry.getKey(), MAPPER.writeValueAsString(entry.getValue())));
            return schemas;
        }
    }
}
