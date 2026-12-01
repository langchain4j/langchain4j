package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/**
 * A {@link TokenStream} that executes its tools concurrently delivers the failure of a call to {@code onError} as the
 * call threw it, also when that is a {@link CompletionException}, as when the tools are executed one after the other.
 * A blocking AI service that executes its tools concurrently throws the cause of such a {@link CompletionException},
 * as it always did.
 */
class ConcurrentToolFailureTest {

    interface StreamingAssistant {

        TokenStream chat(@UserMessage String message);
    }

    interface Assistant {

        String chat(@UserMessage String message);
    }

    private static final ToolSpecification SEARCH =
            ToolSpecification.builder().name("search").build();

    private static Throwable failureOf(boolean concurrently, RuntimeException thrown) {
        var model = MockStreamingChatModel.thatResponds(List.of(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("search")
                        .arguments("{}")
                        .build()),
                AiMessage.from("done")));
        var services = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor((request, memoryId) -> "found")
                        .build()));
        if (concurrently) {
            services.executeToolsConcurrently();
        }
        var failure = new CompletableFuture<Throwable>();

        services.build()
                .chat("hello")
                .onPartialResponse(ignored -> {})
                .onToolExecuted(execution -> {
                    throw thrown;
                })
                .onCompleteResponse(response -> failure.completeExceptionally(new AssertionError("no failure")))
                .onError(failure::complete)
                .start();

        assertThat(failure).succeedsWithin(Duration.ofSeconds(10));
        return failure.join();
    }

    @Test
    void a_completion_exception_thrown_by_a_concurrent_call_reaches_on_error_as_it_was_thrown() {
        var thrown = new CompletionException(new IllegalStateException("the callback failed"));

        assertThat(failureOf(true, thrown)).isSameAs(thrown);
    }

    @Test
    void a_completion_exception_thrown_by_a_sequential_call_reaches_on_error_as_it_was_thrown() {
        var thrown = new CompletionException(new IllegalStateException("the callback failed"));

        assertThat(failureOf(false, thrown)).isSameAs(thrown);
    }

    @Test
    void any_other_exception_thrown_by_a_concurrent_call_reaches_on_error_as_it_was_thrown() {
        var thrown = new IllegalStateException("the callback failed");

        assertThat(failureOf(true, thrown)).isSameAs(thrown);
    }

    @Test
    void a_blocking_ai_service_executing_its_tools_concurrently_throws_the_cause_of_a_completion_exception() {
        var cause = new IllegalStateException("the callback failed");
        var assistant = AiServices.builder(Assistant.class)
                // two calls: a single call runs on the calling thread, also with concurrent execution
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(
                                ToolExecutionRequest.builder()
                                        .id("1")
                                        .name("search")
                                        .arguments("{}")
                                        .build(),
                                ToolExecutionRequest.builder()
                                        .id("2")
                                        .name("search")
                                        .arguments("{}")
                                        .build()),
                        AiMessage.from("done")))
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor((request, memoryId) -> "found")
                        .build()))
                .executeToolsConcurrently()
                .afterToolExecution(execution -> {
                    throw new CompletionException(cause);
                })
                .build();

        assertThat(catchThrowable(() -> assistant.chat("hello"))).isSameAs(cause);
    }
}
