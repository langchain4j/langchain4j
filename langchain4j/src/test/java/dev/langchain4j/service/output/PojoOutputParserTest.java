package dev.langchain4j.service.output;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import java.util.List;
import org.junit.jupiter.api.Test;

class PojoOutputParserTest {

    @Test
    void should_create_schema_for_enum_with_custom_toString() {

        // given
        enum MyEnumWithToString {
            A,
            B,
            C;

            @Override
            public String toString() {
                return "[" + name() + "]";
            }
        }

        assertThat(MyEnumWithToString.A.toString()).isEqualTo("[A]");

        class PojoWithEnum {
            private MyEnumWithToString myEnumWithToString;
        }

        PojoOutputParser<PojoWithEnum> parser = new PojoOutputParser<>(PojoWithEnum.class);

        // when
        String formatInstructions = parser.formatInstructions();

        // then
        assertThat(formatInstructions).contains("enum, must be one of [A, B, C]");
    }

    @Test
    void should_create_schema_for_list_of_enums() {

        // given
        enum Status {
            OPEN,
            CLOSED
        }

        class PojoWithEnumList {
            private List<Status> statuses;
        }

        PojoOutputParser<PojoWithEnumList> parser = new PojoOutputParser<>(PojoWithEnumList.class);

        // when
        String formatInstructions = parser.formatInstructions();

        // then
        assertThat(formatInstructions).contains("array of enum, must be one of [OPEN, CLOSED]");
    }

    static class PersonWithJsonPropertyName {

        @JsonProperty("full_name")
        String fullName;

        int age;
    }

    @Test
    void should_use_json_property_name_in_json_schema() {

        // when
        JsonObjectSchema rootElement = (JsonObjectSchema) new PojoOutputParser<>(PersonWithJsonPropertyName.class)
                .jsonSchema()
                .orElseThrow()
                .rootElement();

        // then
        assertThat(rootElement.properties()).containsOnlyKeys("full_name", "age");
    }

    @Test
    void should_use_json_property_name_in_format_instructions() {

        // when
        String formatInstructions = new PojoOutputParser<>(PersonWithJsonPropertyName.class).formatInstructions();

        // then
        assertThat(formatInstructions).contains("\"full_name\": (type: string)").doesNotContain("fullName");
    }

    @Test
    void should_parse_json_that_follows_the_json_schema() {

        // given
        PojoOutputParser<PersonWithJsonPropertyName> parser = new PojoOutputParser<>(PersonWithJsonPropertyName.class);
        JsonObjectSchema rootElement =
                (JsonObjectSchema) parser.jsonSchema().orElseThrow().rootElement();
        String json = "{\"%s\": \"Klaus\", \"age\": 42}"
                .formatted(rootElement.properties().keySet().iterator().next());

        // when
        PersonWithJsonPropertyName person = parser.parse(json);

        // then
        assertThat(person.fullName).isEqualTo("Klaus");
        assertThat(person.age).isEqualTo(42);
    }
}
