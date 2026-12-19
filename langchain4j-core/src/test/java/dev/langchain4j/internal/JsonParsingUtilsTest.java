package dev.langchain4j.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonParseException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Comprehensive unit tests for JsonParsingUtils.extractAndParseJson method.
 * These tests cover various scenarios including nested JSON structures,
 * text with noise, multiple JSON blocks, and edge cases.
 */
class JsonParsingUtilsTest {

    /**
     * Test POJO class with various field types to test different JSON structures.
     * Includes primitive types, collections, and nested objects.
     */
    static class MyPojo {
        public String name;
        public int age;
        public List<String> tags;
        public Map<String, Object> extra;

        public MyPojo() {}

        public MyPojo(String name, int age) {
            this.name = name;
            this.age = age;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            MyPojo myPojo = (MyPojo) o;
            return age == myPojo.age && java.util.Objects.equals(name, myPojo.name);
        }
    }

    /**
     * Test basic JSON object extraction without any surrounding text.
     * This is the simplest case where the entire text is valid JSON.
     */
    @Test
    void extract_simple_object() throws Exception {
        String json = "{\"name\":\"Tom\",\"age\":18}";
        JsonParsingUtils.ParsedJson<MyPojo> result = JsonParsingUtils.extractAndParseJson(json, MyPojo.class);
        assertThat(result).isNotNull();
        assertThat(result.value().name).isEqualTo("Tom");
        assertThat(result.value().age).isEqualTo(18);
    }

    /**
     * Test JSON object extraction when surrounded by non-JSON text.
     * This tests the ability to find and extract JSON from mixed content.
     * The method should ignore the prefix and suffix text.
     */
    @Test
    void extract_object_with_prefix_suffix() throws Exception {
        String json = "prefix {\"name\":\"Jerry\",\"age\":20} suffix";
        JsonParsingUtils.ParsedJson<MyPojo> result = JsonParsingUtils.extractAndParseJson(json, MyPojo.class);
        assertThat(result).isNotNull();
        assertThat(result.value().name).isEqualTo("Jerry");
        assertThat(result.value().age).isEqualTo(20);
    }

    /**
     * Test JSON array extraction containing multiple objects.
     * This verifies that the method can handle array structures and
     * properly parse each element in the array.
     */
    @Test
    void extract_array() throws Exception {
        String json = "[{\"name\":\"A\",\"age\":1},{\"name\":\"B\",\"age\":2}]";
        JsonParsingUtils.ParsedJson<MyPojo[]> result = JsonParsingUtils.extractAndParseJson(json, MyPojo[].class);
        assertThat(result).isNotNull();
        assertThat(result.value().length).isEqualTo(2);
        assertThat(result.value()[0].name).isEqualTo("A");
        assertThat(result.value()[1].age).isEqualTo(2);
    }

    /**
     * Test JSON array extraction when surrounded by noise text.
     * This tests the lastIndexOf logic - it should find the outermost ']'
     * even when there are other characters before it.
     */
    @Test
    void extract_array_with_noise() throws Exception {
        String json = "abc [{\"name\":\"A\",\"age\":1},{\"name\":\"B\",\"age\":2}] xyz";
        JsonParsingUtils.ParsedJson<MyPojo[]> result = JsonParsingUtils.extractAndParseJson(json, MyPojo[].class);
        assertThat(result).isNotNull();
        assertThat(result.value().length).isEqualTo(2);
    }

    /**
     * Test nested array extraction with multiple levels of nesting.
     * This is a critical test for the lastIndexOf logic - it must find
     * the outermost closing bracket, not the inner ones.
     * The structure is: [[object1], [object2]]
     */
    @Test
    void extract_nested_array() throws Exception {
        String json = "[[{\"name\":\"A\",\"age\":1}],[{\"name\":\"B\",\"age\":2}]]";
        JsonParsingUtils.ParsedJson<MyPojo[][]> result = JsonParsingUtils.extractAndParseJson(json, MyPojo[][].class);
        assertThat(result).isNotNull();
        assertThat(result.value().length).isEqualTo(2);
        assertThat(result.value()[0][0].name).isEqualTo("A");
        assertThat(result.value()[1][0].name).isEqualTo("B");
    }

    /**
     * Test JSON object with an array field.
     * This verifies that the method can handle objects containing
     * array properties and parse them correctly.
     */
    @Test
    void extract_object_with_array_field() throws Exception {
        String json = "{\"name\":\"Tom\",\"age\":18,\"tags\":[\"a\",\"b\"]}";
        JsonParsingUtils.ParsedJson<MyPojo> result = JsonParsingUtils.extractAndParseJson(json, MyPojo.class);
        assertThat(result).isNotNull();
        assertThat(result.value().tags).containsExactly("a", "b");
    }

    /**
     * Test JSON object with a map/object field.
     * This verifies that the method can handle nested object structures
     * and parse complex JSON hierarchies.
     */
    @Test
    void extract_object_with_map_field() throws Exception {
        String json = "{\"name\":\"Tom\",\"age\":18,\"extra\":{\"k1\":123,\"k2\":\"v2\"}}";
        JsonParsingUtils.ParsedJson<MyPojo> result = JsonParsingUtils.extractAndParseJson(json, MyPojo.class);
        assertThat(result).isNotNull();
        assertThat(result.value().extra).containsEntry("k1", 123).containsEntry("k2", "v2");
    }

    /**
     * Test extraction when multiple JSON blocks are present in the text.
     * This is a key test for the lastIndexOf logic - it should extract
     * the last (rightmost) JSON block, not the first one.
     * The method should find the outermost closing brace/bracket from the end.
     */
    @Test
    void extract_multiple_json_blocks() throws Exception {
        String json = "foo {\"name\":\"A\",\"age\":1} bar {\"name\":\"B\",\"age\":2}";
        JsonParsingUtils.ParsedJson<MyPojo> result = JsonParsingUtils.extractAndParseJson(json, MyPojo.class);
        assertThat(result).isNotNull();
        // Should extract the last JSON block due to lastIndexOf logic
        assertThat(result.value().name).isEqualTo("B");
    }

    /**
     * Test behavior when no valid JSON is present in the text.
     * The method should return an empty Optional when no parseable
     * JSON structure can be found.
     */
    @Test
    void extract_invalid_json() throws Exception {
        String json = "not a json";
        assertThatThrownBy(() -> JsonParsingUtils.extractAndParseJson(json, MyPojo.class))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasRootCauseInstanceOf(JsonParseException.class);
    }

    /**
     * Test JSON object with array elements containing bracket characters.
     * This tests that the method correctly handles brackets that are
     * part of string content rather than JSON structure.
     * The lastIndexOf should not be confused by brackets in string values.
     */
    @Test
    void extract_json_with_inner_brackets() throws Exception {
        String json = "{\"name\":\"Tom\",\"age\":18,\"tags\":[\"a\",\"b\",\"[c]\"]}";
        JsonParsingUtils.ParsedJson<MyPojo> result = JsonParsingUtils.extractAndParseJson(json, MyPojo.class);
        assertThat(result).isNotNull();
        assertThat(result.value().tags).contains("[c]");
    }

    /**
     * Test complex JSON array with nested objects and arrays.
     * This comprehensive test verifies that the method can handle
     * complex nested structures and properly extract the entire array
     * using the lastIndexOf logic to find the outermost closing bracket.
     */
    @Test
    void extract_json_array_with_nested_objects_and_arrays() throws Exception {
        String json =
                "[{\"name\":\"Tom\",\"age\":18,\"tags\":[\"a\",\"b\"]},{\"name\":\"Jerry\",\"age\":20,\"tags\":[\"x\",\"y\"]}]";
        JsonParsingUtils.ParsedJson<MyPojo[]> result = JsonParsingUtils.extractAndParseJson(json, MyPojo[].class);
        assertThat(result).isNotNull();
        assertThat(result.value()[1].tags).containsExactly("x", "y");
    }

    static class LogEntry {
        public String log;
    }

    @Test
    void extract_object_with_closing_brace_in_string_and_prefix() throws Exception {
        String text = """
                Sure, here is the JSON:
                {"log":"Unexpected character '}' at position 42"}
                """;

        JsonParsingUtils.ParsedJson<LogEntry> result = JsonParsingUtils.extractAndParseJson(text, LogEntry.class);

        assertThat(result.value().log).isEqualTo("Unexpected character '}' at position 42");
    }

    @Test
    void extract_object_with_closing_bracket_in_string_and_prefix() throws Exception {
        String text = """
                Here is your result:
                {"log":"Error: unexpected ']' found"}
                """;

        JsonParsingUtils.ParsedJson<LogEntry> result = JsonParsingUtils.extractAndParseJson(text, LogEntry.class);

        assertThat(result.value().log).isEqualTo("Error: unexpected ']' found");
    }

    @Test
    void extract_array_with_closing_brace_in_string_and_prefix() throws Exception {
        String text = """
                The results are:
                [{"log":"missing '}'"},{"log":"ok"}]
                """;

        JsonParsingUtils.ParsedJson<LogEntry[]> result = JsonParsingUtils.extractAndParseJson(text, LogEntry[].class);

        assertThat(result.value()).hasSize(2);
        assertThat(result.value()[0].log).isEqualTo("missing '}'");
        assertThat(result.value()[1].log).isEqualTo("ok");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Here is the person: {\"name\":\"Klaus\",\"age\":42}. The confidence is in the range (0, 1].",
                "Sure! {\"name\":\"Klaus\",\"age\":42} Hope that helps :]",
                "Sure!\n```json\n{\"name\":\"Klaus\",\"age\":42}\n```\nConfidence (0, 1]",
                "Here you go: {\"name\":\"Klaus\",\"age\":42} }",
                "Here you go: {\"name\":\"Klaus\",\"age\":42} ] } ]"
            })
    void extract_object_with_prefix_and_unmatched_closing_bracket_after_it(String text) throws Exception {
        JsonParsingUtils.ParsedJson<MyPojo> result = JsonParsingUtils.extractAndParseJson(text, MyPojo.class);

        assertThat(result.value()).isEqualTo(new MyPojo("Klaus", 42));
        assertThat(result.json()).isEqualTo("{\"name\":\"Klaus\",\"age\":42}");
    }

    @Test
    void extract_array_with_prefix_and_unmatched_closing_bracket_after_it() throws Exception {
        String text = "The results are: [{\"log\":\"ok\"}] (scores in the range (0, 1])";

        JsonParsingUtils.ParsedJson<LogEntry[]> result = JsonParsingUtils.extractAndParseJson(text, LogEntry[].class);

        assertThat(result.value()).hasSize(1);
        assertThat(result.value()[0].log).isEqualTo("ok");
    }

    @Test
    void extract_fails_when_text_has_only_unmatched_closing_brackets() {
        String text = "no JSON here } ]";

        assertThatThrownBy(() -> JsonParsingUtils.extractAndParseJson(text, MyPojo.class))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasRootCauseInstanceOf(JsonParseException.class);
    }

    @Test
    void extract_fails_when_object_is_inside_an_array_with_an_extra_opening_bracket() {
        String text = "[[{\"name\":\"Klaus\",\"age\":42}]";

        assertThatThrownBy(() -> JsonParsingUtils.extractAndParseJson(text, MyPojo.class))
                .isExactlyInstanceOf(RuntimeException.class);
    }

    @Test
    void extract_fails_when_object_has_an_extra_opening_brace() {
        String text = "{{\"outerValue\":1,\"nested\":{\"nestedValue\":2}}";

        assertThatThrownBy(() -> JsonParsingUtils.extractAndParseJson(text, Map.class))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasRootCauseInstanceOf(JsonParseException.class);
    }

    @Test
    void extract_object_with_stray_bracket_in_quoted_prose_after_it() throws Exception {
        String text = "Sure! {\"name\":\"Klaus\",\"age\":42} He said \"ok :]\" bye";

        JsonParsingUtils.ParsedJson<MyPojo> result = JsonParsingUtils.extractAndParseJson(text, MyPojo.class);

        assertThat(result.value()).isEqualTo(new MyPojo("Klaus", 42));
    }
}
