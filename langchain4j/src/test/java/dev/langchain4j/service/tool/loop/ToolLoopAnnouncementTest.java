package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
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
        assertThat(events).containsExactly("early");

        response.complete(responseWithToolCalls(toolCall("a", "weather"), toolCall("b", "weather")));

        assertThat(result.join().toolExecutions())
                .extracting(execution -> execution.request().id())
                .containsExactly("a", "b");
        assertThat(events).containsExactly("early", "response", "a");
        assertThat(model.requests).hasSize(1);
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
        assertThat(events).containsExactly("2");
        response.complete(responseWithToolCalls(first, second));
        assertThat(result.join().toolExecutions())
                .extracting(execution -> execution.request().id())
                .containsExactly("1", "2");
        assertThat(events).containsExactly("2", "response", "1");
    }

    private enum FailurePoint {
        MODEL,
        ANNOUNCEMENT,
        NULL_VERDICT,
        RESPONSE;

        private Consumer<Throwable> expectedCause(Throwable failure, ToolRoundGatekeeper gatekeeper) {
            return switch (this) {
                case MODEL, ANNOUNCEMENT, RESPONSE -> cause -> assertThat(cause).isSameAs(failure);
                case NULL_VERDICT ->
                    cause -> assertThat(cause)
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage(
                                    "The gatekeeper %s returned null for decideOnAnnouncedCall",
                                    gatekeeper.getClass().getName());
            };
        }
    }

    @ParameterizedTest
    @EnumSource(FailurePoint.class)
    void a_failure_after_an_eager_start_waits_and_reports_the_tool_without_rolling_back(FailurePoint point) {
        var failure = new IllegalArgumentException("rejected");
        var tasks = new ArrayList<Runnable>();
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register(
                (ToolExecutedEventListener) event -> events.add("reported %s".formatted(event.resultText())));
        var gatekeeper = new ToolRoundGatekeeper() {
            @Override
            public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall input) {
                if (input.position() == 0) {
                    return AnnouncedToolCallVerdict.start();
                } else {
                    return switch (point) {
                        case ANNOUNCEMENT -> throw failure;
                        case NULL_VERDICT -> null;
                        default -> throw new AssertionError("Unexpected second announcement");
                    };
                }
            }

            @Override
            public ToolCallResponseVerdict decideOnResponse(ToolCallResponse input) {
                return ToolCallResponseVerdict.fail(failure);
            }
        };
        config.toolExecutor(tasks::add)
                .eventListenerRegistrar(registrar)
                .gatekeepers(List.of(gatekeeper))
                .compensateOnToolErrors(true)
                .toolExecutionObserver(new ToolExecutionObserver() {
                    @Override
                    public void onCompensableToolExecution(ToolExecution execution, ToolCompensatingAction action) {
                        events.add("registered %s".formatted(execution.result()));
                    }

                    @Override
                    public void onToolExecutionError(InvocationContext context) {
                        events.add("error");
                    }
                });
        var weather = ScriptedModel.WEATHER.toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> events.add("undo")))
                .build();
        var result = runner.run(streamingRequestBuilder()
                .staticToolResolver(() -> List.of(weather))
                .build());
        var first = toolCall("1", "weather");
        streaming.announce(0, first);
        switch (point) {
            case MODEL -> response.completeExceptionally(failure);
            case ANNOUNCEMENT, NULL_VERDICT -> streaming.announce(1, toolCall("2", "weather"));
            case RESPONSE -> response.complete(responseWithToolCalls(first));
        }

        assertThat(result).isNotDone();
        var observed = result.whenComplete((value, error) -> events.add("failed"));
        assertThat(tasks).singleElement().satisfies(Runnable::run);
        assertThat(observed).isCompletedExceptionally();
        assertThatThrownBy(result::join).cause().satisfies(point.expectedCause(failure, gatekeeper));
        assertThat(events).containsExactly("1", "reported rain", "registered rain", "failed");
        assertThat(tasks).hasSize(1);
        assertThat(model.requests).isEmpty();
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
        assertThat(events).containsExactly("1", "2");
        response.complete(responseWithToolCalls(first, second));
        var rejected = toolCall("3", "weather");
        streaming.announce(0, rejected);
        assertThat(result).isNotDone();
        next.complete(responseWithToolCalls(rejected));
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
        assertThat(events).containsExactly("1");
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
