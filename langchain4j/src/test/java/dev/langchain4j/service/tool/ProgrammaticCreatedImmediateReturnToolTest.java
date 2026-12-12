package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

public class ProgrammaticCreatedImmediateReturnToolTest {

    @Test
    void should_execute_dynamic_tool_with_immediate_return() {
        AtomicBoolean toolExecuted = new AtomicBoolean(false);
        AtomicInteger llmCallCount = new AtomicInteger(0);

        // Given
        ToolSpecification tool = ToolSpecification.builder()
                .name("calculate")
                .description("Performs calculation")
                .build();

        ToolExecutor executor = (toolExecutionRequest, memoryId) -> {
            toolExecuted.set(true);
            return "4";
        };

        // Mock model that tracks how many times it's called
        MockChatModel mockModel = MockChatModel.thatResponds(request -> {
            llmCallCount.incrementAndGet();
            return AiMessage.from(ToolExecutionRequest.builder()
                    .id("calc-1")
                    .name("calculate")
                    .arguments("{\"expression\": \"2+2\"}")
                    .build());
        }).thenRepeats();

        // Using the fluent API with immediate return tool
        ToolProvider provider = request -> ToolProviderResult.builder()
                .add(tool, executor, ReturnBehavior.IMMEDIATE)
                .build();

        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(mockModel)
                .toolProvider(provider)
                .build();

        // When
        Result<String> result = assistant.chat("What is 2+2?");

        // Then
        assertThat(toolExecuted.get()).isTrue();
        List<ToolExecution> toolExecutions = result.toolExecutions();
        assertThat(toolExecutions).hasSize(1);
        assertThat(toolExecutions.get(0).result()).isEqualTo("4");
        assertThat(llmCallCount.get()).isEqualTo(1);
        assertThat(result.content()).isNull();
    }

    @Test
    void should_execute_dynamic_tool_without_immediate_return() {

        AtomicBoolean toolExecuted = new AtomicBoolean(false);
        AtomicInteger llmCallCount = new AtomicInteger(0);

        // Given
        ToolSpecification tool = ToolSpecification.builder()
                .name("calculate")
                .description("Performs calculation")
                .build();

        ToolExecutor executor = (toolExecutionRequest, memoryId) -> {
            toolExecuted.set(true);
            return "4";
        };

        // Mock model that tracks calls and returns different responses
        MockChatModel mockModel = MockChatModel.thatResponds(request -> {
            int callNumber = llmCallCount.incrementAndGet();
            if (callNumber == 1) {
                // First call: request tool execution
                return AiMessage.from(ToolExecutionRequest.builder()
                        .id("calc-1")
                        .name("calculate")
                        .arguments("{\"expression\": \"2+2\"}")
                        .build());
            } else {
                // Second call: process tool result and generate final answer
                return AiMessage.from("The calculation result is 4. Therefore, 2+2 equals 4.");
            }
        }).thenRepeats();

        // Using the fluent API without immediate tool return
        ToolProvider provider =
                request -> ToolProviderResult.builder().add(tool, executor).build();

        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(mockModel)
                .toolProvider(provider)
                .build();

        // When
        Result<String> result = assistant.chat("What is 2+2?");

        // Then
        assertThat(toolExecuted.get()).isTrue();
        List<ToolExecution> toolExecutions = result.toolExecutions();
        assertThat(toolExecutions).hasSize(1);
        assertThat(toolExecutions.get(0).result()).isEqualTo("4");
        assertThat(llmCallCount.get()).isEqualTo(2);
        assertThat(result.content()).contains("Therefore");
    }

    /**
     * A dynamic provider that offers {@code lookup}, and adds {@code book}, a tool that returns immediately, once
     * {@code lookup} was called.
     */
    private static ToolProvider providerAddingTheImmediateToolAfterTheFirstRound() {
        ToolSpecification lookup = ToolSpecification.builder().name("lookup").build();
        ToolSpecification book = ToolSpecification.builder().name("book").build();
        return new ToolProvider() {

            @Override
            public ToolProviderResult provideTools(ToolProviderRequest request) {
                ToolProviderResult.Builder tools = ToolProviderResult.builder().add(lookup, returning("found"));
                boolean lookedUp = request.messages().stream().anyMatch(ToolExecutionResultMessage.class::isInstance);
                if (lookedUp) {
                    tools.add(book, returning("booked"), ReturnBehavior.IMMEDIATE);
                }
                return tools.build();
            }

            @Override
            public boolean isDynamic() {
                return true;
            }
        };
    }

    /**
     * An executor whose tool returns {@code value} as an object, as a {@code @Tool} method does, also to an
     * asynchronous AI Service.
     */
    private static ToolExecutor returning(String value) {
        return new ToolExecutor() {

            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                return value;
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                return ToolExecutionResult.builder().result(value).resultText(value).build();
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                return CompletableFuture.completedFuture(executeWithContext(request, context));
            }
        };
    }

    private static MockChatModel lookupThenBook() {
        return MockChatModel.thatCallsTool("lookup", "{}").thenCallsTool("book", "{}");
    }

    @Test
    void should_return_the_value_of_an_immediate_tool_that_a_dynamic_provider_added_after_the_first_round() {
        MockChatModel model = lookupThenBook();
        DirectAssistant assistant = AiServices.builder(DirectAssistant.class)
                .chatModel(model)
                .toolProvider(providerAddingTheImmediateToolAfterTheFirstRound())
                .build();

        assertThat(assistant.chat("Book it")).isEqualTo("booked");

        assertThat(model.requests()).hasSize(2);
    }

    @Test
    void should_return_the_value_of_an_immediate_tool_that_a_dynamic_provider_added_after_the_first_round__async()
            throws Exception {
        MockChatModel model = lookupThenBook();
        DirectAssistant assistant = AiServices.builder(DirectAssistant.class)
                .chatModel(model)
                .toolProvider(providerAddingTheImmediateToolAfterTheFirstRound())
                .build();

        assertThat(assistant.chatAsync("Book it").get(10, TimeUnit.SECONDS)).isEqualTo("booked");

        assertThat(model.requests()).hasSize(2);
    }

    interface DirectAssistant {

        String chat(String userMessage);

        CompletableFuture<String> chatAsync(String userMessage);
    }

    interface Assistant {
        Result<String> chat(String userMessage);
    }
}
