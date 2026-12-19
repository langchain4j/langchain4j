package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.ResponseTruncatedException;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopAnnouncementTest {

    @Parameter
    ToolLoopExecutionProfile profile;

    private final ToolLoopRunner runner = ToolLoopRunner.instance();
    private final ScriptedModel model = new ScriptedModel(ANSWER);
    private final CompletableFuture<ChatResponse> response = new CompletableFuture<>();
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final ToolLoopConfig.Builder config = ToolLoopConfig.builder().toolExecutor(Runnable::run);
    private ToolLoopModelRequest streaming;

    private ToolLoopRequest.Builder streamingRequestBuilder() {
        return model.requestBuilder(config.build(), profile)
                .modelInvoker(input -> {
                    if (streaming == null) {
                        streaming = input;
                        return response;
                    }
                    return model.invoke(input);
                })
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolExecuted(ToolExecution execution) {
                        events.add(execution.request().id());
                    }

                    @Override
                    public void onIntermediateResponse(ChatResponse value) {
                        events.add("response");
                    }
                });
    }

    private enum LateAnnouncementOutcome {
        START,
        THROW,
        NULL_VERDICT
    }

    private static final class BlockingAnnouncementGatekeeper implements ToolRoundGatekeeper {
        private final LateAnnouncementOutcome outcome;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CompletableFuture<Boolean> released = new CompletableFuture<>();

        private BlockingAnnouncementGatekeeper(LateAnnouncementOutcome outcome) {
            this.outcome = outcome;
        }

        @Override
        public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall call) {
            entered.countDown();
            try {
                released.complete(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                released.completeExceptionally(interrupted);
            }
            return switch (outcome) {
                case START -> AnnouncedToolCallVerdict.start();
                case THROW -> throw new IllegalStateException("Late announcement failure");
                case NULL_VERDICT -> null;
            };
        }
    }

    private CompletableFuture<Void> announceWeatherOnAnotherThread() {
        return CompletableFuture.runAsync(
                () -> streaming.announce(0, toolCall("early", "weather")), task -> new Thread(task).start());
    }

    @ParameterizedTest
    @EnumSource(LateAnnouncementOutcome.class)
    void cancellation_returns_while_the_announcement_gatekeeper_is_blocked(LateAnnouncementOutcome outcome)
            throws InterruptedException {
        var gatekeeper = new BlockingAnnouncementGatekeeper(outcome);
        // Compensation makes cleanup read the round's started tools on the canceling thread.
        config.compensateOnToolErrors(true).gatekeepers(List.of(gatekeeper));
        var request = streamingRequestBuilder().build();
        var result = runner.run(request);
        var announcement = announceWeatherOnAnotherThread();
        try {
            assertThat(gatekeeper.entered.await(5, TimeUnit.SECONDS)).isTrue();
            var canceled = CompletableFuture.supplyAsync(
                    () -> request.cancellation().cancel(false), task -> new Thread(task).start());

            assertThat(canceled).succeedsWithin(5, TimeUnit.SECONDS).isEqualTo(true);
            assertThat(result).isCancelled();
            assertThat(announcement).isNotDone();
        } finally {
            gatekeeper.release.countDown();
        }

        assertThat(announcement).succeedsWithin(5, TimeUnit.SECONDS);
        assertThat(gatekeeper.released).isCompletedWithValue(true);
        assertThat(events).isEmpty();
        assertThat(model.requests).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(LateAnnouncementOutcome.class)
    void the_complete_response_starts_a_call_once_while_its_announcement_gatekeeper_is_blocked(
            LateAnnouncementOutcome outcome) throws InterruptedException {
        var gatekeeper = new BlockingAnnouncementGatekeeper(outcome);
        config.gatekeepers(List.of(gatekeeper));
        var result = runner.run(streamingRequestBuilder().build());
        var announcement = announceWeatherOnAnotherThread();
        try {
            assertThat(gatekeeper.entered.await(5, TimeUnit.SECONDS)).isTrue();
            var delivery = CompletableFuture.runAsync(
                    () -> response.complete(responseWithToolCalls(toolCall("final", "weather"))),
                    task -> new Thread(task).start());

            assertThat(delivery).succeedsWithin(5, TimeUnit.SECONDS);
            assertThat(result).succeedsWithin(5, TimeUnit.SECONDS);
            assertThat(announcement).isNotDone();
            assertThat(events).containsExactly("response", "final");
        } finally {
            gatekeeper.release.countDown();
        }

        assertThat(announcement).succeedsWithin(5, TimeUnit.SECONDS);
        assertThat(gatekeeper.released).isCompletedWithValue(true);
        assertThat(events).containsExactly("response", "final");
        assertThat(result.join().toolExecutions())
                .singleElement()
                .returns("final", execution -> execution.request().id());
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void starts_each_position_once_and_reports_the_final_calls_in_order() {
        var result = runner.run(streamingRequestBuilder().build());
        streaming.announce(1, toolCall("early", "weather"));
        streaming.announce(1, toolCall("duplicate", "weather"));
        assertThat(events).isEmpty();

        response.complete(responseWithToolCalls(toolCall("a", "weather"), toolCall("b", "weather")));

        assertThat(result.join().toolExecutions())
                .extracting(execution -> execution.request().id())
                .containsExactly("a", "b");
        assertThat(events).containsExactly("early", "response", "a");
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void truncation_rolls_back_only_the_released_call_and_never_executes_the_duplicate_or_last_call() {
        var memory = ScriptedModel.createMemoryWithUserMessage();
        var weather = ScriptedModel.WEATHER.toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution ->
                        events.add("undo %s".formatted(execution.request().id()))))
                .build();
        config.compensateOnToolErrors(true);
        var result = runner.run(streamingRequestBuilder()
                .staticToolResolver(() -> List.of(weather))
                .chatMemory(memory)
                .build());
        var first = toolCall("first", "weather");
        var last = toolCall("last", "weather");
        streaming.announce(0, first);
        streaming.announce(0, first);
        assertThat(events).isEmpty();
        streaming.announce(1, last);
        streaming.announce(1, last);
        assertThat(events).containsExactly("first");
        var truncated = ChatResponse.builder()
                .aiMessage(AiMessage.from(first, last))
                .finishReason(FinishReason.LENGTH)
                .build();

        response.complete(truncated);

        assertThatThrownBy(result::join)
                .cause()
                .isInstanceOfSatisfying(
                        ResponseTruncatedException.class,
                        error -> assertThat(error.chatResponse()).isSameAs(truncated));
        assertThat(events).containsExactly("first", "undo first");
        assertThat(memory.messages()).hasSize(1);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void fully_announced_positions_can_start_above_zero_and_arrive_out_of_order() {
        var result = runner.run(streamingRequestBuilder()
                .staticToolResolver(() -> List.of(scriptedTool("weather", (call, id) -> call.id())))
                .build());
        streaming.announce(5, toolCall("second", "weather"));
        streaming.announce(3, toolCall("first", "weather"));
        response.complete(responseWithToolCalls(toolCall("a", "weather"), toolCall("b", "weather")));

        assertThat(result.join().toolExecutions())
                .extracting(ToolExecution::result)
                .containsExactly("first", "second");
        assertThat(events).containsExactly("second", "first", "response");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_default_or_explicit_wait_holds_a_call_even_when_another_gatekeeper_allows_it(boolean explicit) {
        var checked = new ArrayList<AnnouncedToolCall>();
        var allow = new ToolRoundGatekeeper() {
            @Override
            public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall input) {
                checked.add(input);
                return AnnouncedToolCallVerdict.start();
            }
        };
        var wait = new ToolRoundGatekeeper() {
            @Override
            public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall input) {
                return AnnouncedToolCallVerdict.waitForResponse();
            }
        };
        config.gatekeepers(List.of(allow, explicit ? wait : new ToolRoundGatekeeper() {}));
        var result = runner.run(streamingRequestBuilder().build());
        var call = toolCall("1", "weather");
        streaming.announce(0, call);
        assertThat(events).isEmpty();
        assertThat(checked)
                .singleElement()
                .returns(call, AnnouncedToolCall::request)
                .returns(0, AnnouncedToolCall::position)
                .returns(1, AnnouncedToolCall::round)
                .returns(model.invocation, AnnouncedToolCall::invocationContext);

        response.complete(responseWithToolCalls(call));
        assertThat(result.join().toolExecutions()).hasSize(1);
        assertThat(events).containsExactly("response", "1");
    }

    @Test
    void one_gatekeeper_can_hold_a_position_without_delaying_the_other_calls() {
        config.gatekeepers(List.of(new ToolRoundGatekeeper() {
            @Override
            public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall input) {
                return (input.position() == 0)
                        ? AnnouncedToolCallVerdict.waitForResponse()
                        : AnnouncedToolCallVerdict.start();
            }
        }));
        var result = runner.run(streamingRequestBuilder().build());
        var first = toolCall("1", "weather");
        var second = toolCall("2", "weather");
        streaming.announce(0, first);
        streaming.announce(1, second);
        var third = toolCall("3", "weather");
        streaming.announce(2, third);
        assertThat(events).containsExactly("2");
        response.complete(responseWithToolCalls(first, second, third));
        assertThat(result.join().toolExecutions())
                .extracting(execution -> execution.request().id())
                .containsExactly("1", "2", "3");
        assertThat(events).containsExactly("2", "3", "response", "1");
    }

    private enum FailurePoint {
        MODEL,
        LISTENER,
        BEFORE_WRITE,
        AFTER_WRITE,
        ANNOUNCEMENT,
        NULL_VERDICT,
        RESPONSE;

        private Consumer<Throwable> expectedCause(Throwable failure, ToolRoundGatekeeper gatekeeper) {
            return switch (this) {
                case MODEL, ANNOUNCEMENT, RESPONSE, LISTENER, BEFORE_WRITE, AFTER_WRITE ->
                    cause -> assertThat(cause).isSameAs(failure);
                case NULL_VERDICT ->
                    cause -> assertThat(cause)
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage(
                                    "The gatekeeper %s returned null for decideOnAnnouncedCall",
                                    gatekeeper.getClass().getName());
            };
        }
    }

    /** A chat memory that fails to write the AI message, before or after storing it, depending on the point. */
    private static final class FailingWriteMemory implements ChatMemory {
        private final ChatMemory delegate;
        private final FailurePoint point;
        private final RuntimeException failure;

        private FailingWriteMemory(ChatMemory delegate, FailurePoint point, RuntimeException failure) {
            this.delegate = delegate;
            this.point = point;
            this.failure = failure;
        }

        @Override
        public Object id() {
            return delegate.id();
        }

        @Override
        public List<ChatMessage> messages() {
            return delegate.messages();
        }

        @Override
        public void add(ChatMessage message) {
            if ((message instanceof AiMessage) && (point == FailurePoint.BEFORE_WRITE)) {
                throw failure;
            }
            delegate.add(message);
            if ((message instanceof AiMessage) && (point == FailurePoint.AFTER_WRITE)) {
                throw failure;
            }
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            return CompletableFuture.completedFuture(messages());
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            return CompletableFuture.completedFuture(messages).thenAccept(this::add);
        }

        @Override
        public void clear() {
            delegate.clear();
        }
    }

    /** Lets the first announced call start and fails the second one, or the response, depending on the point. */
    private static final class FailingGatekeeper implements ToolRoundGatekeeper {
        private final FailurePoint point;
        private final RuntimeException failure;

        private FailingGatekeeper(FailurePoint point, RuntimeException failure) {
            this.point = point;
            this.failure = failure;
        }

        @Override
        public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall input) {
            if (input.position() == 0) {
                return AnnouncedToolCallVerdict.start();
            } else {
                return switch (point) {
                    case ANNOUNCEMENT -> throw failure;
                    case NULL_VERDICT -> null;
                    default -> AnnouncedToolCallVerdict.waitForResponse();
                };
            }
        }

        @Override
        public ToolCallResponseVerdict decideOnResponse(ToolCallResponse input) {
            return (point == FailurePoint.RESPONSE)
                    ? ToolCallResponseVerdict.fail(failure)
                    : ToolCallResponseVerdict.proceed();
        }
    }

    private ToolExecutionObserver recordingExecutionObserver() {
        return new ToolExecutionObserver() {
            @Override
            public void onCompensableToolExecution(ToolExecution execution, ToolCompensatingAction action) {
                events.add("registered %s".formatted(execution.result()));
            }

            @Override
            public void onToolExecutionError(InvocationContext context) {
                events.add("error");
            }
        };
    }

    @ParameterizedTest
    @EnumSource(FailurePoint.class)
    void a_failure_after_an_eager_start_waits_and_reports_the_tool_without_rolling_back(FailurePoint point) {
        var failure = new IllegalArgumentException("rejected");
        var tasks = new ArrayList<Runnable>();
        var registrar = AiServiceListenerRegistrar.newInstance();
        var listenerFailure = new IllegalArgumentException("reporting failed");
        registrar.register((ToolExecutedEventListener) event -> {
            events.add("reported %s".formatted(event.resultText()));
            if (point == FailurePoint.LISTENER) {
                events.add(event.request().id());
                throw listenerFailure;
            }
        });
        if (point == FailurePoint.LISTENER) {
            registrar.shouldThrowExceptionOnEventError(true);
            registrar.register((AiServiceResponseReceivedListener) event -> {
                throw failure;
            });
        }
        var memory = ScriptedModel.createMemoryWithUserMessage();
        var store = new FailingWriteMemory(memory, point, failure);
        var gatekeeper = new FailingGatekeeper(point, failure);
        config.toolExecutor(tasks::add)
                .eventListenerRegistrar(registrar)
                .gatekeepers(List.of(gatekeeper))
                .compensateOnToolErrors(true)
                .toolExecutionObserver(recordingExecutionObserver());
        var weather = ScriptedModel.WEATHER.toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> events.add("undo")))
                .build();
        var result = runner.run(streamingRequestBuilder()
                .staticToolResolver(() -> List.of(weather))
                .chatMemory(store)
                .build());
        var first = toolCall("1", "weather");
        streaming.announce(0, (point == FailurePoint.LISTENER) ? toolCall("early", "weather") : first);
        var second = toolCall("2", "weather");
        streaming.announce(1, second);
        switch (point) {
            case MODEL -> response.completeExceptionally(failure);
            case ANNOUNCEMENT, NULL_VERDICT -> assertThat(response).isNotDone();
            case RESPONSE, LISTENER, BEFORE_WRITE, AFTER_WRITE ->
                response.complete(responseWithToolCalls(first, second));
        }

        assertThat(result).isNotDone();
        var observed = result.whenComplete((value, error) -> events.add("failed"));
        assertThat(tasks).singleElement().satisfies(Runnable::run);
        assertThat(observed).isCompletedExceptionally();
        assertThatThrownBy(result::join).cause().satisfies(point.expectedCause(failure, gatekeeper));
        if (point == FailurePoint.LISTENER) {
            assertThat(events).containsExactly("early", "reported rain", "1", "registered rain", "failed");
            assertThat(failure.getSuppressed()).containsExactly(listenerFailure);
        } else {
            assertThat(events).containsExactly("1", "reported rain", "registered rain", "failed");
        }
        assertThat(tasks).hasSize(1);
        assertThat(model.requests).isEmpty();
        if (point == FailurePoint.AFTER_WRITE) {
            assertThat(memory.messages())
                    .hasSize(4)
                    .element(2)
                    .isInstanceOfSatisfying(
                            ToolExecutionResultMessage.class,
                            resultMessage -> assertThat(resultMessage)
                                    .returns("1", ToolExecutionResultMessage::id)
                                    .returns("rain", ToolExecutionResultMessage::text));
        } else {
            assertThat(memory.messages()).containsExactly(ScriptedModel.USER);
        }
    }

    @Test
    void a_failure_verdict_suppresses_an_eager_tool_failure_on_the_supplied_completion_exception() {
        var cause = new IllegalArgumentException("too many calls");
        var failure = new CompletionException("denied", cause);
        var earlierFailure = new IllegalStateException("earlier failure");
        failure.addSuppressed(earlierFailure);
        var toolFailure = new IllegalArgumentException("weather unavailable");
        var weather = scriptedTool("weather", (call, id) -> {
            throw toolFailure;
        });
        var tasks = new ArrayList<Runnable>();
        config.toolExecutor(tasks::add)
                .executionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                .gatekeepers(List.of(new FailingGatekeeper(FailurePoint.RESPONSE, failure)));
        var request = streamingRequestBuilder()
                .staticToolResolver(() -> List.of(weather))
                .build();
        var result = runner.run(request);
        var observed = result.handle((value, error) -> error);
        var first = toolCall("1", "weather");
        var second = toolCall("2", "weather");
        streaming.announce(0, first);
        streaming.announce(1, second);

        response.complete(responseWithToolCalls(first, second));

        assertThat(result).isNotDone();
        assertThat(tasks).singleElement().satisfies(Runnable::run);
        assertThat(observed.join()).isSameAs(failure);
        assertThat(failure.getSuppressed()).containsExactly(earlierFailure, toolFailure);
        assertThat(cause.getSuppressed()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void checked_gatekeeper_failures_settle_started_siblings_and_stop_later_calls(boolean duringAnnouncement) {
        var failure = new IOException("gatekeeper failed");
        var queue = new ArrayDeque<Runnable>();
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((ToolExecutedEventListener) event -> events.add("reported"));
        config.toolExecutor(queue::add)
                .eventListenerRegistrar(registrar)
                .gatekeepers(List.of(new ToolRoundGatekeeper() {
                    @Override
                    public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall input) {
                        if (duringAnnouncement && (input.position() == 1)) {
                            throw throwUnchecked(failure);
                        }
                        return AnnouncedToolCallVerdict.start();
                    }

                    @Override
                    public ToolCallResponseVerdict decideOnResponse(ToolCallResponse input) {
                        throw throwUnchecked(failure);
                    }
                }));
        var result = runner.run(streamingRequestBuilder().build());
        var first = toolCall("1", "weather");
        var second = toolCall("2", "weather");
        streaming.announce(0, first);
        streaming.announce(1, second);
        if (!duringAnnouncement) {
            response.complete(responseWithToolCalls(first, second));
        }
        assertThat(result).isNotDone();
        queue.remove().run();
        assertThat(result).isCompletedExceptionally();
        assertThatThrownBy(result::join).cause().isSameAs(failure);
        response.complete(responseWithToolCalls(first, second));
        assertThat(queue).isEmpty();
        assertThat(events).containsExactly("1", "reported");
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException throwUnchecked(Throwable failure) throws E {
        throw (E) failure;
    }

    @ParameterizedTest
    @CsvSource({"0,true", "1,true", "0,false", "1,false"})
    void failed_rounds_use_final_ids_even_when_a_sibling_was_deferred(int offset, boolean observerFails) {
        var memory = ScriptedModel.createMemoryWithUserMessage();
        var reported = new ArrayList<ToolExecutionRequest>();
        var undone = new ArrayList<ToolExecutionRequest>();
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((ToolExecutedEventListener) event -> reported.add(event.request()));
        var guarded = "{\"city\":\"Boston\"}";
        var weather = ScriptedModel.WEATHER.toBuilder()
                .toolInputGuardrails(
                        (ScriptedModel.ScriptedInput) input -> ToolInputGuardrailResult.successWith(guarded))
                .compensatingAction(ToolCompensatingAction.from(execution -> undone.add(execution.request())))
                .build();
        var failure = new IllegalArgumentException("stopped");
        var failing = scriptedTool("fail", (call, id) -> {
            throw failure;
        });
        config.eventListenerRegistrar(registrar)
                .compensateOnToolErrors(true)
                .toolGuardrailService(ToolGuardrailService.builder(ToolLoopAnnouncementTest.class)
                        .build())
                .executionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                .gatekeepers(List.of(new ToolRoundGatekeeper() {
                    @Override
                    public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall input) {
                        return (input.position() == offset)
                                ? AnnouncedToolCallVerdict.start()
                                : AnnouncedToolCallVerdict.waitForResponse();
                    }
                }));
        var result = runner.run(streamingRequestBuilder()
                .chatMemory(memory)
                .staticToolResolver(() -> List.of(weather, failing))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse value) {
                        if (observerFails) {
                            throw failure;
                        }
                    }
                })
                .build());
        streaming.announce(offset, toolCall("early-A", "weather"));
        streaming.announce(offset + 1, toolCall("early-B", "fail"));
        response.complete(responseWithToolCalls(toolCall("1", "forecast"), toolCall("2", "fail")));
        assertThat(result).isCompletedExceptionally();
        assertThatThrownBy(result::join).cause().isSameAs(failure);
        assertThat(memory.messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id)
                .containsExactly("1", "2");
        assertThat(reported)
                .extracting(ToolExecutionRequest::id)
                .containsExactlyElementsOf(observerFails ? List.of("1") : List.of("1", "2"));
        assertThat(reported)
                .first()
                .returns("forecast", ToolExecutionRequest::name)
                .returns(guarded, ToolExecutionRequest::arguments);
        assertThat(undone)
                .singleElement()
                .returns("early-A", ToolExecutionRequest::id)
                .returns("weather", ToolExecutionRequest::name)
                .returns(guarded, ToolExecutionRequest::arguments);
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void executor_rejection_only_prevents_calls_that_have_not_started(boolean eager, boolean runFirst) {
        var queue = new ArrayDeque<Runnable>();
        var rejected = new RejectedExecutionException("after submission");
        config.toolExecutor(task -> {
            queue.add(task);
            if (runFirst) {
                task.run();
            }
            throw rejected;
        });
        var result = runner.run(streamingRequestBuilder().build());
        var first = toolCall("1", "weather");
        if (eager) {
            streaming.announce(0, first);
        }
        response.complete(responseWithToolCalls(first, toolCall("2", "weather")));
        assertThat(queue).isNotEmpty();
        assertThat(result).isDone();
        while (!queue.isEmpty()) {
            queue.remove().run();
        }
        if (runFirst) {
            assertThat(result).isCompleted();
            assertThat(events).containsOnlyOnce("1", "2");
        } else {
            assertThatThrownBy(result::join).cause().isSameAs(rejected);
            assertThat(events).containsExactly("response");
        }
    }

    private enum EagerToolErrorHandling {
        PROFILE_DEFAULT(null),
        SEND_TO_MODEL(ToolExecutionErrorHandler.sendExceptionMessageToLlm()),
        FAIL_INVOCATION(ToolExecutionErrorHandler.failInvocation());

        private final @Nullable ToolExecutionErrorHandler handler;

        EagerToolErrorHandling(@Nullable ToolExecutionErrorHandler handler) {
            this.handler = handler;
        }

        private List<Throwable> expectedSuppressedFailures(ToolLoopExecutionProfile profile, Throwable toolFailure) {
            return switch (this) {
                case PROFILE_DEFAULT ->
                    (profile == ToolLoopExecutionProfile.async()) ? List.of(toolFailure) : List.of();
                case SEND_TO_MODEL -> List.of();
                case FAIL_INVOCATION -> List.of(toolFailure);
            };
        }
    }

    @ParameterizedTest
    @EnumSource
    void a_model_failure_reports_errored_eager_tools_without_signaling_a_workflow_rollback(
            EagerToolErrorHandling handling) {
        var modelFailure = new IllegalStateException("model");
        var toolFailure = new IllegalArgumentException("weather unavailable");
        var tasks = new ArrayList<Runnable>();
        var notifications = new ArrayList<String>();
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((ToolExecutedEventListener) event -> notifications.add(
                "reported %s error=%s".formatted(event.request().id(), event.isError())));
        config.toolExecutor(tasks::add)
                .eventListenerRegistrar(registrar)
                .compensateOnToolErrors(true)
                .toolExecutionObserver(new ToolExecutionObserver() {
                    @Override
                    public void onCompensableToolExecution(ToolExecution execution, ToolCompensatingAction action) {
                        notifications.add(
                                "registered %s".formatted(execution.request().id()));
                    }

                    @Override
                    public void onToolExecutionError(InvocationContext context) {
                        notifications.add("workflow rollback");
                    }
                });
        config.executionErrorHandler(handling.handler);
        var weather = scriptedTool("weather", (call, id) -> {
                    if ("1".equals(call.id())) {
                        throw toolFailure;
                    }
                    return "rain";
                })
                .toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> notifications.add("local rollback")))
                .build();
        var result = runner.run(streamingRequestBuilder()
                .staticToolResolver(() -> List.of(weather))
                .build());
        streaming.announce(0, toolCall("1", "weather"));
        streaming.announce(1, toolCall("2", "weather"));
        streaming.announce(2, toolCall("held", "weather"));
        assertThat(tasks).hasSize(2);
        tasks.get(0).run();
        tasks.get(1).run();
        assertThat(result).isNotDone();

        response.completeExceptionally(modelFailure);

        assertThatThrownBy(result::join).cause().isSameAs(modelFailure);
        assertThat(modelFailure.getSuppressed())
                .containsExactlyElementsOf(handling.expectedSuppressedFailures(profile, toolFailure));
        assertThat(notifications).containsExactly("reported 1 error=true", "reported 2 error=false", "registered 2");
    }

    @Test
    void a_model_failure_keeps_the_eager_tool_callback_failure_as_suppressed() {
        var modelFailure = new IllegalStateException("model");
        var observerFailure = new IllegalArgumentException("observer");
        var tasks = new ArrayList<Runnable>();
        config.toolExecutor(tasks::add).compensateOnToolErrors(true);
        var result = runner.run(streamingRequestBuilder()
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolExecuted(ToolExecution execution) {
                        throw observerFailure;
                    }
                })
                .build());
        streaming.announce(0, toolCall("1", "weather"));
        streaming.announce(1, toolCall("held", "weather"));
        response.completeExceptionally(modelFailure);
        assertThat(result).isNotDone();
        assertThat(tasks).singleElement().satisfies(Runnable::run);
        assertThatThrownBy(result::join).cause().isSameAs(modelFailure).hasSuppressedException(observerFailure);
    }

    @Test
    void a_model_failure_suppresses_eager_tool_failures_in_call_order() {
        var modelFailure = new IllegalStateException("model");
        var first = new IllegalArgumentException("first tool");
        var second = new IllegalStateException("second tool");
        var tasks = new ArrayList<Runnable>();
        config.toolExecutor(tasks::add)
                .compensateOnToolErrors(true)
                .executionErrorHandler(ToolExecutionErrorHandler.failInvocation());
        var weather = scriptedTool("weather", (call, id) -> {
            throw "1".equals(call.id()) ? first : second;
        });
        var result = runner.run(streamingRequestBuilder()
                .staticToolResolver(() -> List.of(weather))
                .build());
        streaming.announce(0, toolCall("1", "weather"));
        streaming.announce(1, toolCall("2", "weather"));
        streaming.announce(2, toolCall("held", "weather"));
        response.completeExceptionally(modelFailure);

        tasks.get(1).run();
        assertThat(result).isNotDone();
        tasks.get(0).run();
        assertThatThrownBy(result::join).cause().isSameAs(modelFailure);
        assertThat(modelFailure.getSuppressed()).containsExactly(first, second);
    }

    @Test
    void a_virtual_machine_error_from_an_announcement_is_rethrown_immediately() {
        var fatal = new StackOverflowError("gatekeeper");
        config.gatekeepers(List.of(new ToolRoundGatekeeper() {
            @Override
            public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall call) {
                throw fatal;
            }
        }));
        var result = runner.run(streamingRequestBuilder().build());
        assertThatThrownBy(() -> streaming.announce(0, toolCall("1", "weather")))
                .isSameAs(fatal);
        response.completeExceptionally(fatal);
        assertThatThrownBy(result::join).cause().isSameAs(fatal);
    }

    @Test
    void the_last_permitted_round_starts_every_position_and_the_next_waits_for_the_limit_error() {
        config.maxToolCallingRoundTrips(1);
        var next = new CompletableFuture<ChatResponse>();
        var result = runner.run(streamingRequestBuilder()
                .modelInvoker(input -> {
                    streaming = input;
                    return response.isDone() ? next : response;
                })
                .build());
        var first = toolCall("1", "weather");
        var second = toolCall("2", "weather");
        streaming.announce(0, first);
        streaming.announce(1, second);
        assertThat(events).containsExactly("1");
        response.complete(responseWithToolCalls(first, second));
        var rejected = toolCall("3", "weather");
        streaming.announce(0, rejected);
        var alsoRejected = toolCall("4", "weather");
        streaming.announce(1, alsoRejected);
        assertThat(result).isNotDone();
        next.complete(responseWithToolCalls(rejected, alsoRejected));
        assertThatThrownBy(result::join).cause().hasMessageContaining("exceeded 1 tool calling round trips");
        assertThat(events).containsExactly("1", "2", "response");
    }

    @Test
    void a_policy_holds_every_announcement_until_the_decision() {
        config.toolCallPolicy((ScriptedPolicy) input -> {
            events.add("policy");
            return ToolCallPolicyResult.from(ToolCallPolicyDecision.allow());
        });
        var result = runner.run(streamingRequestBuilder().methodKey("forecast").build());
        var call = toolCall("1", "weather");
        streaming.announce(0, call);
        assertThat(events).isEmpty();
        response.complete(responseWithToolCalls(call));
        assertThat(result.join().toolExecutions()).hasSize(1);
        assertThat(events).containsExactly("policy", "response", "1");
    }

    @Test
    void a_dynamic_tool_requiring_approval_holds_even_unrelated_calls_from_the_next_round() {
        var restricted = scriptedTool("publish", (call, id) -> "done").toBuilder()
                .requiresApproval(true)
                .build();
        config.toolApprovalEnabled(true);
        var next = new CompletableFuture<ChatResponse>();
        var result = runner.run(streamingRequestBuilder()
                .methodKey("forecast")
                .dynamicToolProviders(List.of(input ->
                        new ToolProviderResult((input.messages().size() > 1) ? List.of(restricted) : List.of())))
                .modelInvoker(input -> {
                    streaming = input;
                    return response.isDone() ? next : response;
                })
                .build());
        var first = toolCall("1", "weather");
        streaming.announce(0, first);
        assertThat(events).isEmpty();
        response.complete(responseWithToolCalls(first));

        var second = toolCall("2", "weather");
        var third = toolCall("3", "publish");
        streaming.announce(0, second);
        streaming.announce(1, third);
        assertThat(events).containsExactly("1", "response");
        next.complete(responseWithToolCalls(second, third));
        assertThat(result.join()).isInstanceOf(ToolLoopResult.Suspended.class);
        assertThat(events).containsExactly("1", "response", "response");
    }

    @Test
    void rejects_a_late_announcement_even_from_another_completion_callback() {
        var result = runner.run(streamingRequestBuilder().build());
        var late = response.thenRun(() -> streaming.announce(0, toolCall("1", "weather")));
        response.complete(ANSWER);
        assertThatThrownBy(late::join).cause().isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> streaming.announce(0, toolCall("2", "weather")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(result.join().toolExecutions()).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void a_missing_position_waits_for_the_started_tool_and_rolls_it_back_before_failing() {
        var tasks = new ArrayList<Runnable>();
        config.compensateOnToolErrors(true).toolExecutor(tasks::add);
        var weather = ScriptedModel.WEATHER.toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> events.add("undo")))
                .build();
        var result = runner.run(streamingRequestBuilder()
                .staticToolResolver(() -> List.of(weather))
                .build());
        streaming.announce(5, toolCall("early", "weather"));
        response.complete(responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather")));

        assertThat(result).isNotDone();
        assertThat(tasks).singleElement().satisfies(Runnable::run);
        assertThatThrownBy(result::join)
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("announced a tool call at position 5, but its response has 2 tool calls");
        assertThat(events).containsExactly("early", "undo");
        assertThat(model.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void an_announcement_missing_from_the_response_fails_even_when_deferred(boolean eager) {
        if (!eager) {
            config.gatekeepers(List.of(new ToolRoundGatekeeper() {}));
        }
        var result = runner.run(streamingRequestBuilder().build());
        streaming.announce(2, toolCall("3", "weather"));
        response.complete(ANSWER);
        assertThatThrownBy(result::join)
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The streaming model announced a tool call at position 2, "
                        + "but its response has 0 tool calls, of which 1 were announced. The position of a "
                        + "CompleteToolCall is the position of the tool call in the response, starting from 0.");
        assertThat(model.requests).isEmpty();
    }
}
