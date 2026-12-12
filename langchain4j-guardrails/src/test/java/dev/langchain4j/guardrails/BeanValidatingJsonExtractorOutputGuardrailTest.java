package dev.langchain4j.guardrails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.guardrail.GuardrailResult;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import jakarta.validation.Validation;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import jakarta.validation.groups.Default;
import java.util.List;
import org.junit.jupiter.api.Test;

class BeanValidatingJsonExtractorOutputGuardrailTest {

    record Person(@NotBlank String name, @Min(0) int age) {}

    record Team(@NotBlank String name, @Size(min = 1) List<@NotBlank String> members) {}

    interface Strict {}

    record Range(int from, int to) {

        @AssertTrue(message = "from must not be after to")
        public boolean isOrdered() {
            return from <= to;
        }
    }

    record Code(@Size(max = 3, groups = Strict.class) String value) {}

    static String reprompt(OutputGuardrailResult result) {
        return result.getReprompt().orElseThrow();
    }

    @Test
    void valid_object_should_succeed_with_the_object() {

        var guardrail = new BeanValidatingJsonExtractorOutputGuardrail<>(Person.class);

        OutputGuardrailResult result = guardrail.validate(AiMessage.from("{\"name\":\"Ann\",\"age\":30}"));

        assertThat(result.result()).isEqualTo(GuardrailResult.Result.SUCCESS);
        assertThat((Object) result.successfulResult()).isEqualTo(new Person("Ann", 30));
    }

    @Test
    void invalid_object_should_reprompt_with_one_line_per_violation() {

        var guardrail = new BeanValidatingJsonExtractorOutputGuardrail<>(Person.class);

        OutputGuardrailResult result = guardrail.validate(AiMessage.from("{\"name\":\"\",\"age\":-1}"));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.isRetry()).isTrue();
        assertThat(reprompt(result)).isEqualTo("""
                        Fix the following problems and return the whole JSON object again:
                        age: must be greater than or equal to 0
                        name: must not be blank""");
        assertThat(result.failures().get(0).message())
                .isEqualTo("Invalid JSON object: age: must be greater than or equal to 0; name: must not be blank");
    }

    @Test
    void invalid_json_should_still_reprompt_for_json() {

        var guardrail = new BeanValidatingJsonExtractorOutputGuardrail<>(Person.class);

        OutputGuardrailResult result = guardrail.validate(AiMessage.from("not json"));

        assertThat(reprompt(result)).isEqualTo(JsonExtractorOutputGuardrail.DEFAULT_REPROMPT_PROMPT);
    }

    @Test
    void extracted_json_should_be_validated_too() {

        var guardrail = new BeanValidatingJsonExtractorOutputGuardrail<>(Person.class);

        OutputGuardrailResult invalid =
                guardrail.validate(AiMessage.from("Here you go: {\"name\":\"Ann\",\"age\":-5} Bye"));
        OutputGuardrailResult valid = guardrail.validate(AiMessage.from("Here you go: {\"name\":\"Ann\",\"age\":5}"));

        assertThat(reprompt(invalid)).endsWith("age: must be greater than or equal to 0");
        assertThat(valid.result()).isEqualTo(GuardrailResult.Result.SUCCESS_WITH_RESULT);
        assertThat(valid.successfulText()).isEqualTo("{\"name\":\"Ann\",\"age\":5}");
    }

    @Test
    void nested_paths_and_container_elements_should_be_reported() {

        var guardrail = new BeanValidatingJsonExtractorOutputGuardrail<>(Team.class);

        OutputGuardrailResult result = guardrail.validate(AiMessage.from("{\"name\":\"A\",\"members\":[\"x\",\" \"]}"));

        assertThat(reprompt(result)).endsWith("members[1].<list element>: must not be blank");
    }

    @Test
    void constraint_on_a_getter_should_use_the_property_name() {

        var guardrail = new BeanValidatingJsonExtractorOutputGuardrail<>(Range.class);

        OutputGuardrailResult result = guardrail.validate(AiMessage.from("{\"from\":5,\"to\":1}"));

        assertThat(reprompt(result)).endsWith("\nordered: from must not be after to");
    }

    @Test
    void elements_of_a_list_should_be_validated_with_their_index() {

        var guardrail = new BeanValidatingJsonExtractorOutputGuardrail<List<Person>>(
                new TypeReference<List<Person>>() {}.getType());

        OutputGuardrailResult result = guardrail.validate(AiMessage.from(
                "[{\"name\":\"Ann\",\"age\":1},{\"name\":\"\",\"age\":2},{\"name\":\"Bob\",\"age\":-1}]"));

        assertThat(reprompt(result)).isEqualTo("""
                        Fix the following problems and return the whole JSON object again:
                        [1].name: must not be blank
                        [2].age: must be greater than or equal to 0""");
    }

    @Test
    void groups_should_be_used() {

        var validator = Validation.buildDefaultValidatorFactory().getValidator();
        var defaultGroup = new BeanValidatingJsonExtractorOutputGuardrail<>(Code.class, validator);
        var strictGroup =
                new BeanValidatingJsonExtractorOutputGuardrail<>(Code.class, validator, Strict.class, Default.class);

        AiMessage response = AiMessage.from("{\"value\":\"ABCD\"}");

        assertThat(defaultGroup.validate(response).isSuccess()).isTrue();
        assertThat(reprompt(strictGroup.validate(response))).endsWith("value: size must be between 0 and 3");
    }

    @Test
    void json_null_should_not_be_validated() {

        var guardrail = new BeanValidatingJsonExtractorOutputGuardrail<>(Person.class);

        assertThat(guardrail.validate(AiMessage.from("null")).isSuccess()).isTrue();
    }

    @Test
    void null_validator_should_be_rejected() {

        assertThatThrownBy(() -> new BeanValidatingJsonExtractorOutputGuardrail<>(Person.class, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("validator");
    }

    @Test
    void custom_hook_in_plain_guardrail_should_reprompt() {

        var guardrail = new JsonExtractorOutputGuardrail<>(Person.class) {
            @Override
            protected List<String> validateObject(Person person) {
                return person.age() > 150 ? List.of("age: is not realistic") : List.of();
            }
        };

        assertThat(guardrail
                        .validate(AiMessage.from("{\"name\":\"Ann\",\"age\":30}"))
                        .isSuccess())
                .isTrue();
        assertThat(reprompt(guardrail.validate(AiMessage.from("{\"name\":\"Ann\",\"age\":300}"))))
                .endsWith("\nage: is not realistic");
    }
}
