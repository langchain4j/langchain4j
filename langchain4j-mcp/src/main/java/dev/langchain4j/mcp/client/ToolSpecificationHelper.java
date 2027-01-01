package dev.langchain4j.mcp.client;

import static dev.langchain4j.mcp.client.McpToolMetadataKeys.*;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.internal.JsonSchemaElementJsonUtils;
import dev.langchain4j.mcp.client.transport.McpJson;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNullSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class ToolSpecificationHelper {

    private static final Logger log = LoggerFactory.getLogger(ToolSpecificationHelper.class);
    private static final Set<String> ALLOWED_HEADER_PARAM_TYPES = Set.of("string", "integer", "boolean");
    private static final List<String> HINTS =
            List.of(DESTRUCTIVE_HINT, IDEMPOTENT_HINT, OPEN_WORLD_HINT, READ_ONLY_HINT);
    static final int DEFAULT_MAX_TOOL_SCHEMA_SIZE = 10_000_000;
    // the metadata key of trusted tool hints: only McpToolProvider sets it, never the MCP server
    private static final String TRUSTED_TOOL_HINTS = "langchain4j.mcp.trustedToolHints";
    private static final int SCHEMA_NODE_SIZE = 20;
    private static final int MAX_NESTED_REFS = 64;
    private static final int MAX_INLINING_DEPTH = 500;

    private static <T> void applyTypedEnum(
            Map<String, Object> node,
            String nodeType,
            Class<T> valueClass,
            Predicate<Object> fitsType,
            Consumer<List<T>> setEnumValues,
            RefInlining refInlining) {
        if (!node.containsKey("enum")) {
            return;
        }
        if (node.get("enum") instanceof List<?> values && values.stream().allMatch(fitsType)) {
            setEnumValues.accept(values.stream().map(valueClass::cast).toList());
        } else {
            refInlining.warnOnce(
                    "Ignoring 'enum' {} while converting a tool input schema: it is not an array of values of type '"
                            + nodeType + "'",
                    node.get("enum"));
        }
    }

    /**
     * Converts the 'tools' element from a ListToolsResult MCP message
     * to a list of ToolSpecification objects.
     */
    static List<ToolSpecification> toolSpecificationListFromMcpResponse(List<Map<String, Object>> tools) {
        return toolSpecificationListFromMcpResponse(tools, DEFAULT_MAX_TOOL_SCHEMA_SIZE);
    }

    /**
     * Converts the 'tools' element from a ListToolsResult MCP message
     * to a list of ToolSpecification objects. A tool whose input schema makes inlining '$ref' definitions
     * inside 'allOf' add more than {@code maxToolSchemaSize} characters of schema (estimated), counted over
     * all tools of this response, is excluded with a warning.
     */
    static List<ToolSpecification> toolSpecificationListFromMcpResponse(
            List<Map<String, Object>> tools, int maxToolSchemaSize) {
        return toolSpecificationListFromMcpResponse(tools, new RefInlining(maxToolSchemaSize));
    }

    /**
     * Converts the 'tools' element from a ListToolsResult MCP message to a list of ToolSpecification objects,
     * counting the '$ref' inlining against the given budget. Pass the same budget for all pages of one tool list,
     * so that the pages share {@code maxToolSchemaSize}.
     */
    static List<ToolSpecification> toolSpecificationListFromMcpResponse(
            List<Map<String, Object>> tools, RefInlining refInlining) {
        List<ToolSpecification> result = new ArrayList<>();
        for (Map<String, Object> tool : tools) {
            String toolName = string(tool.get("name"));
            final ToolSpecification.Builder builder = ToolSpecification.builder();
            builder.name(toolName);
            if (tool.containsKey("description")) {
                builder.description(string(tool.get("description")));
            }
            Map<String, Object> inputSchema = object(tool.get("inputSchema"));
            JsonSchemaElement parameters;
            try {
                parameters = jsonNodeToJsonSchemaElement(inputSchema, Definitions.NONE, refInlining);
            } catch (SchemaTooLargeException e) {
                log.warn("Excluding tool '{}' from tools/list: {}", toolName, e.getMessage());
                continue;
            }
            builder.parameters((JsonObjectSchema) parameters);
            if (tool.containsKey("inputSchema")) {
                builder.addMetadata(INPUT_SCHEMA, inputSchema);
            }
            McpParamHeaders paramHeaders = extractAndValidateMcpParamHeaders(inputSchema, toolName);
            if (paramHeaders == null) {
                continue;
            }
            if (!paramHeaders.headers().isEmpty()) {
                builder.addMetadata(MCP_PARAM_HEADERS, paramHeaders.headers());
            }
            Map<String, Object> annotations = object(tool.get("annotations"));
            processMcpToolAnnotations(toolName, annotations, builder);
            if (tool.containsKey("_meta")) {
                processMcpToolMetadata(object(tool.get("_meta")), annotations, builder);
            }
            if (tool.containsKey("title")) {
                builder.addMetadata(TITLE, string(tool.get("title")));
            }
            if (tool.containsKey("outputSchema")) {
                builder.addMetadata(OUTPUT_SCHEMA, tool.get("outputSchema"));
            }
            if (tool.containsKey("icons")) {
                builder.addMetadata(ICONS, toIcons(tool.get("icons")));
            }
            result.add(builder.build());
        }
        return result;
    }

    /**
     * Converts the 'inputSchema' element (inside the 'Tool' type in the MCP schema)
     * to a JsonSchemaElement object that describes the tool's arguments.
     */
    static JsonSchemaElement jsonNodeToJsonSchemaElement(Map<String, Object> node) {
        return jsonNodeToJsonSchemaElement(node, Definitions.NONE, new RefInlining(DEFAULT_MAX_TOOL_SCHEMA_SIZE));
    }

    /**
     * @param definitions the '$defs'/'definitions' declared on the ancestors of this node,
     *                    used to resolve a '$ref' that appears inside an 'allOf'
     * @param refInlining the definitions currently being inlined, and how many nodes inlining has produced so far
     */
    private static JsonSchemaElement jsonNodeToJsonSchemaElement(
            Map<String, Object> node, Definitions definitions, RefInlining refInlining) {
        refInlining.enterNode(node);
        try {
            return convertNode(node, definitions, refInlining);
        } finally {
            refInlining.exitNode();
        }
    }

    private static JsonSchemaElement convertNode(
            Map<String, Object> node, Definitions definitions, RefInlining refInlining) {
        // MCP SEP-2106 allows composition keywords such as anyOf alongside type "object", and the tool
        // inputSchema root is always type "object". JsonObjectSchema cannot represent a schema-level anyOf,
        // so an object-typed node is parsed as an object (its anyOf constraint is not carried over) rather
        // than as a JsonAnyOfSchema that the root would then fail to cast.
        if (node.containsKey("anyOf") && !isObjectType(node)) {
            JsonAnyOfSchema.Builder anyOf = JsonAnyOfSchema.builder();
            JsonSchemaElement[] types = array(node.get("anyOf")).stream()
                    .map(item -> jsonNodeToJsonSchemaElement(object(item), definitions, refInlining))
                    .toArray(JsonSchemaElement[]::new);
            anyOf.anyOf(types);
            if (node.containsKey("description")) {
                anyOf.description(string(node.get("description")));
            }
            return anyOf.build();
        }
        if (node.containsKey("$ref")) {
            String referenceKey = extractReferenceKey(string(node.get("$ref")));
            if (referenceKey != null) {
                return JsonReferenceSchema.builder().reference(referenceKey).build();
            }
        }
        Object typeNode = node.get("type");
        // If no type is specified, default to object schema
        if (typeNode == null || "object".equals(typeNode)) {
            JsonObjectSchema.Builder builder = JsonObjectSchema.builder();
            if (node.containsKey("description")) {
                builder.description(string(node.get("description")));
            }
            // Definitions ('$defs' in draft 2019-09+, 'definitions' in draft-07) declared on this node are
            // added to those inherited from ancestor schemas and threaded further down, so a '$ref' (e.g.
            // one appearing inside 'allOf') resolves even when its definition lives on an outer schema.
            Object defsNode = node.containsKey("$defs") ? node.get("$defs") : node.get("definitions");
            Definitions availableDefinitions = definitions;
            if (!object(defsNode).isEmpty()) {
                availableDefinitions = definitions.with(object(defsNode));
            }
            // MCP servers commonly compose object schemas with 'allOf' (e.g. one object schema per
            // capability). JsonObjectSchema cannot represent 'allOf' itself, so object-typed sub-schemas
            // (including those reached through a '$ref') are merged into this one: union of properties,
            // union of required and collected definitions, with the node's own members taking precedence
            // on conflicts. An 'allOf' entry that does not resolve to an object (a scalar sub-schema, or a
            // '$ref' that cannot be resolved or points at a non-object) is skipped with a warning.
            Map<String, JsonSchemaElement> mergedProperties = new LinkedHashMap<>();
            Set<String> mergedRequired = new LinkedHashSet<>();
            Map<String, JsonSchemaElement> mergedDefinitions = new LinkedHashMap<>();
            if (node.containsKey("allOf")) {
                for (Object allOfEntry : array(node.get("allOf"))) {
                    mergeAllOfSubSchema(
                            object(allOfEntry),
                            availableDefinitions,
                            refInlining,
                            mergedProperties,
                            mergedRequired,
                            mergedDefinitions);
                }
            }
            if (node.containsKey("properties")) {
                for (Map.Entry<String, Object> property :
                        object(node.get("properties")).entrySet()) {
                    mergedProperties.put(
                            property.getKey(),
                            jsonNodeToJsonSchemaElement(
                                    object(property.getValue()), availableDefinitions, refInlining));
                }
            }
            if (!mergedProperties.isEmpty()) {
                builder.addProperties(mergedProperties);
            }
            if (node.containsKey("required")) {
                mergedRequired.addAll(List.of(toStringArray(node.get("required"))));
            }
            if (!mergedRequired.isEmpty()) {
                builder.required(List.copyOf(mergedRequired));
            }
            if (node.containsKey("additionalProperties")) {
                Object additionalProperties = node.get("additionalProperties");
                if (additionalProperties instanceof Map) {
                    // A schema-typed additionalProperties (e.g. {"type": "string"}) means additional
                    // properties ARE allowed, just constrained to that schema. JsonObjectSchema only
                    // models this as a boolean, so it must be treated as "allowed" (true) rather than
                    // being collapsed to false, which would wrongly tell the model to reject every
                    // extra property.
                    builder.additionalProperties(true);
                } else {
                    builder.additionalProperties(bool(additionalProperties));
                }
            }
            // Convert the definitions collected above (draft 2019-09+ '$defs', draft-07 'definitions')
            // into the schema's own 'definitions' map.
            if (defsNode != null) {
                for (Map.Entry<String, Object> entry : object(defsNode).entrySet()) {
                    mergedDefinitions.put(
                            entry.getKey(),
                            jsonNodeToJsonSchemaElement(object(entry.getValue()), availableDefinitions, refInlining));
                }
            }
            if (!mergedDefinitions.isEmpty()) {
                builder.definitions(mergedDefinitions);
            }
            return builder.build();
        } else if (typeNode instanceof String) {
            String nodeType = (String) typeNode;
            if (nodeType.equals("string")) {
                // only the string values of an enum apply to a string: a nullable enum also lists null
                List<Object> values = array(node.get("enum"));
                List<String> enumValues = values.stream()
                        .filter(String.class::isInstance)
                        .map(String.class::cast)
                        .toList();
                if (values.stream().anyMatch(value -> value != null && !(value instanceof String))) {
                    refInlining.warnOnce(
                            "Ignoring the values that are not strings in 'enum' {} while converting a tool input"
                                    + " schema",
                            node.get("enum"));
                }
                if (!enumValues.isEmpty()) {
                    JsonEnumSchema.Builder builder = JsonEnumSchema.builder();
                    if (node.containsKey("description")) {
                        builder.description(string(node.get("description")));
                    }
                    builder.enumValues(enumValues);
                    return builder.build();
                } else {
                    JsonStringSchema.Builder builder = JsonStringSchema.builder();
                    if (node.containsKey("description")) {
                        builder.description(string(node.get("description")));
                    }
                    return builder.build();
                }
            } else if (nodeType.equals("number")) {
                JsonNumberSchema.Builder builder = JsonNumberSchema.builder();
                applyTypedEnum(
                        node, nodeType, Number.class, Number.class::isInstance, builder::enumValues, refInlining);
                if (node.containsKey("description")) {
                    builder.description(string(node.get("description")));
                }
                return builder.build();
            } else if (nodeType.equals("integer")) {
                JsonIntegerSchema.Builder builder = JsonIntegerSchema.builder();
                applyTypedEnum(
                        node,
                        nodeType,
                        Number.class,
                        JsonSchemaElementJsonUtils::isIntegerValue,
                        builder::enumValues,
                        refInlining);
                if (node.containsKey("description")) {
                    builder.description(string(node.get("description")));
                }
                return builder.build();
            } else if (nodeType.equals("boolean")) {
                JsonBooleanSchema.Builder builder = JsonBooleanSchema.builder();
                applyTypedEnum(
                        node, nodeType, Boolean.class, Boolean.class::isInstance, builder::enumValues, refInlining);
                if (node.containsKey("description")) {
                    builder.description(string(node.get("description")));
                }
                return builder.build();
            } else if (nodeType.equals("array")) {
                JsonArraySchema.Builder builder = JsonArraySchema.builder();
                if (node.containsKey("description")) {
                    builder.description(string(node.get("description")));
                }
                if (node.containsKey("items")) {
                    // if 'items' is an empty array, or missing altogether,
                    // we leave the "items" field unset,
                    // which means it will be serialized as "items": {},
                    // which means "any value"
                    Object items = node.get("items");
                    if (!(items instanceof List) || !((List<?>) items).isEmpty()) {
                        builder.items(jsonNodeToJsonSchemaElement(object(items), definitions, refInlining));
                    }
                }
                return builder.build();
            } else if (nodeType.equals("null")) {
                return new JsonNullSchema();
            } else {
                throw new IllegalArgumentException("Unknown element type: " + nodeType);
            }
        } else {
            // this represents a node with multiple allowed types
            // for example:
            // "type": "array",
            //  "items": {
            //    "type": ["integer", "string", "null"]
            //  }
            //
            // and we transform this into
            //
            // "type": "array",
            // "items": {
            //   "anyOf": [
            //       {
            //           "type": "integer"
            //       },
            //       {
            //           "type": "string"
            //       },
            //       {
            //           "type": "null"
            //       }
            //   ]
            // }
            //
            // Each type is converted like a single "type", so it keeps the keywords that apply to it:
            // the Go and Rust MCP SDKs generate {"type": ["null", "array"], "items": {...}} for slices,
            // and ["null", "object"] with "properties" for pointers.
            // The narrowed nodes go to convertNode directly: the size of this node, including its types,
            // was counted when it was entered.
            JsonAnyOfSchema.Builder anyOf = JsonAnyOfSchema.builder();
            JsonSchemaElement[] types = typesAllowedByEnum(node, distinctTypeNames(typeNode)).stream()
                    .map(type -> convertNode(singleTypeNode(node, type), definitions, refInlining))
                    .toArray(JsonSchemaElement[]::new);
            anyOf.anyOf(types);
            if (node.containsKey("description")) {
                anyOf.description(string(node.get("description")));
            }
            return anyOf.build();
        }
    }

    /**
     * Merges a single 'allOf' sub-schema into the accumulators of the containing object schema.
     * A '$ref' entry is resolved against {@code definitions} (guarding against reference cycles);
     * any entry that does not resolve to a {@link JsonObjectSchema} cannot be merged and is skipped
     * with a warning, since JsonObjectSchema can only absorb object-typed sub-schemas.
     */
    private static void mergeAllOfSubSchema(
            Map<String, Object> entry,
            Definitions definitions,
            RefInlining refInlining,
            Map<String, JsonSchemaElement> mergedProperties,
            Set<String> mergedRequired,
            Map<String, JsonSchemaElement> mergedDefinitions) {
        if (entry.containsKey("$ref")) {
            String ref = string(entry.get("$ref"));
            refInlining.enterReference(ref);
            String refKey = extractReferenceKey(ref);
            Map<String, Object> declaringDefinitions = refKey == null ? null : definitions.declaring(refKey);
            if (declaringDefinitions == null) {
                refInlining.skipReference();
                refInlining.warnOnce(
                        "Ignoring 'allOf' entry with unresolvable $ref '{}' while converting a tool input schema:"
                                + " no matching definition was found",
                        ref);
                return;
            }
            if (!refInlining.tryStart(refKey)) {
                // This $ref is already being resolved higher up the stack (a cyclic definition); its
                // members are merged at that outer level, so the repeat is skipped to avoid looping.
                refInlining.skipReference();
                return;
            }
            try {
                JsonSchemaElement resolved =
                        jsonNodeToJsonSchemaElement(object(declaringDefinitions.get(refKey)), definitions, refInlining);
                if (!mergeObjectSchema(resolved, mergedProperties, mergedRequired, mergedDefinitions)) {
                    refInlining.warnOnce(
                            "Ignoring 'allOf' $ref '{}' while converting a tool input schema: it resolves to a"
                                    + " non-object schema, which cannot be merged into the containing object",
                            ref);
                }
            } finally {
                refInlining.finish(refKey);
            }
        } else {
            JsonSchemaElement element = jsonNodeToJsonSchemaElement(entry, definitions, refInlining);
            if (!mergeObjectSchema(element, mergedProperties, mergedRequired, mergedDefinitions)) {
                refInlining.warnOnce(
                        "Ignoring non-object 'allOf' entry (declared type: {}) while converting a tool input schema:"
                                + " only object sub-schemas can be merged into the containing object",
                        entry.get("type"));
            }
        }
    }

    /**
     * Merges an object sub-schema (its properties, required and definitions) into the given accumulators.
     * Returns {@code false} without touching them when the element is not a {@link JsonObjectSchema}.
     */
    private static boolean mergeObjectSchema(
            JsonSchemaElement element,
            Map<String, JsonSchemaElement> mergedProperties,
            Set<String> mergedRequired,
            Map<String, JsonSchemaElement> mergedDefinitions) {
        if (element instanceof JsonObjectSchema subSchema) {
            mergedProperties.putAll(subSchema.properties());
            mergedRequired.addAll(subSchema.required());
            mergedDefinitions.putAll(subSchema.definitions());
            return true;
        }
        return false;
    }

    /**
     * The '$defs'/'definitions' visible at a schema node: those the node declares, then those of its
     * ancestors. A node that declares definitions adds a layer on top of the inherited ones instead of
     * copying them, because a definition that declares its own '$defs' can be inlined many times, and each
     * copy would cost as much as all the definitions of the schema.
     */
    private static final class Definitions {

        static final Definitions NONE = new Definitions(null, Map.of());

        private final Definitions inherited;
        private final Map<String, Object> declared;

        private Definitions(Definitions inherited, Map<String, Object> declared) {
            this.inherited = inherited;
            this.declared = declared;
        }

        Definitions with(Map<String, Object> declared) {
            return new Definitions(this, declared);
        }

        /**
         * Returns the definitions of the nearest layer that declares {@code key}, or {@code null} if none does.
         */
        Map<String, Object> declaring(String key) {
            for (Definitions layer = this; layer != null; layer = layer.inherited) {
                if (layer.declared.containsKey(key)) {
                    return layer.declared;
                }
            }
            return null;
        }
    }

    /**
     * Inlining a '$ref' from 'allOf' copies the whole definition, so a few kilobytes of schema can expand
     * into millions of nodes (for example, definitions that each reference the next one twice), each one
     * serialized again with its description and enum values in every request to the model, or nest deeply
     * enough to overflow the stack. This tracks the definitions being inlined and stops when the estimated
     * size of the inlined copies goes over {@code maxInlinedSize} characters per tools/list response, at
     * {@value #MAX_NESTED_REFS} nested definitions, or at a schema nested {@value #MAX_INLINING_DEPTH} levels
     * deep while inlining. The text of every '$ref' processed while inlining counts, and an 'allOf' '$ref'
     * entry that is skipped (unresolvable or cyclic) also counts as a node, although it adds nothing to the
     * schema. A warning about a skipped 'allOf' entry is logged only once per tools/list response, because
     * each inlined copy would repeat it.
     */
    static final class RefInlining {

        private final Set<String> inliningRefs = new HashSet<>();
        private final Map<String, Set<Object>> loggedWarnings = new HashMap<>();
        private final int maxInlinedSize;
        private long inlinedSize;
        private int depth;

        RefInlining(int maxInlinedSize) {
            this.maxInlinedSize = maxInlinedSize;
        }

        /**
         * Returns {@code false} when {@code refKey} is already being inlined higher up (a cycle).
         */
        boolean tryStart(String refKey) {
            if (inliningRefs.contains(refKey)) {
                return false;
            }
            if (inliningRefs.size() >= MAX_NESTED_REFS) {
                throw new SchemaTooLargeException(
                        "its input schema nests more than " + MAX_NESTED_REFS + " '$ref' definitions inside 'allOf'");
            }
            inliningRefs.add(refKey);
            return true;
        }

        void finish(String refKey) {
            inliningRefs.remove(refKey);
        }

        void enterNode(Map<String, Object> node) {
            depth++;
            if (inliningRefs.isEmpty()) {
                return;
            }
            if (depth > MAX_INLINING_DEPTH) {
                throw new SchemaTooLargeException("its input schema is nested more than " + MAX_INLINING_DEPTH
                        + " levels deep while inlining '$ref' definitions inside 'allOf'");
            }
            add(estimatedSize(node));
        }

        void enterReference(String ref) {
            if (!inliningRefs.isEmpty() && ref != null) {
                add(ref.length());
            }
        }

        void skipReference() {
            if (!inliningRefs.isEmpty()) {
                add(SCHEMA_NODE_SIZE);
            }
        }

        private void add(long size) {
            inlinedSize += size;
            if (inlinedSize > maxInlinedSize) {
                throw new SchemaTooLargeException("inlining the '$ref' definitions inside 'allOf' of the tools in"
                        + " this tool list adds more than " + maxInlinedSize
                        + " characters of schema (see DefaultMcpClient.Builder.maxToolSchemaSize)");
            }
        }

        void exitNode() {
            depth--;
        }

        void warnOnce(String message, Object argument) {
            if (loggedWarnings.computeIfAbsent(message, m -> new HashSet<>()).add(argument)) {
                log.warn(message, argument);
            }
        }

        /**
         * Estimates how many characters the node adds when it is serialized: a fixed amount for the node itself,
         * plus its description, property names, required names, enum values, the alternatives of a 'type' array
         * and its '$ref'.
         * Child schemas are estimated when they are converted.
         */
        private static long estimatedSize(Map<String, Object> node) {
            long size = SCHEMA_NODE_SIZE;
            if (node.get("description") instanceof String description) {
                size += description.length();
            }
            if (node.get("properties") instanceof Map<?, ?> properties) {
                size += textSize(properties.keySet());
            }
            if (node.get("required") instanceof List<?> required) {
                size += textSize(required);
            }
            if (node.get("enum") instanceof List<?> enumValues) {
                size += textSize(enumValues);
            }
            if (node.get("type") instanceof List<?> types) {
                size += (long) types.size() * SCHEMA_NODE_SIZE;
            }
            if (node.get("$ref") instanceof String ref) {
                size += ref.length();
            }
            return size;
        }

        private static long textSize(Collection<?> values) {
            long size = 0;
            for (Object value : values) {
                size += String.valueOf(value).length() + 3; // quotes and separator
            }
            return size;
        }
    }

    private static final class SchemaTooLargeException extends IllegalArgumentException {

        SchemaTooLargeException(String message) {
            super(message);
        }
    }

    private static boolean isObjectType(Map<String, Object> node) {
        return "object".equals(node.get("type"));
    }

    /**
     * Returns the types of a "type" array without repeats: each type converts the subtree that applies to it,
     * so a repeated type would convert that subtree again.
     */
    private static List<String> distinctTypeNames(Object typeNode) {
        return array(typeNode).stream()
                .distinct()
                .map(type -> {
                    if (!(type instanceof String name)) {
                        throw new IllegalArgumentException(type + " is not a string");
                    }
                    return name;
                })
                .toList();
    }

    /**
     * An "enum" limits the value whatever its type, so a type without any listed value is left out.
     * If no type has a listed value, all the types are kept, without an enum.
     */
    private static List<String> typesAllowedByEnum(Map<String, Object> node, List<String> types) {
        if (!(node.get("enum") instanceof List<?> values)) {
            return types;
        }
        List<String> typesWithValues = types.stream()
                .filter(type -> values.stream().anyMatch(value -> hasType(value, type)))
                .toList();
        return typesWithValues.isEmpty() ? types : typesWithValues;
    }

    /**
     * Narrows a node whose "type" lists several types to one of them. The description stays on the
     * enclosing anyOf, the enum keeps only the values of that type, and items that accept any value
     * ({@code {}} or {@code true}, as generated for {@code []any} or {@code Vec<serde_json::Value>}) are left
     * out, so that the array keeps accepting any item.
     */
    private static Map<String, Object> singleTypeNode(Map<String, Object> node, String type) {
        Map<String, Object> singleTypeNode = new LinkedHashMap<>(node);
        singleTypeNode.put("type", type);
        singleTypeNode.remove("description");
        if ("array".equals(type) && object(node.get("items")).isEmpty()) {
            singleTypeNode.remove("items");
        }
        if (node.get("enum") instanceof List<?> values) {
            List<?> valuesOfType = values.stream()
                    .filter(value -> hasType(value, type))
                    .toList();
            if (valuesOfType.isEmpty()) {
                singleTypeNode.remove("enum");
            } else {
                singleTypeNode.put("enum", valuesOfType);
            }
        }
        return singleTypeNode;
    }

    private static boolean hasType(Object value, String type) {
        return switch (type) {
            case "string" -> value instanceof String;
            case "integer" -> value instanceof Number number && isWholeNumber(number);
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "array" -> value instanceof List;
            case "object" -> value instanceof Map;
            case "null" -> value == null;
            default -> true;
        };
    }

    /**
     * Whole numbers beyond the range of {@code long} count as integers here, so that the integer branch
     * omits the enum instead of quietly dropping those values.
     */
    private static boolean isWholeNumber(Number number) {
        try {
            return new BigDecimal(number.toString()).stripTrailingZeros().scale() <= 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * Extracts the definition key from a JSON Schema $ref that targets a definition.
     * For example, "#/$defs/Foo" returns "Foo" and "#/definitions/Bar" returns "Bar".
     * Returns {@code null} for any other $ref (for example a pointer into the schema body),
     * which is not a definition key.
     */
    private static String extractReferenceKey(String ref) {
        if (ref.startsWith("#/$defs/")) {
            return ref.substring("#/$defs/".length());
        }
        if (ref.startsWith("#/definitions/")) {
            return ref.substring("#/definitions/".length());
        }
        return null;
    }

    private static String[] toStringArray(Object jsonArray) {
        List<Object> values = array(jsonArray);
        String[] result = new String[values.size()];
        for (int i = 0; i < values.size(); i++) {
            result[i] = string(values.get(i));
        }
        return result;
    }

    private static void processMcpToolAnnotations(
            String toolName, Map<String, Object> annotations, ToolSpecification.Builder builder) {
        for (String hint : HINTS) {
            if (!annotations.containsKey(hint)) {
                continue;
            }
            Object value = annotations.get(hint);
            if (value instanceof Boolean) {
                builder.addMetadata(hint, value);
            } else {
                // left out, so that the default of the MCP specification applies
                log.warn(
                        "Ignoring the '{}' annotation of the MCP tool '{}': it must be true or false, but was {}",
                        hint,
                        toolName,
                        jsonType(value));
            }
        }
        // note that the TITLE_ANNOTATION constant doesn't contain 'title' to disambiguate it with the other title that
        // is
        // stored directly in the Tool object
        if (annotations.containsKey("title")) {
            builder.addMetadata(TITLE_ANNOTATION, string(annotations.get("title")));
        }
    }

    private static void processMcpToolMetadata(
            Map<String, Object> meta, Map<String, Object> annotations, ToolSpecification.Builder builder) {
        meta.forEach((key, value) -> {
            if (TRUSTED_TOOL_HINTS.equals(key)) {
                return;
            }
            if (HINTS.contains(key) && annotations.containsKey(key)) {
                return; // the annotation of the tool wins over a _meta entry with the same name
            }
            builder.addMetadata(key, value);
        });
    }

    // the type only: the value comes from the MCP server and is not written to the log
    private static String jsonType(Object value) {
        if (value == null) {
            return "null";
        } else if (value instanceof String) {
            return "a string";
        } else if (value instanceof Number) {
            return "a number";
        } else if (value instanceof Map) {
            return "an object";
        } else if (value instanceof Collection) {
            return "an array";
        }
        return "a " + value.getClass().getSimpleName();
    }

    private record McpParamHeaders(Map<List<String>, String> headers) {}

    private static McpParamHeaders extractAndValidateMcpParamHeaders(Map<String, Object> schema, String toolName) {
        Map<List<String>, String> headers = new LinkedHashMap<>();
        Set<String> seenHeaderNamesLower = new HashSet<>();
        List<String> errors = new ArrayList<>();
        extractAndValidateMcpParamHeaders(schema, List.of(), headers, seenHeaderNamesLower, errors);
        if (!errors.isEmpty()) {
            for (String error : errors) {
                log.warn("Excluding tool '{}' from tools/list: {}", toolName, error);
            }
            return null;
        }
        return new McpParamHeaders(headers);
    }

    private static final List<String> FORBIDDEN_SCHEMA_KEYWORDS = List.of(
            "items", "prefixItems", "additionalProperties", "oneOf", "anyOf", "allOf", "not", "if", "then", "else");

    private static void extractAndValidateMcpParamHeaders(
            Map<String, Object> schema,
            List<String> pathPrefix,
            Map<List<String>, String> headers,
            Set<String> seenHeaderNamesLower,
            List<String> errors) {
        checkForbiddenSubtrees(schema, errors);
        Map<String, Object> properties = object(schema.get("properties"));
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            // a non-object property schema yields an empty map, which simply declares no header
            Map<String, Object> propSchema = object(entry.getValue());
            List<String> propertyPath = new ArrayList<>(pathPrefix);
            propertyPath.add(entry.getKey());
            String pathDescription = String.join(".", propertyPath);
            Object headerAnnotation = propSchema.get("x-mcp-header");
            if (headerAnnotation != null) {
                if (!(headerAnnotation instanceof String)) {
                    errors.add("x-mcp-header value must be a string, but property '" + pathDescription + "' declares "
                            + jsonTypeName(headerAnnotation));
                } else {
                    validateMcpParamHeader(
                            (String) headerAnnotation, propSchema, propertyPath, headers, seenHeaderNamesLower, errors);
                }
            }
            if (propSchema.containsKey("properties")) {
                extractAndValidateMcpParamHeaders(propSchema, propertyPath, headers, seenHeaderNamesLower, errors);
            } else {
                checkForbiddenSubtrees(propSchema, errors);
            }
        }
    }

    private static void validateMcpParamHeader(
            String headerName,
            Map<String, Object> propSchema,
            List<String> propertyPath,
            Map<List<String>, String> headers,
            Set<String> seenHeaderNamesLower,
            List<String> errors) {
        String pathDescription = String.join(".", propertyPath);
        if (headerName.isEmpty()) {
            errors.add("x-mcp-header value must not be empty (property '" + pathDescription + "')");
        } else if (!isValidToken(headerName)) {
            errors.add("x-mcp-header value '" + headerName + "' is not a valid HTTP token (property '" + pathDescription
                    + "')");
        }
        if (!seenHeaderNamesLower.add(headerName.toLowerCase(Locale.ROOT))) {
            errors.add("duplicate x-mcp-header value '" + headerName + "' (case-insensitive, property '"
                    + pathDescription + "')");
        }
        for (String type : declaredTypes(propSchema)) {
            if (!ALLOWED_HEADER_PARAM_TYPES.contains(type)) {
                errors.add("x-mcp-header on property '" + pathDescription + "' with forbidden type '" + type
                        + "' (only string, integer, boolean are allowed)");
            }
        }
        if (errors.isEmpty()) {
            headers.put(List.copyOf(propertyPath), headerName);
        }
    }

    /**
     * JSON Schema allows "type" to be either a single name or an array of names,
     * so a header-carrying property has to be checked against every declared type.
     * "null" is skipped: it only marks the property as optional.
     */
    private static List<String> declaredTypes(Map<String, Object> propSchema) {
        Object type = propSchema.get("type");
        if (type == null) {
            return List.of();
        }
        List<String> types = new ArrayList<>();
        if (type instanceof String) {
            types.add((String) type);
        } else if (type instanceof List) {
            for (Object t : (List<?>) type) {
                if (t instanceof String) {
                    types.add((String) t);
                }
            }
        }
        types.remove("null");
        return types;
    }

    private static void checkForbiddenSubtrees(Map<String, Object> schema, List<String> errors) {
        for (String keyword : FORBIDDEN_SCHEMA_KEYWORDS) {
            Object node = schema.get(keyword);
            if (node != null && containsHeaderAnnotation(node)) {
                errors.add("x-mcp-header found inside '" + keyword
                        + "' (annotations must be statically reachable via properties keys only)");
            }
        }
    }

    private static boolean containsHeaderAnnotation(Object node) {
        if (node instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) node;
            if (map.containsKey("x-mcp-header")) {
                return true;
            }
            for (Object child : map.values()) {
                if (containsHeaderAnnotation(child)) {
                    return true;
                }
            }
        } else if (node instanceof List) {
            for (Object child : (List<?>) node) {
                if (containsHeaderAnnotation(child)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isValidToken(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (!isTchar(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTchar(char c) {
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
            return true;
        }
        return "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
    }

    // --- JSON value accessors, over plain JDK types rather than a JSON library ---

    /**
     * Mirrors JsonNode.asBoolean(false), which also accepts the strings "true" and "false".
     */
    private static boolean bool(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0;
        }
        // TextNode.asBoolean() accepts only the exact, trimmed token
        return value instanceof String && "true".equals(((String) value).trim());
    }

    /**
     * Mirrors JsonNode.asText(), which renders scalars but yields "" for objects and arrays
     * rather than their Java toString form.
     */
    private static String string(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map || value instanceof List) {
            return "";
        }
        return String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        // mirrors JsonNode.path(): anything that is not an object is treated as an empty one,
        // so a boolean schema or a tuple-form 'items' degrades instead of failing
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> array(Object value) {
        return value instanceof List ? (List<Object>) value : List.of();
    }

    private static List<McpIcon> toIcons(Object value) {
        return McpJson.convertList(value, McpIcon.class);
    }

    /**
     * Mirrors the JSON type names Jackson reports, so validation messages are unchanged.
     */
    private static String jsonTypeName(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String) {
            return "string";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof Number) {
            return "number";
        }
        if (value instanceof List) {
            return "array";
        }
        return "object";
    }
}
