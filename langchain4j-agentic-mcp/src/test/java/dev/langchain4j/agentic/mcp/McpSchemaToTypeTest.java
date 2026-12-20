package dev.langchain4j.agentic.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class McpSchemaToTypeTest {

    @Test
    void enum_constraints_do_not_change_primitive_argument_types() {
        JsonObjectSchema parameters = JsonObjectSchema.builder()
                .addProperty(
                        "count",
                        JsonIntegerSchema.builder().enumValues(List.of(1)).build())
                .addProperty(
                        "ratio",
                        JsonNumberSchema.builder().enumValues(List.of(0.5)).build())
                .addProperty(
                        "enabled",
                        JsonBooleanSchema.builder().enumValues(List.of(true)).build())
                .build();

        assertThat(McpSchemaToType.arguments(parameters, new String[] {"count", "ratio", "enabled"}))
                .extracting(AgentArgument::type)
                .containsExactly(Integer.class, Double.class, Boolean.class);
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void reference_fan_out_through_any_of_stops_at_the_limit() {
        // D0 is anyOf [D1, D1], D1 is anyOf [D2, D2], ...: without a limit, 2^20 paths are walked
        // (and 2^40 with 40 levels).
        List<AgentArgument> arguments =
                McpSchemaToType.arguments(withProperty("x", "D0", fanOut(20)), new String[] {"x"});

        assertThat(arguments.get(0).type()).isEqualTo(Object.class);
    }

    @Test
    void reference_limit_is_shared_by_the_arguments_of_one_call() {
        Map<String, JsonSchemaElement> definitions = fanOut(20);
        definitions.put("S", JsonStringSchema.builder().build());
        JsonObjectSchema parameters = JsonObjectSchema.builder()
                .addProperty("x", reference("D0"))
                .addProperty("y", reference("S"))
                .definitions(definitions)
                .build();

        assertThat(McpSchemaToType.arguments(parameters, new String[] {"x", "y"}))
                .extracting(AgentArgument::type)
                .containsExactly(Object.class, Object.class);
        assertThat(McpSchemaToType.arguments(parameters, new String[] {"y"}))
                .extracting(AgentArgument::type)
                .containsExactly(String.class);
    }

    @Test
    void deeply_nested_references_map_to_object_without_stack_overflow() {
        List<AgentArgument> arguments =
                McpSchemaToType.arguments(withProperty("x", "E0", referenceChain(5_000)), new String[] {"x"});

        assertThat(arguments.get(0).type()).isEqualTo(Object.class);
    }

    @Test
    void deeply_nested_arrays_inside_references_do_not_overflow_the_stack() {
        // 64 definitions, each nesting 300 arrays before it references the next one: every reference
        // stays within the nesting limit, but the walk is 64 * 300 levels deep.
        Map<String, JsonSchemaElement> definitions = new LinkedHashMap<>();
        for (int i = 0; i < 64; i++) {
            JsonSchemaElement element = i == 63 ? JsonStringSchema.builder().build() : reference("A" + (i + 1));
            for (int level = 0; level < 300; level++) {
                element = JsonArraySchema.builder().items(element).build();
            }
            definitions.put("A" + i, element);
        }

        List<AgentArgument> arguments =
                McpSchemaToType.arguments(withProperty("x", "A0", definitions), new String[] {"x"});

        assertThat(arguments).hasSize(1);
    }

    @Test
    void references_within_the_limits_are_resolved() {
        List<AgentArgument> arguments =
                McpSchemaToType.arguments(withProperty("x", "E0", referenceChain(64)), new String[] {"x"});

        assertThat(arguments.get(0).type()).isEqualTo(String.class);
    }

    @Test
    void references_over_the_nesting_limit_map_to_object() {
        List<AgentArgument> arguments =
                McpSchemaToType.arguments(withProperty("x", "E0", referenceChain(65)), new String[] {"x"});

        assertThat(arguments.get(0).type()).isEqualTo(Object.class);
    }

    /**
     * D0 is anyOf [D1, D1], D1 is anyOf [D2, D2], and so on, {@code depth} levels down to a string.
     */
    private static Map<String, JsonSchemaElement> fanOut(int depth) {
        Map<String, JsonSchemaElement> definitions = new LinkedHashMap<>();
        for (int i = 0; i < depth; i++) {
            JsonReferenceSchema next = reference("D" + (i + 1));
            definitions.put("D" + i, JsonAnyOfSchema.builder().anyOf(next, next).build());
        }
        definitions.put("D" + depth, JsonStringSchema.builder().build());
        return definitions;
    }

    /**
     * E0 references E1, E1 references E2, and so on: {@code length} nested references, the last one a string.
     */
    private static Map<String, JsonSchemaElement> referenceChain(int length) {
        Map<String, JsonSchemaElement> definitions = new LinkedHashMap<>();
        for (int i = 1; i < length; i++) {
            definitions.put("E" + (i - 1), reference("E" + i));
        }
        definitions.put("E" + (length - 1), JsonStringSchema.builder().build());
        return definitions;
    }

    private static JsonObjectSchema withProperty(
            String name, String reference, Map<String, JsonSchemaElement> definitions) {
        return JsonObjectSchema.builder()
                .addProperty(name, reference(reference))
                .definitions(definitions)
                .build();
    }

    private static JsonReferenceSchema reference(String name) {
        return JsonReferenceSchema.builder().reference(name).build();
    }
}
