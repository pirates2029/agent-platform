package com.pirates.gmail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rewrites MCP tool input schemas into the subset Google Gemini accepts.
 *
 * <p>Google's hosted Gmail MCP server describes some tools (e.g. {@code create_draft},
 * {@code send_message}) with JSON Schema {@code $defs} + {@code $ref: "#/$defs/…"}.
 * Spring AI's {@code JsonSchemaConverter} rejects any schema containing a {@code $defs}
 * property ("Google's Structured Output schema doesn't support $defs property"), which
 * aborts request creation before the model ever runs. This sanitizer inlines every
 * {@code $defs}/{@code definitions} entry at its {@code $ref} sites and strips the
 * {@code $defs} blocks, recursively (defs may reference other defs; reference cycles
 * degrade to an empty schema). Schemas without references pass through structurally
 * unchanged, and any parse failure falls back to the original schema text.
 *
 * <p>Results are cached by schema content: tool definitions are re-wrapped per chat
 * turn, while a server's schemas are stable for the life of the process.
 */
public final class ToolSchemaSanitizer {

    private static final Logger log = LoggerFactory.getLogger(ToolSchemaSanitizer.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final ConcurrentHashMap<String, String> CACHE = new ConcurrentHashMap<>();

    private static final String DEFS_KEY = "$defs";
    private static final String DEFINITIONS_KEY = "definitions";
    private static final String REF_KEY = "$ref";

    private ToolSchemaSanitizer() {
    }

    /** Returns a Gemini-compatible equivalent of {@code inputSchema}, or the input unchanged on failure. */
    public static String sanitize(String inputSchema) {
        if (!StringUtils.hasText(inputSchema)) {
            return inputSchema;
        }
        return CACHE.computeIfAbsent(inputSchema, ToolSchemaSanitizer::sanitizeUncached);
    }

    static String sanitizeUncached(String inputSchema) {
        try {
            JsonNode root = MAPPER.readTree(inputSchema);
            if (root == null || !root.isObject()) {
                return inputSchema;
            }
            Map<String, JsonNode> defs = extractDefs(root);
            JsonNode resolved = resolve(root, defs, new ArrayDeque<>());
            return MAPPER.writeValueAsString(resolved);
        } catch (Exception ex) {
            log.warn("Failed to sanitize MCP tool schema (returning original): {}", ex.getMessage());
            return inputSchema;
        }
    }

    private static Map<String, JsonNode> extractDefs(JsonNode root) {
        Map<String, JsonNode> defs = new LinkedHashMap<>();
        collectDefs(root.get(DEFS_KEY), defs);
        collectDefs(root.get(DEFINITIONS_KEY), defs);
        return defs;
    }

    private static void collectDefs(JsonNode defsNode, Map<String, JsonNode> sink) {
        if (defsNode != null && defsNode.isObject()) {
            defsNode.properties().forEach(entry -> sink.put(entry.getKey(), entry.getValue()));
        }
    }

    private static JsonNode resolve(JsonNode node, Map<String, JsonNode> defs, Deque<String> resolutionStack) {
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            JsonNode refNode = object.get(REF_KEY);
            if (refNode != null && refNode.isTextual()) {
                String defName = defName(refNode.asText());
                if (defName != null) {
                    JsonNode resolved = resolveRef(defName, defs, resolutionStack);
                    if (resolved == null) {
                        // Reference cycle: degrade to an empty schema rather than recursing forever.
                        resolved = MAPPER.createObjectNode();
                    }
                    if (resolved.isObject()) {
                        // Merge sibling keys (everything except $ref/$defs/definitions).
                        ObjectNode merged = (ObjectNode) resolved;
                        object.properties().forEach(entry -> {
                            if (!REF_KEY.equals(entry.getKey())
                                    && !DEFS_KEY.equals(entry.getKey())
                                    && !DEFINITIONS_KEY.equals(entry.getKey())) {
                                merged.set(entry.getKey(), resolve(entry.getValue(), defs, resolutionStack));
                            }
                        });
                        return merged;
                    }
                    return resolved;
                }
            }
            ObjectNode copy = MAPPER.createObjectNode();
            object.properties().forEach(entry -> {
                if (!DEFS_KEY.equals(entry.getKey()) && !DEFINITIONS_KEY.equals(entry.getKey())) {
                    copy.set(entry.getKey(), resolve(entry.getValue(), defs, resolutionStack));
                }
            });
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = MAPPER.createArrayNode();
            for (int i = 0; i < node.size(); i++) {
                copy.add(resolve(node.get(i), defs, resolutionStack));
            }
            return copy;
        }
        return node;
    }

    private static JsonNode resolveRef(String defName, Map<String, JsonNode> defs, Deque<String> resolutionStack) {
        JsonNode def = defs.get(defName);
        if (def == null || resolutionStack.contains(defName)) {
            return null;
        }
        resolutionStack.push(defName);
        try {
            return resolve(def.deepCopy(), defs, resolutionStack);
        } finally {
            resolutionStack.pop();
        }
    }

    /** Extracts {@code X} from {@code #/$defs/X} / {@code #/definitions/X}; null for other refs. */
    private static String defName(String ref) {
        String defsPrefix = "#/$defs/";
        String definitionsPrefix = "#/definitions/";
        if (ref.startsWith(defsPrefix)) {
            return unescapePointer(ref.substring(defsPrefix.length()));
        }
        if (ref.startsWith(definitionsPrefix)) {
            return unescapePointer(ref.substring(definitionsPrefix.length()));
        }
        return null;
    }

    private static String unescapePointer(String pointerSegment) {
        // JSON Pointer escaping: ~1 -> /, ~0 -> ~
        return pointerSegment.replace("~1", "/").replace("~0", "~");
    }
}
