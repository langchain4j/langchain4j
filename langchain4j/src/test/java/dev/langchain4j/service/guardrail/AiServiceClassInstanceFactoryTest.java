package dev.langchain4j.service.guardrail;

import static dev.langchain4j.test.mock.MockChatModel.thatResponds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailException;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailException;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.spi.classloading.ClassInstanceFactory;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AiServiceClassInstanceFactoryTest {

    // no default constructor: only the factory can create these guardrails

    static class BlockingInput implements InputGuardrail {
        private final String name;

        BlockingInput(String name) {
            this.name = name;
        }

        @Override
        public InputGuardrailResult validate(UserMessage userMessage) {
            return fatal("input blocked by " + name);
        }
    }

    static class BlockingOutput implements OutputGuardrail {
        private final String name;

        BlockingOutput(String name) {
            this.name = name;
        }

        @Override
        public OutputGuardrailResult validate(AiMessage responseFromLLM) {
            return fatal("output blocked by " + name);
        }
    }

    static class BlockingToolInput implements ToolInputGuardrail {
        private final String name;

        BlockingToolInput(String name) {
            this.name = name;
        }

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return fatal("tool input blocked by " + name);
        }
    }

    static class BlockingToolOutput implements ToolOutputGuardrail {
        private final String name;

        BlockingToolOutput(String name) {
            this.name = name;
        }

        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return fatal("tool output blocked by " + name);
        }
    }

    public static class DefaultConstructorInput implements InputGuardrail {
        @Override
        public InputGuardrailResult validate(UserMessage userMessage) {
            return fatal("created by the default constructor");
        }
    }

    interface Assistant {
        String chat(String message);
    }

    interface InputGuardedAssistant {
        @InputGuardrails(BlockingInput.class)
        String chat(String message);
    }

    interface OutputGuardedAssistant {
        @OutputGuardrails(BlockingOutput.class)
        String chat(String message);
    }

    interface DefaultConstructorAssistant {
        @InputGuardrails(DefaultConstructorInput.class)
        String chat(String message);
    }

    static class PlainTools {
        @Tool
        String ping() {
            return "pong";
        }
    }

    static class InputGuardedTools {
        @Tool
        @ToolInputGuardrails(BlockingToolInput.class)
        String ping() {
            return "pong";
        }
    }

    static class OutputGuardedTools {
        @Tool
        @ToolOutputGuardrails(BlockingToolOutput.class)
        String ping() {
            return "pong";
        }
    }

    private static ClassInstanceFactory factory(String name) {
        return new ClassInstanceFactory() {
            @Override
            public <T> T getInstanceOfClass(Class<T> clazz) {
                try {
                    return clazz.getDeclaredConstructor(String.class).newInstance(name);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    private static ChatModel answering() {
        return thatResponds(AiMessage.from("ok"));
    }

    private static ChatModel callingTheTool() {
        return thatResponds(AiMessage.from(ToolExecutionRequest.builder()
                .id("1")
                .name("ping")
                .arguments("{}")
                .build()));
    }

    @Test
    void creates_the_input_guardrails_of_the_annotations() {
        var assistant = AiServices.builder(InputGuardedAssistant.class)
                .chatModel(answering())
                .guardrailClassInstanceFactory(factory("A"))
                .build();

        assertThatThrownBy(() -> assistant.chat("hi"))
                .isInstanceOf(InputGuardrailException.class)
                .hasMessageContaining("input blocked by A");
    }

    @Test
    void creates_the_output_guardrails_of_the_annotations() {
        var assistant = AiServices.builder(OutputGuardedAssistant.class)
                .chatModel(answering())
                .guardrailClassInstanceFactory(factory("A"))
                .build();

        assertThatThrownBy(() -> assistant.chat("hi"))
                .isInstanceOf(OutputGuardrailException.class)
                .hasMessageContaining("output blocked by A");
    }

    @Test
    void creates_the_guardrail_classes_of_the_builder_whatever_the_order_of_the_calls() {
        var inputGuarded = AiServices.builder(Assistant.class)
                .chatModel(answering())
                .inputGuardrailClasses(BlockingInput.class)
                .guardrailClassInstanceFactory(factory("A"))
                .build();
        var outputGuarded = AiServices.builder(Assistant.class)
                .chatModel(answering())
                .guardrailClassInstanceFactory(factory("A"))
                .outputGuardrailClasses(BlockingOutput.class)
                .build();

        assertThatThrownBy(() -> inputGuarded.chat("hi")).hasMessageContaining("input blocked by A");
        assertThatThrownBy(() -> outputGuarded.chat("hi")).hasMessageContaining("output blocked by A");
    }

    @Test
    void creates_the_tool_guardrails_of_the_annotations() {
        var inputGuarded = AiServices.builder(Assistant.class)
                .chatModel(callingTheTool())
                .tools(new InputGuardedTools())
                .guardrailClassInstanceFactory(factory("A"))
                .build();
        var outputGuarded = AiServices.builder(Assistant.class)
                .chatModel(callingTheTool())
                .tools(new OutputGuardedTools())
                .guardrailClassInstanceFactory(factory("A"))
                .build();

        assertThatThrownBy(() -> inputGuarded.chat("hi")).hasStackTraceContaining("tool input blocked by A");
        assertThatThrownBy(() -> outputGuarded.chat("hi")).hasStackTraceContaining("tool output blocked by A");
    }

    @Test
    void creates_the_tool_guardrail_classes_of_the_builder() {
        var inputGuarded = AiServices.builder(Assistant.class)
                .chatModel(callingTheTool())
                .tools(new PlainTools())
                .toolInputGuardrailClasses(BlockingToolInput.class)
                .guardrailClassInstanceFactory(factory("A"))
                .build();
        var outputGuarded = AiServices.builder(Assistant.class)
                .chatModel(callingTheTool())
                .tools(new PlainTools())
                .toolOutputGuardrailClasses(BlockingToolOutput.class)
                .guardrailClassInstanceFactory(factory("A"))
                .build();

        assertThatThrownBy(() -> inputGuarded.chat("hi")).hasStackTraceContaining("tool input blocked by A");
        assertThatThrownBy(() -> outputGuarded.chat("hi")).hasStackTraceContaining("tool output blocked by A");
    }

    @Test
    void each_ai_service_uses_its_own_factory() {
        var a = AiServices.builder(InputGuardedAssistant.class)
                .chatModel(answering())
                .guardrailClassInstanceFactory(factory("A"))
                .build();
        var b = AiServices.builder(InputGuardedAssistant.class)
                .chatModel(answering())
                .guardrailClassInstanceFactory(factory("B"))
                .build();

        assertThatThrownBy(() -> a.chat("hi")).hasMessageContaining("input blocked by A");
        assertThatThrownBy(() -> b.chat("hi")).hasMessageContaining("input blocked by B");
    }

    @Test
    void uses_the_default_constructor_when_there_is_no_factory() {
        var notSet = AiServices.builder(DefaultConstructorAssistant.class)
                .chatModel(answering())
                .build();
        var setToNull = AiServices.builder(DefaultConstructorAssistant.class)
                .chatModel(answering())
                .guardrailClassInstanceFactory(null)
                .build();

        assertThatThrownBy(() -> notSet.chat("hi")).hasMessageContaining("created by the default constructor");
        assertThatThrownBy(() -> setToNull.chat("hi")).hasMessageContaining("created by the default constructor");
    }

    @Test
    void reports_the_failure_of_the_factory() {
        var assistant = AiServices.builder(InputGuardedAssistant.class)
                .chatModel(answering())
                .guardrailClassInstanceFactory(new ClassInstanceFactory() {
                    @Override
                    public <T> T getInstanceOfClass(Class<T> clazz) {
                        throw new IllegalStateException("no bean of type " + clazz.getSimpleName());
                    }
                })
                .build();

        assertThatIllegalStateException()
                .isThrownBy(() -> assistant.chat("hi"))
                .withMessage("no bean of type BlockingInput");
    }

    @Test
    void cannot_be_changed_after_build() {
        var builder = AiServices.builder(Assistant.class).chatModel(answering());
        assertThat(builder.build().chat("hi")).isEqualTo("ok");

        assertThatIllegalStateException()
                .isThrownBy(() -> builder.guardrailClassInstanceFactory(factory("A")))
                .withMessageStartingWith(
                        "The guardrail class instance factory of an AiServices builder cannot be changed");
    }

    @Test
    void creates_the_guardrails_of_the_tools_of_a_tool_provider() {
        for (Object tools : new Object[] {new InputGuardedTools(), new OutputGuardedTools()}) {
            var assistant = AiServices.builder(Assistant.class)
                    .chatModel(callingTheTool())
                    .toolProvider(request -> providing(tools))
                    .guardrailClassInstanceFactory(factory("A"))
                    .build();

            assertThatThrownBy(() -> assistant.chat("hi")).hasStackTraceContaining("put blocked by A");
        }
    }

    private static ToolProviderResult providing(Object tools) {
        try {
            var method = tools.getClass().getDeclaredMethod("ping");
            return ToolProviderResult.builder()
                    .add(ToolSpecifications.toolSpecificationFrom(method), new DefaultToolExecutor(tools, method))
                    .build();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void creates_the_tool_guardrail_classes_that_are_set_after_the_factory() {
        var inputGuarded = AiServices.builder(Assistant.class)
                .chatModel(callingTheTool())
                .tools(new PlainTools())
                .guardrailClassInstanceFactory(factory("A"))
                .toolInputGuardrailClasses(BlockingToolInput.class)
                .build();
        var outputGuarded = AiServices.builder(Assistant.class)
                .chatModel(callingTheTool())
                .tools(new PlainTools())
                .guardrailClassInstanceFactory(factory("A"))
                .toolOutputGuardrailClasses(BlockingToolOutput.class)
                .build();

        assertThatThrownBy(() -> inputGuarded.chat("hi")).hasStackTraceContaining("tool input blocked by A");
        assertThatThrownBy(() -> outputGuarded.chat("hi")).hasStackTraceContaining("tool output blocked by A");
    }

    @Test
    void rejects_a_factory_that_returns_null_instead_of_skipping_the_guardrail() {
        ClassInstanceFactory returningNull = new ClassInstanceFactory() {
            @Override
            public <T> T getInstanceOfClass(Class<T> clazz) {
                return null;
            }
        };
        var inputGuarded = AiServices.builder(InputGuardedAssistant.class)
                .chatModel(answering())
                .guardrailClassInstanceFactory(returningNull)
                .build();
        var outputGuarded = AiServices.builder(OutputGuardedAssistant.class)
                .chatModel(answering())
                .guardrailClassInstanceFactory(returningNull)
                .build();
        var toolGuarded = AiServices.builder(Assistant.class)
                .chatModel(callingTheTool())
                .tools(new InputGuardedTools())
                .guardrailClassInstanceFactory(returningNull);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> inputGuarded.chat("hi"))
                .withMessageContaining(BlockingInput.class.getName());
        assertThatIllegalArgumentException()
                .isThrownBy(() -> outputGuarded.chat("hi"))
                .withMessageContaining(BlockingOutput.class.getName());
        assertThatIllegalArgumentException()
                .isThrownBy(toolGuarded::build)
                .withMessageContaining(BlockingToolInput.class.getName());
    }

    @Test
    void reports_the_failure_of_the_factory_for_a_declared_tool_when_the_ai_service_is_built() {
        var builder = AiServices.builder(Assistant.class)
                .chatModel(callingTheTool())
                .tools(new InputGuardedTools())
                .guardrailClassInstanceFactory(new ClassInstanceFactory() {
                    @Override
                    public <T> T getInstanceOfClass(Class<T> clazz) {
                        throw new IllegalStateException("no bean of type " + clazz.getSimpleName());
                    }
                });

        assertThatIllegalStateException().isThrownBy(builder::build).withMessage("no bean of type BlockingToolInput");
    }

    public static class SpiFactory implements ClassInstanceFactory {
        @Override
        public <T> T getInstanceOfClass(Class<T> clazz) {
            return factory("the SPI").getInstanceOfClass(clazz);
        }
    }

    @Test
    void takes_precedence_over_the_factory_found_by_the_service_loader(@TempDir Path classpath) throws Exception {
        var services = Files.createDirectories(classpath.resolve("META-INF/services"));
        Files.writeString(services.resolve(ClassInstanceFactory.class.getName()), SpiFactory.class.getName());
        var thread = Thread.currentThread();
        var original = thread.getContextClassLoader();

        try (var classLoader = new URLClassLoader(new URL[] {classpath.toUri().toURL()}, original)) {
            thread.setContextClassLoader(classLoader);
            var withoutFactory = AiServices.builder(InputGuardedAssistant.class)
                    .chatModel(answering())
                    .build();
            var withFactory = AiServices.builder(InputGuardedAssistant.class)
                    .chatModel(answering())
                    .guardrailClassInstanceFactory(factory("A"))
                    .build();

            assertThatThrownBy(() -> withoutFactory.chat("hi")).hasMessageContaining("input blocked by the SPI");
            assertThatThrownBy(() -> withFactory.chat("hi")).hasMessageContaining("input blocked by A");
        } finally {
            thread.setContextClassLoader(original);
        }
    }
}
