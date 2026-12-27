package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

/**
 * The AI services built from one {@code AiServices} builder share the tool guardrail service that the first
 * {@code build()} creates, so the tool guardrails of the builder cannot change after it: a change would silently not
 * apply.
 */
class AiServicesToolGuardrailSettersAfterBuildTest {

    interface Assistant {

        String chat(String message);
    }

    public static class InputCheck implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    public static class OutputCheck implements ToolOutputGuardrail {

        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return success();
        }
    }

    public static class UserMessageCheck implements InputGuardrail {

        @Override
        public InputGuardrailResult validate(UserMessage userMessage) {
            return success();
        }
    }

    private static Arguments setter(String name, Consumer<AiServices<Assistant>> setter) {
        return Arguments.of(name, setter);
    }

    @SuppressWarnings("unchecked")
    static Stream<Arguments> toolGuardrailSetters() {
        return Stream.of(
                setter("toolInputGuardrailsConfig", services -> services.toolInputGuardrailsConfig(
                        ToolInputGuardrailsConfig.builder().build())),
                setter("toolOutputGuardrailsConfig", services -> services.toolOutputGuardrailsConfig(
                        ToolOutputGuardrailsConfig.builder().build())),
                setter("toolInputGuardrails(List)", services -> services.toolInputGuardrails(
                        List.of(new InputCheck()))),
                setter("toolInputGuardrails(..)", services -> services.toolInputGuardrails(new InputCheck())),
                setter("toolInputGuardrailClasses(List)", services -> services.toolInputGuardrailClasses(
                        List.of(InputCheck.class))),
                setter("toolInputGuardrailClasses(..)", services -> services.toolInputGuardrailClasses(
                        InputCheck.class)),
                setter("toolOutputGuardrails(List)", services -> services.toolOutputGuardrails(
                        List.of(new OutputCheck()))),
                setter("toolOutputGuardrails(..)", services -> services.toolOutputGuardrails(new OutputCheck())),
                setter("toolOutputGuardrailClasses(List)", services -> services.toolOutputGuardrailClasses(
                        List.of(OutputCheck.class))),
                setter("toolOutputGuardrailClasses(..)", services -> services.toolOutputGuardrailClasses(
                        OutputCheck.class)));
    }

    private static AiServices<Assistant> builder() {
        return AiServices.builder(Assistant.class).chatModel(MockChatModel.thatResponds("done"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toolGuardrailSetters")
    void a_tool_guardrail_setter_fails_after_build(String name, Consumer<AiServices<Assistant>> setter) {
        var services = builder();
        services.build();

        assertThatThrownBy(() -> setter.accept(services))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("after build()")
                .hasMessageContaining("new builder");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toolGuardrailSetters")
    void a_tool_guardrail_setter_works_before_build(String name, Consumer<AiServices<Assistant>> setter) {
        var services = builder();

        assertThatCode(() -> setter.accept(services)).doesNotThrowAnyException();
        assertThat(services.build().chat("hello")).isEqualTo("done");
    }

    @Test
    void the_ai_service_guardrail_setters_keep_working_after_build() {
        var services = builder();
        services.build();

        assertThatCode(() -> services.inputGuardrails(new UserMessageCheck())).doesNotThrowAnyException();
        assertThatCode(() -> services.inputGuardrailClasses(UserMessageCheck.class))
                .doesNotThrowAnyException();
    }
}
