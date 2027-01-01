package dev.langchain4j.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.exception.ToolArgumentsException;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ToolArgumentsParserTest {

    @Test
    void should_parse_arguments_into_a_deep_read_only_map() {
        Map<String, Object> arguments =
                ToolArgumentsParser.argumentsAsReadOnlyMap("{\"a\":{\"b\":[\"x\",{\"c\":null}]},\"d\":\"e\",}");

        assertThat(arguments).containsEntry("d", "e");
        Map<?, ?> a = (Map<?, ?>) arguments.get("a");
        List<?> b = (List<?>) a.get("b");
        Map<?, ?> c = (Map<?, ?>) b.get(1);
        assertThat(c.containsKey("c")).isTrue();
        assertThat(c.get("c")).isNull();
        assertThatThrownBy(arguments::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(a::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(b::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(c::clear).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void should_give_an_empty_read_only_map_for_no_arguments() {
        assertThat(ToolArgumentsParser.argumentsAsReadOnlyMap(null)).isEmpty();
        assertThat(ToolArgumentsParser.argumentsAsReadOnlyMap(" ")).isEmpty();
        assertThat(ToolArgumentsParser.argumentsAsReadOnlyMap("null")).isEmpty();
    }

    @Test
    void should_fail_with_tool_arguments_exception_for_arguments_that_are_not_a_JSON_object() {
        for (String arguments : List.of("{\"a\":", "[1,2]")) {
            assertThatThrownBy(() -> ToolArgumentsParser.argumentsAsReadOnlyMap(arguments))
                    .isInstanceOf(ToolArgumentsException.class)
                    .hasMessageStartingWith("Tool arguments are not a valid JSON object");
        }
    }

    @Test
    void null_and_blank_give_empty_map() {
        assertThat(ToolArgumentsParser.argumentsAsMap(null)).isEmpty();
        assertThat(ToolArgumentsParser.argumentsAsMap("  ")).isEmpty();
    }

    @Test
    void the_json_literal_null_gives_an_empty_map() {
        assertThat(ToolArgumentsParser.argumentsAsMap("null")).isNotNull().isEmpty();
    }

    @Test
    void strict_and_lenient_forms() {
        assertThat(ToolArgumentsParser.argumentsAsMap("{\"a\":1}")).containsEntry("a", 1);
        assertThat(ToolArgumentsParser.argumentsAsMap("{\"a\":1,}")).containsEntry("a", 1);
        assertThat(ToolArgumentsParser.argumentsAsMap("\"{\\\"a\\\":\\\"b\\\"}\""))
                .containsEntry("a", "b");
    }

    @Test
    void helpers_handle_null_and_empty() {
        assertThat(ToolArgumentsParser.removeTrailingComma(null)).isNull();
        assertThat(ToolArgumentsParser.removeTrailingComma("")).isEmpty();
        assertThat(ToolArgumentsParser.removeTrailingComma("[1,]")).isEqualTo("[1]");
        assertThat(ToolArgumentsParser.normalizeJsonString(null)).isNull();
        assertThat(ToolArgumentsParser.normalizeJsonString("")).isEmpty();
        assertThat(ToolArgumentsParser.normalizeJsonString("\"{\\\"a\\\":1}\"")).isEqualTo("{\"a\":1}");
    }

    @Test
    void argument() {
        assertThat(ToolArgumentsParser.argumentsAsMap("{\"foo\":\"bar\", \"qux\": 12, \"abc\": 1.23}"))
                .containsEntry("foo", "bar")
                .containsEntry("qux", 12)
                .containsEntry("abc", 1.23);
    }

    @Test
    void argumentsAsExactMap_preserves_decimal_digits_and_leaves_other_values_unchanged() {
        Map<String, Object> arguments = ToolArgumentsParser.argumentsAsExactMap(
                "{\"foo\":\"bar\", \"qux\": 12, \"abc\": 0.10000000000000001, \"nested\": [{\"x\": 2.5000000000000001}],}");

        assertThat(arguments)
                .containsEntry("foo", "bar")
                .containsEntry("qux", 12)
                .containsEntry("abc", new BigDecimal("0.10000000000000001"));
        List<?> nested = (List<?>) arguments.get("nested");
        assertThat(((Map<?, ?>) nested.get(0)).get("x")).isEqualTo(new BigDecimal("2.5000000000000001"));
        assertThat(ToolArgumentsParser.argumentsAsExactMap("null")).isEmpty();
        assertThat(ToolArgumentsParser.argumentsAsExactMap(" ")).isEmpty();
    }

    @Test
    void argument_comma() {
        assertThat(ToolArgumentsParser.argumentsAsMap("{\"foo\":\"bar\", \"qux\": 12,}"))
                .containsEntry("foo", "bar")
                .containsEntry("qux", 12);
    }

    @Test
    void argument_leading_trailing_quotes() {
        assertThat(ToolArgumentsParser.argumentsAsMap("\"{\"foo\":\"bar\"}\"")).containsEntry("foo", "bar");
    }

    @Test
    void argumentsAsMap_should_parse_arguments_containing_escaped_double_quotes_1() {

        // given JSON containing escaped double quotes (\")
        String arguments = """
                {"arg0":"SELECT COUNT(A) FROM \\"Samples\\".\\"samples.example.com\\".\\"zip_lookup.csv\\""}
                """;

        // when
        Map<String, Object> argumentsMap = ToolArgumentsParser.argumentsAsMap(arguments);

        // then result does not contain escaping
        assertThat(argumentsMap).containsEntry("arg0", """
                SELECT COUNT(A) FROM "Samples"."samples.example.com"."zip_lookup.csv"
                """.trim());
    }

    @Test
    void argumentsAsMap_should_parse_arguments_containing_escaped_double_quotes_2() {

        // given JSON containing escaped double quotes (\")
        String arguments = """
                {
                    "conditionalTaskCreation":{
                        "firstNameInput":"${$context.personal_info.first_name}",
                        "lastNameInput":"${$context.personal_info.last_name}",
                        "conditionInput":"${($context.personal_info.first_name | startswith(\\"d\\"))}"
                    }
                }
                """;

        // when
        Map<String, Object> argumentsMap = ToolArgumentsParser.argumentsAsMap(arguments);

        // then result does not contain escaping
        assertThat(argumentsMap)
                .containsEntry(
                        "conditionalTaskCreation",
                        Map.of(
                                "firstNameInput", "${$context.personal_info.first_name}",
                                "lastNameInput", "${$context.personal_info.last_name}",
                                "conditionInput", """
                        ${($context.personal_info.first_name | startswith("d"))}
                        """.trim()));
    }

    @Test
    void argument_leading_trailing_and_escaped_quotes() {
        assertThat(ToolArgumentsParser.argumentsAsMap("\"{\\\"foo\\\":\\\"bar\\\"}\""))
                .containsEntry("foo", "bar");
    }

    @Test
    void argument_comma_array() {
        Map<String, Object> argumentsAsMap = ToolArgumentsParser.argumentsAsMap(
                "{\"key\":[{\"foo\":\"bar\", \"qux\": 12,},{\"foo\":\"bar\", \"qux\": 12,},]}");
        assertThat(argumentsAsMap).containsOnlyKeys("key");

        List<Object> keys = (List<Object>) argumentsAsMap.get("key");
        keys.forEach(key -> {
            assertThat(key).isInstanceOf(LinkedHashMap.class);
            assertThat(((LinkedHashMap<?, ?>) key).containsKey("foo")).isTrue();
            assertThat(((LinkedHashMap<?, ?>) key).containsKey("qux")).isTrue();
            assertThat(((LinkedHashMap<?, ?>) key).get("foo")).isEqualTo("bar");
            assertThat(((LinkedHashMap<?, ?>) key).get("qux")).isEqualTo(12);
        });
    }

    @ParameterizedTest
    @MethodSource
    void should_remove_trailing_comma(String inputJson, String expectedOutputJson) {
        String outputJson = ToolArgumentsParser.removeTrailingComma(inputJson);
        assertThat(outputJson).isEqualTo(expectedOutputJson);
    }

    private static Stream<Arguments> should_remove_trailing_comma() {
        return Stream.of(
                Arguments.of("{\"name\":\"John\",\"age\":30}", "{\"name\":\"John\",\"age\":30}"),
                Arguments.of("{\"name\":\"John\",\"age\":30,}", "{\"name\":\"John\",\"age\":30}"),
                Arguments.of("[\"apple\",\"banana\"]", "[\"apple\",\"banana\"]"),
                Arguments.of("[\"apple\",\"banana\",]", "[\"apple\",\"banana\"]"),
                Arguments.of(
                        "{\"person\":{\"name\":\"John\",\"age\":30},\"city\":\"New York\"}",
                        "{\"person\":{\"name\":\"John\",\"age\":30},\"city\":\"New York\"}"),
                Arguments.of(
                        "{\"person\":{\"name\":\"John\",\"age\":30,},\"city\":\"New York\",}",
                        "{\"person\":{\"name\":\"John\",\"age\":30},\"city\":\"New York\"}"),
                Arguments.of(
                        "[{\"name\":\"John\",\"hobbies\":[\"reading\",\"swimming\"]}]",
                        "[{\"name\":\"John\",\"hobbies\":[\"reading\",\"swimming\"]}]"),
                Arguments.of(
                        "[{\"name\":\"John\",\"hobbies\":[\"reading\",\"swimming\",],},]",
                        "[{\"name\":\"John\",\"hobbies\":[\"reading\",\"swimming\"]}]"),
                Arguments.of("{,}", "{}"),
                Arguments.of("[,]", "[]"),
                Arguments.of("{\"name\":\"John\"}", "{\"name\":\"John\"}"),
                Arguments.of("{\"name\":\"John\",}", "{\"name\":\"John\"}"),
                Arguments.of(
                        "{\"a\":[{\"b\":{\"c\":[],},\"d\":{},},],\"e\":\"value\",}",
                        "{\"a\":[{\"b\":{\"c\":[]},\"d\":{}}],\"e\":\"value\"}"),
                Arguments.of(
                        "{\"a\":\"value1\", /*comment*/ \"b\":\"value2\",}",
                        "{\"a\":\"value1\", /*comment*/ \"b\":\"value2\"}"),
                Arguments.of("{ \"name\" : \"John\" , \"age\" : 30 , }", "{ \"name\" : \"John\" , \"age\" : 30  }"),
                Arguments.of(
                        "{\n  \"name\": \"John\",\n  \"age\": 30,\n}", "{\n  \"name\": \"John\",\n  \"age\": 30\n}"));
    }
}
