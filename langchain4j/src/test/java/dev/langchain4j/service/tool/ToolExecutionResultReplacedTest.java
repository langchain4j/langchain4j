package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * {@link ToolExecution#isResultReplaced()} in every place an application gets a {@link ToolExecution} while the AI
 * service runs: the {@code afterToolExecution} callback (blocking and {@code CompletableFuture}),
 * {@link TokenStream#onToolExecuted} (tools executed sequentially or concurrently), and the
 * {@link AiServiceStreamingEvent.AfterToolExecutionEvent} of the reactive mode.
 */
class ToolExecutionResultReplacedTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final ToolSpecification SEARCH =
            ToolSpecification.builder().name("search").description("Searches").build();
    /**
     * Gives a lambda the result factories of {@link ToolInputGuardrail}: they are default methods, which a lambda
     * cannot call.
     */
    private static final ToolInputGuardrail INPUT = request -> null;

    /**
     * Gives a lambda the result factories of {@link ToolOutputGuardrail}: they are default methods, which a lambda
     * cannot call.
     */
    private static final ToolOutputGuardrail OUTPUT = request -> null;

    enum Mode {
        BLOCKING,
        COMPLETABLE_FUTURE,
        TOKEN_STREAM,
        TOKEN_STREAM_CONCURRENT,
        REACTIVE
    }

    interface BlockingAssistant {

        String chat(@UserMessage String message);
    }

    interface FutureAssistant {

        CompletableFuture<String> chat(@UserMessage String message);
    }

    interface StreamingAssistant {

        TokenStream chat(@UserMessage String message);
    }

    interface ReactiveAssistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(@UserMessage String message);
    }

    /** A tool that finds something, or fails on its own, in every mode. */
    private static final class SearchTool implements ToolExecutor {

        private final boolean failing;

        SearchTool(boolean failing) {
            this.failing = failing;
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
            if (failing) {
                throw new IllegalStateException("search is down");
            }
            return ToolExecutionResult.builder().resultText("found").build();
        }

        @Override
        public CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest request, InvocationContext context) {
            try {
                return CompletableFuture.completedFuture(executeWithContext(request, context));
            } catch (RuntimeException e) {
                return CompletableFuture.failedFuture(e);
            }
        }
    }

    private static List<AiMessage> responsesCallingSearch() {
        return List.of(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("search")
                        .arguments("{\"q\":\"a\"}")
                        .build()),
                AiMessage.from("done"));
    }

    /** The {@link ToolExecution}s that the application got while the AI service ran the tool once. */
    private static List<ToolExecution> reportedExecutions(Mode mode, AiServiceTool.Builder toolBuilder, boolean failing) {
        var executions = new CopyOnWriteArrayList<ToolExecution>();
        var tool = toolBuilder.toolSpecification(SEARCH).toolExecutor(new SearchTool(failing)).build();
        var answer = new CompletableFuture<String>();

        switch (mode) {
            case BLOCKING -> {
                var services = AiServices.builder(BlockingAssistant.class)
                        .chatModel(MockChatModel.thatResponds(responsesCallingSearch()))
                        .afterToolExecution(executions::add);
                answer.complete(configure(services, tool).build().chat("hello"));
            }
            case COMPLETABLE_FUTURE -> {
                var services = AiServices.builder(FutureAssistant.class)
                        .chatModel(MockChatModel.thatResponds(responsesCallingSearch()))
                        .afterToolExecution(executions::add);
                configure(services, tool).build().chat("hello").whenComplete((text, error) -> {
                    if (error != null) {
                        answer.completeExceptionally(error);
                    } else {
                        answer.complete(text);
                    }
                });
            }
            case TOKEN_STREAM, TOKEN_STREAM_CONCURRENT -> {
                var services = AiServices.builder(StreamingAssistant.class)
                        .streamingChatModel(MockStreamingChatModel.thatResponds(responsesCallingSearch()));
                if (mode == Mode.TOKEN_STREAM_CONCURRENT) {
                    services.executeToolsConcurrently();
                }
                configure(services, tool)
                        .build()
                        .chat("hello")
                        .onPartialResponse(ignored -> {})
                        .onToolExecuted(executions::add)
                        .onCompleteResponse(response ->
                                answer.complete(response.aiMessage().text()))
                        .onError(answer::completeExceptionally)
                        .start();
            }
            case REACTIVE -> {
                var services = AiServices.builder(ReactiveAssistant.class)
                        .streamingChatModel(MockStreamingChatModel.thatResponds(responsesCallingSearch()));
                configure(services, tool).build().chat("hello").subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(AiServiceStreamingEvent event) {
                        if (event instanceof AiServiceStreamingEvent.AfterToolExecutionEvent afterToolExecution) {
                            executions.add(afterToolExecution.toolExecution());
                        }
                    }

                    @Override
                    public void onError(Throwable error) {
                        answer.completeExceptionally(error);
                    }

                    @Override
                    public void onComplete() {
                        answer.complete(null);
                    }
                });
            }
        }

        assertThat(answer.orTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).succeedsWithin(TIMEOUT);
        return executions;
    }

    private static <T> AiServices<T> configure(AiServices<T> services, AiServiceTool tool) {
        return services.tools(List.<AiServiceTool>of(tool))
                .toolExecutionErrorHandler((error, context) -> ToolErrorHandlerResult.text("search failed"));
    }

    /** An output guardrail that validates in both ways, as the non-blocking modes call {@code validateAsync}. */
    private static ToolOutputGuardrail output(
            Function<ToolOutputGuardrailRequest, ToolOutputGuardrailResult> validation) {
        return new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                return validation.apply(request);
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
    }

    /** The input counterpart of {@link #output(Function)}. */
    private static ToolInputGuardrail input(Function<ToolInputGuardrailRequest, ToolInputGuardrailResult> validation) {
        return new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                return validation.apply(request);
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_output_rewrite_is_reported_as_a_replaced_result(Mode mode) {
        var tool = AiServiceTool.builder().toolOutputGuardrails(output(request -> OUTPUT.successWith("clean")));

        assertThat(reportedExecutions(mode, tool, false))
                .singleElement()
                .returns("clean", ToolExecution::result)
                .returns(true, ToolExecution::isResultReplaced);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_non_fatal_output_failure_is_reported_as_a_replaced_result(Mode mode) {
        var tool = AiServiceTool.builder().toolOutputGuardrails(output(request -> OUTPUT.failure("blocked")));

        assertThat(reportedExecutions(mode, tool, false))
                .singleElement()
                .returns(true, ToolExecution::hasFailed)
                .returns(true, ToolExecution::isResultReplaced);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_rewrite_of_the_error_result_of_a_tool_that_failed_on_its_own_is_reported_as_a_replaced_result(Mode mode) {
        var tool = AiServiceTool.builder().toolOutputGuardrails(output(request -> OUTPUT.successWith("[removed]")));

        assertThat(reportedExecutions(mode, tool, true))
                .singleElement()
                .returns("[removed]", ToolExecution::result)
                .returns(true, ToolExecution::isResultReplaced);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_result_no_guardrail_replaced_is_not_reported_as_replaced(Mode mode) {
        var withoutGuardrails = reportedExecutions(mode, AiServiceTool.builder(), false);
        var withAnAcceptingGuardrail = reportedExecutions(
                mode, AiServiceTool.builder().toolOutputGuardrails(output(request -> OUTPUT.success())), false);

        assertThat(List.of(withoutGuardrails, withAnAcceptingGuardrail))
                .flatExtracting(executions -> executions)
                .hasSize(2)
                .allSatisfy(execution -> assertThat(execution)
                        .returns("found", ToolExecution::result)
                        .returns(false, ToolExecution::isResultReplaced));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_call_an_input_guardrail_rejected_is_not_reported_as_replaced(Mode mode) {
        var tool = AiServiceTool.builder().toolInputGuardrails(input(request -> INPUT.failure("not allowed")));

        assertThat(reportedExecutions(mode, tool, false))
                .singleElement()
                .returns(true, ToolExecution::hasFailed)
                .returns(false, ToolExecution::isResultReplaced);
    }

    @Test
    void a_tool_that_failed_on_its_own_without_output_guardrails_is_not_reported_as_replaced() {
        assertThat(reportedExecutions(Mode.BLOCKING, AiServiceTool.builder(), true))
                .singleElement()
                .returns(true, ToolExecution::hasFailed)
                .returns(false, ToolExecution::isResultReplaced);
    }
}
