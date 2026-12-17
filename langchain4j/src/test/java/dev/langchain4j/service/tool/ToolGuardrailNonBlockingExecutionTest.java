package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.guardrail.GuardrailException;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailException;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.internal.Json;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.event.ToolInputGuardrailExecutedEvent;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.observability.api.listener.ToolInputGuardrailExecutedListener;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import dev.langchain4j.data.message.ChatMessage;
import java.util.concurrent.CancellationException;
import java.util.stream.Stream;
import org.assertj.core.groups.Tuple;

/**
 * Tool guardrails behave in the non-blocking AI service modes as in the blocking one ({@link ToolGuardrailExecutionTest}):
 * the {@code CompletableFuture} mode, {@code TokenStream} (with tools executed sequentially or concurrently) and the
 * reactive {@code Flow.Publisher} mode. A fatal failure fails the future or goes to {@code onError}.
 */
class ToolGuardrailNonBlockingExecutionTest {

    private static final String ORIGINAL_ARGUMENTS = "{\"q\":\"a\"}";
    private static final String REWRITTEN_ARGUMENTS = "{\"q\":\"b\"}";
    private static final String QUOTED_VALUE = "it's \"quoted\" \\ {q}";
    private static final String MALFORMED_ARGUMENTS = "{\"q\":";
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
        COMPLETABLE_FUTURE,
        TOKEN_STREAM,
        TOKEN_STREAM_CONCURRENT,
        REACTIVE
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

    /** A tool that records the arguments it ran with. */
    static final class RecordingTool implements ToolExecutor {

        final List<String> receivedArguments = new CopyOnWriteArrayList<>();
        final List<String> threads = new CopyOnWriteArrayList<>();

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
            receivedArguments.add(request.arguments());
            threads.add(Thread.currentThread().getName());
            return ToolExecutionResult.builder()
                    .resultText("found " + request.arguments())
                    .build();
        }

        @Override
        public CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest request, InvocationContext context) {
            return CompletableFuture.completedFuture(executeWithContext(request, context));
        }
    }

    /** Everything a run of the AI service reports. */
    private static final class Run {

        final RecordingTool tool = new RecordingTool();
        final ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        final List<ToolExecution> afterToolExecutions = new CopyOnWriteArrayList<>();
        final List<ToolExecutedEvent> toolEvents = new CopyOnWriteArrayList<>();
        final List<ToolInputGuardrailExecutedEvent> inputGuardrailEvents = new CopyOnWriteArrayList<>();
        final AtomicInteger errorHandlerCalls = new AtomicInteger();
        final CompletableFuture<String> answer = new CompletableFuture<>();
        Supplier<List<ChatRequest>> requests;

        /** The tool result message the LLM got in its second request. */
        ToolExecutionResultMessage toolResultMessageOfSecondRequest() {
            return requests.get().get(1).messages().stream()
                    .filter(ToolExecutionResultMessage.class::isInstance)
                    .map(ToolExecutionResultMessage.class::cast)
                    .findFirst()
                    .orElseThrow();
        }

        /** The tool calls of the AI message the LLM got back in its second request. */
        List<ToolExecutionRequest> toolCallsOfSecondRequest() {
            return toolCalls(requests.get().get(1).messages().stream());
        }

        /** The tool calls of the AI message that chat memory holds. */
        List<ToolExecutionRequest> toolCallsInMemory() {
            return toolCalls(memory.messages().stream());
        }

        private static List<ToolExecutionRequest> toolCalls(
                Stream<ChatMessage> messages) {
            return messages.filter(AiMessage.class::isInstance)
                    .map(AiMessage.class::cast)
                    .filter(AiMessage::hasToolExecutionRequests)
                    .flatMap(message -> message.toolExecutionRequests().stream())
                    .toList();
        }

        /** The answer, or the root cause of the failure of the invocation. */
        Throwable failure() {
            assertThat(answer).failsWithin(TIMEOUT);
            return answer.handle((ignored, error) -> rootCause(error)).join();
        }

        private static Throwable rootCause(Throwable error) {
            var cause = error;
            while ((cause.getCause() != null) && (cause.getCause() != cause)) {
                cause = cause.getCause();
            }
            return cause;
        }
    }

    private static ToolExecutionRequest searchCall(String id) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name("search")
                .arguments(ORIGINAL_ARGUMENTS)
                .build();
    }

    private static List<AiMessage> responsesCallingSearch() {
        return List.of(AiMessage.from(searchCall("1")), AiMessage.from("done"));
    }

    private static List<AiMessage> responsesCallingSearchWith(String arguments) {
        return List.of(
                AiMessage.from(searchCall("1").toBuilder().arguments(arguments).build()), AiMessage.from("done"));
    }

    private static Run run(Mode mode, AiServiceTool.Builder toolBuilder) {
        return run(mode, toolBuilder, responsesCallingSearch(), services -> {});
    }

    private static Run run(
            Mode mode,
            AiServiceTool.Builder toolBuilder,
            List<AiMessage> responses,
            Consumer<AiServices<?>> configuration) {
        var run = new Run();
        var tool = toolBuilder.toolSpecification(SEARCH).toolExecutor(run.tool).build();

        switch (mode) {
            case COMPLETABLE_FUTURE -> {
                var model = MockChatModel.thatResponds(responses);
                run.requests = model::requests;
                var services =
                        configure(AiServices.builder(FutureAssistant.class).chatModel(model), run, tool);
                configuration.accept(services);
                services.build().chat("hello").whenComplete((answer, error) -> complete(run, answer, error));
            }
            case TOKEN_STREAM, TOKEN_STREAM_CONCURRENT -> {
                var model = MockStreamingChatModel.thatResponds(responses);
                run.requests = model::requests;
                var services =
                        configure(AiServices.builder(StreamingAssistant.class).streamingChatModel(model), run, tool);
                if (mode == Mode.TOKEN_STREAM_CONCURRENT) {
                    services.executeToolsConcurrently();
                }
                configuration.accept(services);
                services.build()
                        .chat("hello")
                        .onPartialResponse(ignored -> {})
                        .onCompleteResponse(response ->
                                run.answer.complete(response.aiMessage().text()))
                        .onError(run.answer::completeExceptionally)
                        .start();
            }
            case REACTIVE -> {
                var model = MockStreamingChatModel.thatResponds(responses);
                run.requests = model::requests;
                var services =
                        configure(AiServices.builder(ReactiveAssistant.class).streamingChatModel(model), run, tool);
                configuration.accept(services);
                services.build().chat("hello").subscribe(new AnswerSubscriber(run.answer));
            }
        }

        // wait for the invocation to end, normally or not
        run.answer
                .handle((ignored, ignoredError) -> null)
                .orTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                .join();
        return run;
    }

    private static void complete(Run run, String answer, Throwable error) {
        if (error != null) {
            run.answer.completeExceptionally(error);
        } else {
            run.answer.complete(answer);
        }
    }

    private static <T> AiServices<T> configure(AiServices<T> services, Run run, AiServiceTool tool) {
        return services.chatMemory(run.memory)
                .tools(List.<AiServiceTool>of(tool))
                .afterToolExecution(run.afterToolExecutions::add)
                .toolExecutionErrorHandler((error, context) -> {
                    run.errorHandlerCalls.incrementAndGet();
                    return ToolErrorHandlerResult.text("handled");
                })
                .registerListener((ToolExecutedEventListener) run.toolEvents::add)
                .registerListener((ToolInputGuardrailExecutedListener) run.inputGuardrailEvents::add);
    }

    /** Completes {@code answer} with the final response of a reactive invocation, or with its failure. */
    private static final class AnswerSubscriber implements Flow.Subscriber<AiServiceStreamingEvent> {

        private final CompletableFuture<String> answer;

        AnswerSubscriber(CompletableFuture<String> answer) {
            this.answer = answer;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(AiServiceStreamingEvent event) {
            if (event instanceof AiServiceStreamingEvent.FinalResponseEvent finalResponse) {
                answer.complete(finalResponse.chatResponse().aiMessage().text());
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
    }

    /**
     * An input guardrail that validates asynchronously, as the {@code CompletableFuture} and reactive modes require,
     * and in a blocking way for {@code TokenStream}.
     */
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

    /** The output counterpart of {@link #input(Function)}. */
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

    private static ToolInputGuardrail rewriteInput() {
        return input(request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS));
    }

    // ---------- parity with the blocking mode ----------

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_tool_without_guardrails_runs_as_before(Mode mode) {
        var run = run(mode, AiServiceTool.builder());

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(run.tool.receivedArguments).containsExactly(ORIGINAL_ARGUMENTS);
        assertThat(run.afterToolExecutions)
                .singleElement()
                .returns(ORIGINAL_ARGUMENTS, execution -> execution.request().arguments())
                .returns("found " + ORIGINAL_ARGUMENTS, ToolExecution::result);
        assertThat(run.inputGuardrailEvents).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_input_rewrite_is_what_the_tool_runs_with_and_what_the_events_report_but_memory_keeps_the_original_call(
            Mode mode) {
        var run = run(mode, AiServiceTool.builder().toolInputGuardrails(rewriteInput()));

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(run.tool.receivedArguments).containsExactly(REWRITTEN_ARGUMENTS);
        assertThat(run.afterToolExecutions)
                .singleElement()
                .returns(REWRITTEN_ARGUMENTS, execution -> execution.request().arguments())
                .returns("found " + REWRITTEN_ARGUMENTS, ToolExecution::result);
        assertThat(run.toolEvents)
                .singleElement()
                .returns(REWRITTEN_ARGUMENTS, event -> event.request().arguments());
        // chat memory, and so the next request, keep the tool call as the LLM made it
        assertThat(run.toolCallsInMemory())
                .singleElement()
                .returns(ORIGINAL_ARGUMENTS, ToolExecutionRequest::arguments);
        assertThat(run.toolCallsOfSecondRequest())
                .singleElement()
                .returns(ORIGINAL_ARGUMENTS, ToolExecutionRequest::arguments);
        // so the LLM is told what ran, in the text of the result; the events keep the result of the tool
        assertThat(run.toolResultMessageOfSecondRequest())
                .returns(1, message -> message.contents().size())
                .returns(
                        "<tool_arguments_changed>The arguments of this call were changed before it ran: "
                                + REWRITTEN_ARGUMENTS + "</tool_arguments_changed>\nfound " + REWRITTEN_ARGUMENTS,
                        ToolExecutionResultMessage::text);
        assertThat(run.toolEvents)
                .singleElement()
                .returns("found " + REWRITTEN_ARGUMENTS, ToolExecutedEvent::resultText);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_output_rewrite_is_what_the_llm_sees(Mode mode) {
        var run = run(
                mode,
                AiServiceTool.builder()
                        .toolOutputGuardrails(output(request -> ToolOutputGuardrailResult.successWith("clean"))));

        assertThat(run.toolResultMessageOfSecondRequest().text()).isEqualTo("clean");
        assertThat(run.afterToolExecutions).singleElement().returns("clean", ToolExecution::result);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_non_fatal_input_failure_does_not_run_the_tool_and_reports_the_message_verbatim(Mode mode) {
        ToolInputGuardrail failing = input(request -> INPUT.failure("not allowed"));

        var run = run(mode, AiServiceTool.builder().toolInputGuardrails(failing));

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(run.tool.receivedArguments).isEmpty();
        assertThat(run.toolResultMessageOfSecondRequest())
                .returns("not allowed", ToolExecutionResultMessage::text)
                .returns(true, ToolExecutionResultMessage::isError);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void arguments_an_input_guardrail_cannot_parse_go_to_the_arguments_error_handler(Mode mode) {
        ToolInputGuardrail parsing = input(request -> {
            request.toolArgumentsAsMap();
            return ToolInputGuardrailResult.success();
        });
        var argumentsErrors = new CopyOnWriteArrayList<Throwable>();

        var run = run(
                mode,
                AiServiceTool.builder().toolInputGuardrails(parsing),
                responsesCallingSearchWith(MALFORMED_ARGUMENTS),
                services -> services.toolArgumentsErrorHandler((error, context) -> {
                    argumentsErrors.add(error);
                    return ToolErrorHandlerResult.text("fix the arguments");
                }));

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(run.tool.receivedArguments).isEmpty();
        assertThat(argumentsErrors).hasSize(1);
        assertThat(run.errorHandlerCalls).hasValue(0);
        assertThat(run.toolResultMessageOfSecondRequest())
                .returns("fix the arguments", ToolExecutionResultMessage::text)
                .returns(true, ToolExecutionResultMessage::isError);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void malformed_arguments_that_no_input_guardrail_parses_reach_the_tool_as_before(Mode mode) {
        ToolOutputGuardrail passing = output(request -> ToolOutputGuardrailResult.success());

        var run = run(
                mode,
                AiServiceTool.builder().toolOutputGuardrails(passing),
                responsesCallingSearchWith(MALFORMED_ARGUMENTS),
                services -> {});

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(run.tool.receivedArguments).containsExactly(MALFORMED_ARGUMENTS);
        assertThat(run.toolResultMessageOfSecondRequest().text()).isEqualTo("found " + MALFORMED_ARGUMENTS);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_result_made_before_the_tool_runs_skips_the_output_guardrails(Mode mode) {
        ToolInputGuardrail parsing = input(request -> {
            request.toolArgumentsAsMap();
            return ToolInputGuardrailResult.success();
        });
        var outputCalls = new AtomicInteger();
        ToolOutputGuardrail counting = output(request -> {
            outputCalls.incrementAndGet();
            return ToolOutputGuardrailResult.success();
        });

        var run = run(
                mode,
                AiServiceTool.builder().toolInputGuardrails(parsing).toolOutputGuardrails(counting),
                responsesCallingSearchWith(MALFORMED_ARGUMENTS),
                services -> services.toolArgumentsErrorHandler(
                        (error, context) -> ToolErrorHandlerResult.text("fix the arguments")));

        assertThat(run.answer).isCompletedWithValue("done");
        // the arguments error handler made the result before the tool ran: the output guardrails would parse the
        // same broken arguments
        assertThat(outputCalls).hasValue(0);
        assertThat(run.toolResultMessageOfSecondRequest().text()).isEqualTo("fix the arguments");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_result_for_a_tool_name_the_llm_made_up_skips_the_output_guardrails(Mode mode) {
        var outputCalls = new AtomicInteger();
        ToolOutputGuardrail counting = output(request -> {
            outputCalls.incrementAndGet();
            return ToolOutputGuardrailResult.success();
        });
        var unknownCall = ToolExecutionRequest.builder()
                .id("1")
                .name("unknown")
                .arguments("{}")
                .build();

        var run = run(
                mode,
                AiServiceTool.builder(),
                List.of(AiMessage.from(unknownCall), AiMessage.from("done")),
                services -> services.hallucinatedToolNameStrategy(
                                request -> ToolExecutionResultMessage.from(request, "no such tool"))
                        .toolOutputGuardrails(counting));

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(outputCalls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void arguments_an_input_guardrail_cannot_parse_fail_the_invocation_as_the_arguments_error_handler_decides(
            Mode mode) {
        ToolInputGuardrail parsing = input(request -> {
            request.toolArgumentsAsMap();
            return ToolInputGuardrailResult.success();
        });

        var run = run(
                mode,
                AiServiceTool.builder().toolInputGuardrails(parsing),
                responsesCallingSearchWith(MALFORMED_ARGUMENTS),
                services -> services.toolArgumentsErrorHandler((error, context) -> {
                    throw new ArgumentsErrorHandled(error);
                }));

        assertThat(run.answer).failsWithin(TIMEOUT);
        assertThat(causes(run.answer.handle((ignored, error) -> error).join()))
                .hasAtLeastOneElementOfType(ArgumentsErrorHandled.class);
        assertThat(run.tool.receivedArguments).isEmpty();
        assertThat(run.errorHandlerCalls).hasValue(0);
        assertThat(run.requests.get()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_map_rewrite_reaches_the_tool_with_its_special_characters_intact(Mode mode) {
        ToolInputGuardrail rewrite =
                input(request -> ToolInputGuardrailResult.successWithArguments(Map.of("q", QUOTED_VALUE)));

        var run = run(mode, AiServiceTool.builder().toolInputGuardrails(rewrite));

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(run.tool.receivedArguments)
                .singleElement()
                .extracting(arguments -> Json.fromJson(arguments, Map.class))
                .isEqualTo(Map.of("q", QUOTED_VALUE));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_null_map_rewrite_ends_the_invocation_before_the_tool(Mode mode) {
        ToolInputGuardrail redactsToNull = input(request -> ToolInputGuardrailResult.successWithArguments(null));

        var run = run(
                mode,
                AiServiceTool.builder().toolInputGuardrails(redactsToNull),
                responsesCallingSearch(),
                services -> {});

        assertThat(run.failure()).isInstanceOf(IllegalArgumentException.class);
        assertThat(causes(run.answer.handle((ignored, error) -> error).join()))
                .hasAtLeastOneElementOfType(ToolInputGuardrailException.class);
        assertThat(run.tool.receivedArguments).isEmpty();
        assertThat(run.requests.get()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_fatal_input_failure_ends_the_invocation_past_the_tool_execution_error_handler(Mode mode) {
        ToolInputGuardrail fatal = input(request -> INPUT.fatal("stop"));

        var run =
                run(mode, AiServiceTool.builder().toolInputGuardrails(fatal), responsesCallingSearch(), services -> {});

        assertThat(run.failure()).isInstanceOf(ToolInputGuardrailException.class);
        assertThat(run.tool.receivedArguments).isEmpty();
        assertThat(run.errorHandlerCalls).hasValue(0);
        assertThat(run.requests.get()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_fatal_output_failure_after_an_input_rewrite_ends_the_invocation_and_reports_the_rewritten_request(
            Mode mode) {
        ToolOutputGuardrail fatal = output(request -> OUTPUT.fatal("stop"));

        var run = run(
                mode,
                AiServiceTool.builder().toolInputGuardrails(rewriteInput()).toolOutputGuardrails(fatal),
                responsesCallingSearch(),
                services -> {});

        assertThat(run.failure()).isInstanceOf(ToolOutputGuardrailException.class);
        assertThat(run.tool.receivedArguments).containsExactly(REWRITTEN_ARGUMENTS);
        assertThat(run.errorHandlerCalls).hasValue(0);
        assertThat(run.toolEvents)
                .singleElement()
                .returns(REWRITTEN_ARGUMENTS, event -> event.request().arguments())
                .returns(true, ToolExecutedEvent::isError);
        if (mode == Mode.TOKEN_STREAM || mode == Mode.TOKEN_STREAM_CONCURRENT) {
            // a TokenStream runs the tools like the blocking mode, which does not call afterToolExecution for a call
            // that ends the invocation (as for a tool that throws, also without guardrails)
            assertThat(run.afterToolExecutions).isEmpty();
        } else {
            assertThat(run.afterToolExecutions)
                    .singleElement()
                    .returns(REWRITTEN_ARGUMENTS, execution -> execution.request().arguments())
                    .returns(true, ToolExecution::hasFailed);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"COMPLETABLE_FUTURE", "REACTIVE"})
    void guardrails_that_validate_on_another_thread_are_applied(Mode mode) {
        var validateCalls = new AtomicInteger();
        var asyncRewrite = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                validateCalls.incrementAndGet();
                return ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return CompletableFuture.supplyAsync(
                        () -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS),
                        CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS));
            }
        };

        var run = run(mode, AiServiceTool.builder().toolInputGuardrails(asyncRewrite));

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(run.tool.receivedArguments).containsExactly(REWRITTEN_ARGUMENTS);
        assertThat(validateCalls).hasValue(0);
    }

    /** Counts the calls of {@code validate} and {@code validateAsync} of an input and an output guardrail. */
    private static final class CountingGuardrails {

        final AtomicInteger inputValidateCalls = new AtomicInteger();
        final AtomicInteger inputValidateAsyncCalls = new AtomicInteger();
        final AtomicInteger outputValidateCalls = new AtomicInteger();
        final AtomicInteger outputValidateAsyncCalls = new AtomicInteger();

        final ToolInputGuardrail input = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                inputValidateCalls.incrementAndGet();
                return success();
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                inputValidateAsyncCalls.incrementAndGet();
                return CompletableFuture.completedFuture(success());
            }
        };

        final ToolOutputGuardrail output = new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                outputValidateCalls.incrementAndGet();
                return success();
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                outputValidateAsyncCalls.incrementAndGet();
                return CompletableFuture.completedFuture(success());
            }
        };
    }

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"COMPLETABLE_FUTURE", "REACTIVE"})
    void the_non_blocking_modes_call_validate_async(Mode mode) {
        var guardrails = new CountingGuardrails();

        var run = run(
                mode, AiServiceTool.builder().toolInputGuardrails(guardrails.input).toolOutputGuardrails(guardrails.output));

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(guardrails.inputValidateAsyncCalls).hasValue(1);
        assertThat(guardrails.outputValidateAsyncCalls).hasValue(1);
        assertThat(guardrails.inputValidateCalls).hasValue(0);
        assertThat(guardrails.outputValidateCalls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"TOKEN_STREAM", "TOKEN_STREAM_CONCURRENT"})
    void a_token_stream_calls_the_blocking_validate(Mode mode) {
        var guardrails = new CountingGuardrails();

        var run = run(
                mode, AiServiceTool.builder().toolInputGuardrails(guardrails.input).toolOutputGuardrails(guardrails.output));

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(guardrails.inputValidateCalls).hasValue(1);
        assertThat(guardrails.outputValidateCalls).hasValue(1);
        assertThat(guardrails.inputValidateAsyncCalls).hasValue(0);
        assertThat(guardrails.outputValidateAsyncCalls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_input_guardrail_that_implements_only_validate_runs_in_a_token_stream_and_fails_the_non_blocking_modes(
            Mode mode) {
        // a lambda implements only validate: validateAsync keeps its default, which reports that it is not supported
        ToolInputGuardrail blockingOnly = request -> ToolInputGuardrailResult.successWith(REWRITTEN_ARGUMENTS);

        var run = run(mode, AiServiceTool.builder().toolInputGuardrails(blockingOnly));

        if (mode == Mode.TOKEN_STREAM || mode == Mode.TOKEN_STREAM_CONCURRENT) {
            assertThat(run.answer).isCompletedWithValue("done");
            assertThat(run.tool.receivedArguments).containsExactly(REWRITTEN_ARGUMENTS);
        } else {
            assertThat(run.failure()).isInstanceOf(AsyncNotSupportedException.class);
            assertThat(causes(run)).hasAtLeastOneElementOfType(ToolInputGuardrailException.class);
            assertThat(run.tool.receivedArguments).isEmpty();
            assertThat(run.errorHandlerCalls).hasValue(0);
            assertThat(run.requests.get()).hasSize(1);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_output_guardrail_that_implements_only_validate_runs_in_a_token_stream_and_fails_the_non_blocking_modes(
            Mode mode) {
        ToolOutputGuardrail blockingOnly = request -> ToolOutputGuardrailResult.successWith("clean");

        var run = run(mode, AiServiceTool.builder().toolOutputGuardrails(blockingOnly));

        // found out by calling the guardrail, so the tool has run
        assertThat(run.tool.receivedArguments).containsExactly(ORIGINAL_ARGUMENTS);
        if (mode == Mode.TOKEN_STREAM || mode == Mode.TOKEN_STREAM_CONCURRENT) {
            assertThat(run.answer).isCompletedWithValue("done");
            assertThat(run.toolResultMessageOfSecondRequest().text()).isEqualTo("clean");
        } else {
            assertThat(run.failure()).isInstanceOf(AsyncNotSupportedException.class);
            assertThat(causes(run)).hasAtLeastOneElementOfType(ToolOutputGuardrailException.class);
            assertThat(run.errorHandlerCalls).hasValue(0);
            assertThat(run.requests.get()).hasSize(1);
        }
    }

    /** The failure of the invocation and its causes, outermost first. */
    private static List<Throwable> causes(Run run) {
        var causes = new ArrayList<Throwable>();
        var cause = run.answer.handle((ignored, error) -> error).join();
        while ((cause != null) && !causes.contains(cause)) {
            causes.add(cause);
            cause = cause.getCause();
        }
        return causes;
    }

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"COMPLETABLE_FUTURE", "REACTIVE"})
    void the_tool_runs_on_the_tool_executor_when_an_input_guardrail_completes_on_another_thread(Mode mode) {
        var toolExecutor = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "tool-executor"));
        var asyncSuccess = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                return success();
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return CompletableFuture.supplyAsync(
                        () -> validate(request), CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS));
            }
        };

        try {
            var run = run(
                    mode,
                    AiServiceTool.builder().toolInputGuardrails(asyncSuccess),
                    responsesCallingSearch(),
                    services -> services.executeToolsConcurrently(toolExecutor));

            assertThat(run.answer).isCompletedWithValue("done");
            assertThat(run.tool.threads).containsExactly("tool-executor");
        } finally {
            toolExecutor.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void guardrails_get_the_parameters_of_the_invocation_and_their_events_reach_its_listeners(Mode mode) {
        var params = new CopyOnWriteArrayList<GuardrailRequestParams>();
        ToolInputGuardrail recording = input(request -> {
            params.add(request.requestParams());
            return ToolInputGuardrailResult.success();
        });

        var run = run(mode, AiServiceTool.builder().toolInputGuardrails(recording));

        assertThat(params).singleElement().returns("hello", GuardrailRequestParams::userMessageTemplate);
        assertThat(run.inputGuardrailEvents)
                .singleElement()
                .returns(
                        params.get(0).invocationContext().invocationId(),
                        event -> event.invocationContext().invocationId());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void guardrails_are_not_applied_to_a_hallucinated_tool_name(Mode mode) {
        var inputCalls = new AtomicInteger();
        ToolInputGuardrail counting = input(request -> {
            inputCalls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        });
        var unknownCall = ToolExecutionRequest.builder()
                .id("1")
                .name("unknown")
                .arguments("{}")
                .build();

        var run = run(
                mode,
                AiServiceTool.builder(),
                List.of(AiMessage.from(unknownCall), AiMessage.from("done")),
                services -> services.hallucinatedToolNameStrategy(
                                request -> ToolExecutionResultMessage.from(request, "no such tool"))
                        .toolInputGuardrails(counting));

        assertThat(run.answer).isCompletedWithValue("done");
        assertThat(inputCalls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void guardrails_apply_to_every_call_of_a_round(Mode mode) {
        var run = run(
                mode,
                AiServiceTool.builder().toolInputGuardrails(rewriteInput()),
                List.of(AiMessage.from(searchCall("1"), searchCall("2")), AiMessage.from("done")),
                services -> {});

        assertThat(run.tool.receivedArguments).containsExactly(REWRITTEN_ARGUMENTS, REWRITTEN_ARGUMENTS);
        assertThat(run.toolCallsInMemory())
                .extracting(ToolExecutionRequest::id, ToolExecutionRequest::arguments)
                .containsExactly(
                        Tuple.tuple("1", ORIGINAL_ARGUMENTS),
                        Tuple.tuple("2", ORIGINAL_ARGUMENTS));
    }

    // ---------- cancellation ----------

    /** An input guardrail whose validation stays in flight until it is canceled. */
    private static final class PendingInputGuardrail implements ToolInputGuardrail {

        final List<CompletableFuture<ToolInputGuardrailResult>> pending = new CopyOnWriteArrayList<>();
        final CountDownLatch entered = new CountDownLatch(1);

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            throw new UnsupportedOperationException("validated asynchronously only");
        }

        @Override
        public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
            var future = new CompletableFuture<ToolInputGuardrailResult>();
            pending.add(future);
            entered.countDown();
            return future;
        }
    }

    @Test
    void canceling_a_completable_future_invocation_cancels_the_guardrails_in_flight_and_runs_no_tool()
            throws InterruptedException {
        var guardrail = new PendingInputGuardrail();
        var tool = new RecordingTool();
        var model = MockChatModel.thatResponds(AiMessage.from(searchCall("1")), AiMessage.from("done"));
        var assistant = AiServices.builder(FutureAssistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .toolInputGuardrails(guardrail)
                        .build()))
                .build();

        var answer = assistant.chat("hello");
        assertThat(guardrail.entered.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                .isTrue();
        answer.cancel(true);

        assertThat(answer).isCancelled();
        assertThat(guardrail.pending)
                .singleElement()
                .satisfies(future -> assertThat(future)
                        .failsWithin(TIMEOUT)
                        .withThrowableThat()
                        .isInstanceOf(CancellationException.class));
        assertThat(tool.receivedArguments).isEmpty();
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void canceling_a_reactive_invocation_cancels_the_guardrails_in_flight_and_runs_no_tool()
            throws InterruptedException {
        var guardrail = new PendingInputGuardrail();
        var tool = new RecordingTool();
        var model = MockStreamingChatModel.thatResponds(AiMessage.from(searchCall("1")), AiMessage.from("done"));
        var assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(SEARCH)
                        .toolExecutor(tool)
                        .toolInputGuardrails(guardrail)
                        .build()))
                .build();
        var subscription = new CompletableFuture<Flow.Subscription>();
        var terminated = new CountDownLatch(1);

        assistant.chat("hello").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.complete(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {}

            @Override
            public void onError(Throwable error) {
                terminated.countDown();
            }

            @Override
            public void onComplete() {
                terminated.countDown();
            }
        });
        assertThat(guardrail.entered.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                .isTrue();
        subscription.join().cancel();

        assertThat(guardrail.pending)
                .singleElement()
                .satisfies(future -> assertThat(future)
                        .failsWithin(TIMEOUT)
                        .withThrowableThat()
                        .isInstanceOf(CancellationException.class));
        assertThat(tool.receivedArguments).isEmpty();
        assertThat(model.requests()).hasSize(1);
    }

    /** A compensable tool. */
    public static class Ledger {

        final List<String> log = new CopyOnWriteArrayList<>();
        final List<String> compensatedResults = new CopyOnWriteArrayList<>();

        @Tool
        String credit(String name) {
            log.add("credit");
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(ToolExecution execution) {
            log.add("uncredit");
            compensatedResults.add(execution.result());
        }
    }

    /** An output guardrail whose validation stays in flight until it is canceled. */
    private static final class PendingOutputGuardrail implements ToolOutputGuardrail {

        final List<CompletableFuture<ToolOutputGuardrailResult>> pending = new CopyOnWriteArrayList<>();
        final CountDownLatch entered = new CountDownLatch(1);

        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            throw new UnsupportedOperationException("validated asynchronously only");
        }

        @Override
        public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
            var future = new CompletableFuture<ToolOutputGuardrailResult>();
            pending.add(future);
            entered.countDown();
            return future;
        }
    }

    @Test
    void canceling_a_reactive_invocation_cancels_an_output_validation_in_flight_and_rolls_back_the_tool()
            throws InterruptedException {
        var guardrail = new PendingOutputGuardrail();
        var ledger = new Ledger();
        var compensated = new CompletableFuture<ToolCompensatedEvent>();
        var credit = ToolExecutionRequest.builder()
                .id("1")
                .name("credit")
                .arguments("{\"arg0\": \"Mario\"}")
                .build();
        var model = MockStreamingChatModel.thatResponds(AiMessage.from(credit), AiMessage.from("done"));
        var assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(model)
                .tools(ledger)
                .compensateOnToolErrors(true)
                .toolOutputGuardrails(guardrail)
                .registerListener((ToolCompensatedEventListener) compensated::complete)
                .build();
        var subscription = new CompletableFuture<Flow.Subscription>();

        assistant.chat("hello").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.complete(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {}

            @Override
            public void onError(Throwable error) {}

            @Override
            public void onComplete() {}
        });
        assertThat(guardrail.entered.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                .isTrue();
        subscription.join().cancel();

        assertThat(guardrail.pending)
                .singleElement()
                .satisfies(future -> assertThat(future)
                        .failsWithin(TIMEOUT)
                        .withThrowableThat()
                        .isInstanceOf(CancellationException.class));
        assertThat(compensated)
                .succeedsWithin(TIMEOUT)
                .returns("credit", event -> event.request().name())
                .returns(CompensationReason.INVOCATION_CANCELLED, ToolCompensatedEvent::reason);
        assertThat(ledger.log).containsExactly("credit", "uncredit");
        assertThat(ledger.compensatedResults).containsExactly("credited");
        assertThat(model.requests()).hasSize(1);
    }

    private static List<Throwable> causes(Throwable error) {
        var causes = new ArrayList<Throwable>();
        for (Throwable cause = error; cause != null && !causes.contains(cause); cause = cause.getCause()) {
            causes.add(cause);
        }
        return causes;
    }

    /** Thrown by an arguments error handler, so a test can tell that the handler decided the failure. */
    static final class ArgumentsErrorHandled extends RuntimeException {

        ArgumentsErrorHandled(Throwable cause) {
            super(cause);
        }
    }
}
