package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.guardrail.config.InputGuardrailsConfig;
import dev.langchain4j.guardrail.config.OutputGuardrailsConfig;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The AI services built from one {@code AiServices} builder share the guardrail service that the first invocation
 * creates, so the guardrails of the builder cannot change after it: a change would silently not apply.
 */
class AiServicesGuardrailSettersAfterInvocationTest {

    interface Assistant {

        String chat(String message);
    }

    public static class InputCheck implements InputGuardrail {

        @Override
        public InputGuardrailResult validate(UserMessage userMessage) {
            return success();
        }
    }

    public static class OutputCheck implements OutputGuardrail {

        @Override
        public OutputGuardrailResult validate(AiMessage responseFromLLM) {
            return success();
        }
    }

    private static Arguments setter(String name, Consumer<AiServices<Assistant>> setter) {
        return Arguments.of(name, setter);
    }

    @SuppressWarnings("unchecked")
    static Stream<Arguments> guardrailSetters() {
        return Stream.of(
                setter(
                        "inputGuardrailsConfig",
                        services -> services.inputGuardrailsConfig(
                                InputGuardrailsConfig.builder().build())),
                setter(
                        "outputGuardrailsConfig",
                        services -> services.outputGuardrailsConfig(
                                OutputGuardrailsConfig.builder().build())),
                setter(
                        "inputGuardrailClasses(List)",
                        services -> services.inputGuardrailClasses(List.of(InputCheck.class))),
                setter("inputGuardrailClasses(..)", services -> services.inputGuardrailClasses(InputCheck.class)),
                setter("inputGuardrails(List)", services -> services.inputGuardrails(List.of(new InputCheck()))),
                setter("inputGuardrails(..)", services -> services.inputGuardrails(new InputCheck())),
                setter(
                        "outputGuardrailClasses(List)",
                        services -> services.outputGuardrailClasses(List.of(OutputCheck.class))),
                setter("outputGuardrailClasses(..)", services -> services.outputGuardrailClasses(OutputCheck.class)),
                setter("outputGuardrails(List)", services -> services.outputGuardrails(List.of(new OutputCheck()))),
                setter("outputGuardrails(..)", services -> services.outputGuardrails(new OutputCheck())));
    }

    private static AiServices<Assistant> builder() {
        return AiServices.builder(Assistant.class).chatModel(MockChatModel.thatResponds("done"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("guardrailSetters")
    void a_guardrail_setter_fails_after_the_first_invocation(String name, Consumer<AiServices<Assistant>> setter) {
        var services = builder();
        services.build().chat("hello");

        assertThatThrownBy(() -> setter.accept(services))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("guardrail service has been built")
                .hasMessageContaining("new builder");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("guardrailSetters")
    void a_guardrail_setter_works_after_build_before_the_first_invocation(
            String name, Consumer<AiServices<Assistant>> setter) {
        var services = builder();
        services.build();

        assertThatCode(() -> setter.accept(services)).doesNotThrowAnyException();
        assertThat(services.build().chat("hello")).isEqualTo("done");
    }
}
