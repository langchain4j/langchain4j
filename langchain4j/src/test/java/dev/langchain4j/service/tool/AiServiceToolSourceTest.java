package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.type;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.test.mock.MockChatModel;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * Without an explicit source, a tool backed by a {@link DefaultToolExecutor} is local, with the original method of the
 * executor, however it is registered, and any other tool is programmatic.
 */
class AiServiceToolSourceTest {

    interface Assistant {

        String chat(@UserMessage String message);
    }

    public static class Weather {

        @Tool
        public String forecast(String city) {
            return "sunny";
        }
    }

    /** What a framework registers for a proxied bean, such as a Spring CGLIB proxy: a subclass of the bean. */
    public static class WeatherProxy extends Weather {

        @Override
        public String forecast(String city) {
            return super.forecast(city);
        }
    }

    private static Method forecast(Class<?> type) throws NoSuchMethodException {
        return type.getMethod("forecast", String.class);
    }

    @Test
    void a_tool_backed_by_a_default_tool_executor_is_local() throws Exception {
        var method = forecast(Weather.class);

        var tool = AiServiceTool.builder()
                .toolSpecification(ToolSpecifications.toolSpecificationFrom(method))
                .toolExecutor(new DefaultToolExecutor(new Weather(), method))
                .build();

        assertThat(tool.toolSource()).isEqualTo(ToolSource.local(method));
    }

    @Test
    void a_proxied_bean_is_local_with_the_class_of_the_application_not_the_proxy() throws Exception {
        var originalMethod = forecast(Weather.class);
        var proxyMethod = forecast(WeatherProxy.class);

        var tool = AiServiceTool.builder()
                .toolSpecification(ToolSpecifications.toolSpecificationFrom(originalMethod))
                .toolExecutor(new DefaultToolExecutor(new WeatherProxy(), originalMethod, proxyMethod))
                .build();

        assertThat(tool.toolSource())
                .asInstanceOf(type(ToolSource.Local.class))
                .returns(Weather.class.getName(), ToolSource.Local::declaringClassName)
                .returns("forecast", ToolSource.Local::methodName);
    }

    @Test
    void an_explicit_source_wins() throws Exception {
        var method = forecast(Weather.class);

        var tool = AiServiceTool.builder()
                .toolSpecification(ToolSpecifications.toolSpecificationFrom(method))
                .toolExecutor(new DefaultToolExecutor(new Weather(), method))
                .toolSource(ToolSource.programmatic())
                .build();

        assertThat(tool.toolSource()).isEqualTo(ToolSource.programmatic());
    }

    @Test
    void a_copy_with_another_executor_gets_the_source_of_that_executor() throws Exception {
        var method = forecast(Weather.class);
        var local = AiServiceTool.builder()
                .toolSpecification(ToolSpecifications.toolSpecificationFrom(method))
                .toolExecutor(new DefaultToolExecutor(new Weather(), method))
                .build();

        var copy = local.toBuilder()
                .toolExecutor((request, memoryId) -> "sunny")
                .build();

        assertThat(local.toolSource()).isEqualTo(ToolSource.local(method));
        assertThat(copy.toolSource()).isEqualTo(ToolSource.programmatic());
    }

    @Test
    void a_copy_keeps_an_explicit_source() throws Exception {
        var method = forecast(Weather.class);
        var tool = AiServiceTool.builder()
                .toolSpecification(ToolSpecifications.toolSpecificationFrom(method))
                .toolExecutor(new DefaultToolExecutor(new Weather(), method))
                .toolSource(ToolSource.mcp("weather-server"))
                .build();

        var copy = tool.toBuilder()
                .toolExecutor((request, memoryId) -> "sunny")
                .build();

        assertThat(copy.toolSource()).isEqualTo(ToolSource.mcp("weather-server"));
        assertThat(copy).isNotEqualTo(tool);
        assertThat(tool.toBuilder().build()).isEqualTo(tool);
    }

    @Test
    void a_tool_with_another_executor_is_programmatic() {
        var tool = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("forecast").build())
                .toolExecutor((request, memoryId) -> "sunny")
                .build();

        assertThat(tool.toolSource()).isEqualTo(ToolSource.programmatic());
    }

    @Test
    void a_proxied_bean_registered_through_a_map_reaches_the_guardrails_as_local() throws Exception {
        var originalMethod = forecast(Weather.class);
        var specification = ToolSpecifications.toolSpecificationFrom(originalMethod);
        var sources = new CopyOnWriteArrayList<ToolSource>();
        ToolInputGuardrail recording = request -> {
            sources.add(request.toolSource());
            return ToolInputGuardrailResult.success();
        };
        var model = MockChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name(specification.name())
                        .arguments("{\"arg0\": \"Paris\"}")
                        .build()),
                AiMessage.from("done"));

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(Map.of(
                        specification,
                        new DefaultToolExecutor(new WeatherProxy(), originalMethod, forecast(WeatherProxy.class))))
                .toolInputGuardrails(recording)
                .build()
                .chat("weather?");

        assertThat(sources)
                .singleElement()
                .asInstanceOf(type(ToolSource.Local.class))
                .returns(Weather.class.getName(), ToolSource.Local::declaringClassName);
    }

    @Test
    void a_lambda_tool_registered_through_a_map_reaches_the_guardrails_as_programmatic() {
        var specification = ToolSpecification.builder().name("forecast").build();
        var sources = new CopyOnWriteArrayList<ToolSource>();
        ToolInputGuardrail recording = request -> {
            sources.add(request.toolSource());
            return ToolInputGuardrailResult.success();
        };
        var model = MockChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("forecast")
                        .arguments("{}")
                        .build()),
                AiMessage.from("done"));

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(Map.of(specification, (request, memoryId) -> "sunny"))
                .toolInputGuardrails(recording)
                .build()
                .chat("weather?");

        assertThat(sources).containsExactly(ToolSource.programmatic());
    }

    /** A kind of source of the application, which LangChain4j does not have. */
    record A2aToolSource(String agentUrl) implements ToolSource {}

    @Test
    void a_source_of_the_application_reaches_the_guardrails_as_it_was_set() {
        var specification = ToolSpecification.builder().name("forecast").build();
        var sources = new CopyOnWriteArrayList<ToolSource>();
        ToolInputGuardrail recording = request -> {
            sources.add(request.toolSource());
            return ToolInputGuardrailResult.success();
        };
        var model = MockChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("forecast")
                        .arguments("{}")
                        .build()),
                AiMessage.from("done"));

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(specification)
                        .toolExecutor((request, memoryId) -> "sunny")
                        .toolSource(new A2aToolSource("https://agents.example.com/weather"))
                        .build()))
                .toolInputGuardrails(recording)
                .build()
                .chat("weather?");

        assertThat(sources).containsExactly(new A2aToolSource("https://agents.example.com/weather"));
    }

    // ---------- equality and toString ----------

    /** A guardrail whose own toString would print what it holds. */
    static final class SecretHoldingGuardrail implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }

        @Override
        public String toString() {
            return "secret";
        }
    }

    static final class OutputCheck implements ToolOutputGuardrail {

        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return success();
        }
    }

    private static AiServiceTool.Builder lambdaTool(ToolExecutor executor) {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("forecast").build())
                .toolExecutor(executor);
    }

    @Test
    void tools_with_the_same_guardrail_instances_are_equal() {
        ToolExecutor executor = (request, memoryId) -> "sunny";
        var input = new SecretHoldingGuardrail();
        var output = new OutputCheck();

        var tool = lambdaTool(executor).toolInputGuardrails(input).toolOutputGuardrails(output).build();

        assertThat(tool)
                .isEqualTo(lambdaTool(executor).toolInputGuardrails(input).toolOutputGuardrails(output).build())
                .hasSameHashCodeAs(lambdaTool(executor).toolInputGuardrails(input).toolOutputGuardrails(output).build())
                .isEqualTo(tool.toBuilder().build());
    }

    @Test
    void tools_with_other_guardrails_are_not_equal() {
        ToolExecutor executor = (request, memoryId) -> "sunny";
        var input = new SecretHoldingGuardrail();
        var output = new OutputCheck();

        var tool = lambdaTool(executor).toolInputGuardrails(input).toolOutputGuardrails(output).build();

        assertThat(tool)
                .isNotEqualTo(lambdaTool(executor).toolOutputGuardrails(output).build())
                .isNotEqualTo(lambdaTool(executor).toolInputGuardrails(input).build())
                .isNotEqualTo(lambdaTool(executor)
                        .toolInputGuardrails(new SecretHoldingGuardrail())
                        .toolOutputGuardrails(output)
                        .build())
                .isNotEqualTo(lambdaTool(executor)
                        .toolInputGuardrails(input)
                        .toolOutputGuardrails(output)
                        .toolSource(ToolSource.mcp("weather-server"))
                        .build());
    }

    @Test
    void to_string_shows_the_class_names_of_the_guardrails_not_their_own_to_string() {
        var tool = lambdaTool((request, memoryId) -> "sunny")
                .toolInputGuardrails(new SecretHoldingGuardrail())
                .toolOutputGuardrails(new OutputCheck())
                .toolSource(ToolSource.mcp("weather-server"))
                .build();

        assertThat(tool.toString())
                .contains("toolInputGuardrails=[" + SecretHoldingGuardrail.class.getName() + "]")
                .contains("toolOutputGuardrails=[" + OutputCheck.class.getName() + "]")
                .contains("toolSource=ToolSource.Mcp{serverKeys=[weather-server]}")
                .doesNotContain("secret");
    }
}
