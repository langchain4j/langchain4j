package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE;
import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.NOT_COMPLETED;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.WEATHER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.observability.api.listener.ToolCallDecidedListener;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedInput;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedOutput;
import dev.langchain4j.service.tool.policy.ToolApprovalDecision;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException.Kind;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopResumeTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final ChatRequestParameters PARAMETERS =
            ChatRequestParameters.builder().temperature(0.25).build();

    @Parameter
    ToolLoopExecutionProfile profile;

    private final ToolLoopRunner runner = ToolLoopRunner.instance();
    private final MessageWindowChatMemory memory = createMemoryWithUserMessage();
    private final ToolLoopConfig.Builder config =
            ToolLoopConfig.builder().toolCallPolicy(ToolCallPolicy.requireApprovalForAll());
    private final ChatResponse first = responseWithToolCalls(toolCall("1", "weather"));
    private final ScriptedModel model = new ScriptedModel(ANSWER);
    private final AtomicInteger executions = new AtomicInteger();

    @Test
    void resume_runs_only_the_approved_arguments_once_and_continues_with_the_invocation_parameters() {
        var guardedArguments = "{\"city\":\"Boston\"}";
        var calls = new ArrayList<String>();
        var validations = new AtomicInteger();
        var weather = scriptedTool("weather", (call, id) -> {
                    assertThat(memory.messages()).containsExactly(USER, first.aiMessage());
                    calls.add(call.arguments());
                    return "rain";
                })
                .toBuilder()
                .toolInputGuardrails((ScriptedInput) input -> {
                    validations.incrementAndGet();
                    return ToolInputGuardrailResult.successWith(guardedArguments);
                })
                .toolOutputGuardrails((ScriptedOutput) output -> ToolOutputGuardrailResult.successWith("validated"))
                .build();
        config.toolGuardrailService(
                ToolGuardrailService.builder(ToolLoopResumeTest.class).build());
        var approval = suspendRound(first, weather);
        var received = new ArrayList<ChatResponse>();
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((AiServiceResponseReceivedListener) event -> received.add(event.response()));
        config.eventListenerRegistrar(registrar).gatekeepers(List.of(new ToolRoundGatekeeper() {
            @Override
            public ToolCallResponseVerdict decideOnResponse(ToolCallResponse response) {
                throw new AssertionError("The suspended response already passed the gatekeepers");
            }
        }));
        var marked = memory.messages();
        var providerHistory = new ArrayList<List<ChatMessage>>();
        var request = createResumeRequestBuilder(approval.approveAll(), model)
                .staticToolResolver(List::of)
                .dynamicToolProviders(List.of(input -> {
                    providerHistory.add(input.messages());
                    return new ToolProviderResult(List.of(weather));
                }))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse response) {
                        throw new AssertionError("The suspended invocation already reported this response");
                    }
                })
                .build();

        var result = (ToolLoopResult.Completed) runner.run(request).join();

        assertThat(validations).hasValue(1);
        assertThat(calls).containsExactly(guardedArguments);
        assertThat(received).containsExactly(ANSWER);
        assertThat(result.finalResponse()).isSameAs(ANSWER);
        assertThat(result.aggregateTokenUsage()).contains(ANSWER.tokenUsage());
        assertThat(result.intermediateResponses()).singleElement().returns(first.aiMessage(), ChatResponse::aiMessage);
        assertThat(result.toolExecutions()).singleElement().returns("validated", ToolExecution::result);
        var followUp = result.lastChatRequest().orElseThrow();
        assertThat(model.requests).containsExactly(followUp);
        assertThat(followUp.parameters().temperature()).isEqualTo(0.25);
        assertThat(followUp.messages()).containsExactly(USER, first.aiMessage(), buildWeatherResult("1", "validated"));
        assertThat(providerHistory).containsExactly(marked, followUp.messages());
        assertThat(memory.messages()).hasSize(4).endsWith(ANSWER.aiMessage());
    }

    @Test
    void a_resume_without_a_guardrail_service_leaves_the_approval_of_a_guarded_tool_available() {
        var guarded = createCountingWeatherTool().toBuilder()
                .toolInputGuardrails((ScriptedInput) input -> ToolInputGuardrailResult.success())
                .build();
        var guardrailService =
                ToolGuardrailService.builder(ToolLoopResumeTest.class).build();
        config.toolGuardrailService(guardrailService);
        var response = suspendRound(first, guarded).approveAll();
        var marked = memory.messages();
        config.toolGuardrailService(null);
        var unguarded = createResumeRequestBuilder(response, model)
                .staticToolResolver(() -> List.of(guarded))
                .build();

        assertThatThrownBy(runner.run(unguarded)::join)
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("toolGuardrailService");
        assertThat(executions).hasValue(0);
        assertThat(memory.messages()).containsExactlyElementsOf(marked);

        config.toolGuardrailService(guardrailService);
        var retry = createResumeRequestBuilder(response, model)
                .staticToolResolver(() -> List.of(guarded))
                .build();
        assertThat(runner.run(retry).join()).isInstanceOf(ToolLoopResult.Completed.class);
        assertThat(executions).hasValue(1);
    }

    @Test
    void a_resume_with_prepared_tools_fails_when_the_approved_source_changed() {
        var weather = createCountingWeatherTool().toBuilder()
                .toolSource(ToolSource.mcp("forecast"))
                .build();
        var response = suspendRound(first, weather).approveAll();
        var marked = memory.messages();
        var replacement = new ToolService().createContextForLoop(List.of(WEATHER), List.of(), marked, model.invocation);
        var request = ToolLoopContexts.withPreparedTools(
                        createResumeRequestBuilder(response, model).staticToolResolver(null), replacement, null)
                .build();

        assertResumeFailure(request, Kind.TOOL_SOURCE_CHANGED);
        assertThat(memory.messages()).containsExactlyElementsOf(marked);
    }

    @Test
    void a_claimed_resume_rechecks_the_source_if_the_framework_replaces_the_approved_tool() {
        var weather = createCountingWeatherTool().toBuilder()
                .toolSource(ToolSource.mcp("forecast"))
                .build();
        var response = suspendRound(first, weather).approveAll();
        var service = new ToolService();
        var start = service.startResume(
                response,
                memory.id(),
                memory,
                messages -> service.createContextForLoop(List.of(weather), List.of(), messages, model.invocation));
        var replacement = service.createContextForLoop(List.of(WEATHER), List.of(), start.messages(), model.invocation);
        var builder = ToolLoopContexts.withPreparedTools(
                createResumeRequestBuilder(response, model).staticToolResolver(null), replacement, null);
        var request = ToolLoopContexts.withClaimedSuspension(builder, start.suspendedAiMessage(), start.messages())
                .build();

        assertResumeFailure(request, Kind.TOOL_SOURCE_CHANGED);
        assertThat(memory.messages()).containsExactlyElementsOf(start.messages());
        assertThat(model.requests).isEmpty();
    }

    @Test
    void a_resume_with_prepared_tools_refreshes_providers_only_after_the_approved_call() {
        var weather = createCountingWeatherTool();
        var response = suspendRound(first, weather).approveAll();
        var marked = memory.messages();
        var refreshes = new ArrayList<List<ChatMessage>>();
        var prepared = new ToolService()
                .createContextForLoop(
                        List.of(weather),
                        List.of(input -> {
                            refreshes.add(input.messages());
                            return new ToolProviderResult(List.of());
                        }),
                        marked,
                        model.invocation);
        var request = ToolLoopContexts.withPreparedTools(
                        createResumeRequestBuilder(response, model).staticToolResolver(null), prepared, null)
                .build();

        var result = runner.run(request).join();

        assertThat(request.staticToolResolver()).isEmpty();
        assertThat(executions).hasValue(1);
        assertThat(model.requests).hasSize(1);
        var followUp = model.requests.get(0);
        assertThat(result.lastChatRequest()).containsSame(followUp);
        assertThat(refreshes).containsExactly(marked, followUp.messages());
        assertThat(followUp.messages()).endsWith(buildWeatherResult("1", "rain"));
    }

    @Test
    void a_resume_can_return_immediately_even_when_the_budget_changed_to_zero() {
        var immediate = WEATHER.toBuilder().returnBehavior(IMMEDIATE).build();
        var approval = suspendRound(first, immediate);
        config.maxToolCallingRoundTrips(0);
        var request = createResumeRequestBuilder(approval.approveAll(), model)
                .staticToolResolver(() -> List.of(immediate))
                .build();

        var result = (ToolLoopResult.ReturnedImmediately) runner.run(request).join();

        assertThat(result.finalResponse().aiMessage()).isEqualTo(first.aiMessage());
        assertThat(result.intermediateResponses()).isEmpty();
        assertThat(result.lastChatRequest()).isEmpty();
        assertThat(result.lastRoundToolExecutions()).singleElement().returns("rain", ToolExecution::result);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void the_next_response_can_suspend_again_in_round_two() {
        var approval = suspendRound(first, WEATHER);
        var second = responseWithToolCalls(toolCall("2", "weather"));
        var rounds = new ArrayList<Integer>();
        config.gatekeepers(List.of(new ToolRoundGatekeeper() {
            @Override
            public ToolCallResponseVerdict decideOnResponse(ToolCallResponse response) {
                rounds.add(response.round());
                return ToolCallResponseVerdict.proceed();
            }
        }));
        var request = createResumeRequestBuilder(approval.approveAll(), new ScriptedModel(second))
                .build();

        var result = (ToolLoopResult.Suspended) runner.run(request).join();

        assertThat(rounds).containsExactly(2);
        assertThat(result.suspendedResponse()).isSameAs(second);
        assertThat(result.toolApprovalRequest()).isNotEqualTo(approval);
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).contains(result.toolApprovalRequest());
        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
    }

    @Test
    void the_resumed_round_consumes_the_only_allowed_round() {
        var approval = suspendRound(first, WEATHER);
        config.maxToolCallingRoundTrips(1);
        var request = createResumeRequestBuilder(approval.approveAll(), new ScriptedModel(first))
                .build();

        assertThat(runner.run(request))
                .failsWithin(TIMEOUT)
                .withThrowableThat()
                .havingCause()
                .withMessageContaining("exceeded 1 tool calling round trips");
        assertThat(memory.messages()).containsExactly(USER, first.aiMessage(), buildWeatherResult("1", "rain"));
    }

    @Test
    void resume_preserves_rejections_alongside_approved_calls_in_response_order() {
        var pending = responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather"));
        var response = suspendRound(pending, WEATHER)
                .decide(call -> "1".equals(call.toolExecutionRequest().id())
                        ? ToolApprovalDecision.reject("declined")
                        : ToolApprovalDecision.approve());

        var result =
                runner.run(createResumeRequestBuilder(response, model).build()).join();

        assertThat(result.toolExecutions())
                .singleElement()
                .returns("2", execution -> execution.request().id());
        assertThat(memory.messages())
                .containsExactly(
                        USER,
                        pending.aiMessage(),
                        buildWeatherResult("1", "declined"),
                        buildWeatherResult("2", "rain"),
                        ANSWER.aiMessage());
    }

    @Test
    void the_policy_counts_earlier_calls_of_the_turn_even_after_the_memory_window_evicts_them() {
        var approval = suspendRound(first, WEATHER);
        var window = MessageWindowChatMemory.withMaxMessages(3);
        var earlier = AiMessage.from(toolCall("0", "weather"));
        window.set(earlier, buildWeatherResult("0", "sun"), ToolApprovalMarker.mark(first.aiMessage(), approval));
        config.toolCallPolicy(ToolCallPolicy.limitCalls("weather", 2, "limit reached"));
        var next = responseWithToolCalls(toolCall("2", "weather"));
        var invoker = new ScriptedModel(next, ANSWER);
        var request = createResumeRequestBuilder(approval.approveAll(), invoker)
                .chatMemory(window)
                .build();

        var result = runner.run(request).join();

        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
        assertThat(invoker.requests).hasSize(2);
        assertThat(invoker.requests.get(0).messages()).doesNotContain(earlier);
        assertThat(invoker.requests.get(1).messages())
                .endsWith(next.aiMessage(), buildWeatherResult("2", "limit reached"));
    }

    @Test
    void a_second_resume_finds_nothing_to_resume() {
        var approval = suspendRound(first, WEATHER);
        var request = createResumeRequestBuilder(approval.approveAll(), model).build();
        runner.run(request).join();

        assertResumeFailure(request, Kind.NOTHING_TO_RESUME);
        assertThat(model.requests).hasSize(1);
        assertThat(memory.messages()).hasSize(4);
    }

    @Test
    void a_response_for_another_suspension_resolves_once_without_building_the_context() {
        var earlier = suspendRound(first, WEATHER);
        memory.set(USER);
        var current = suspendRound(first, WEATHER);
        var resolutions = new AtomicInteger();
        var request = createResumeRequestBuilder(earlier.approveAll(), model)
                .staticToolResolver(() -> {
                    resolutions.incrementAndGet();
                    return List.of(WEATHER);
                })
                .dynamicToolProviders(List.of(input -> {
                    throw new AssertionError("Only a matching suspension needs a tool context");
                }))
                .build();

        assertResumeFailure(request, Kind.RESPONSE_DOES_NOT_MATCH);
        assertThat(resolutions).hasValue(1);
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).contains(current);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void a_concurrent_resume_fails_the_claim_before_resolving_tools() {
        var response = suspendRound(first, WEATHER).approveAll();
        var resolving = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);
        var attempts = new AtomicInteger();
        var request = createResumeRequestBuilder(response, model)
                .staticToolResolver(() -> {
                    attempts.incrementAndGet();
                    resolving.complete(null);
                    release.join();
                    return List.of(WEATHER);
                })
                .build();
        var firstRun = CompletableFuture.supplyAsync(() -> runner.run(request)).thenCompose(run -> run);
        try {
            assertThat(resolving).succeedsWithin(TIMEOUT);
            assertResumeFailure(request, Kind.RESUME_IN_PROGRESS);
            assertThat(attempts).hasValue(1);
        } finally {
            release.complete(null);
        }
        assertThat(firstRun).succeedsWithin(TIMEOUT).isInstanceOf(ToolLoopResult.Completed.class);
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void a_failed_resolver_releases_the_claim_and_keeps_the_suspension() {
        var response = suspendRound(first, WEATHER).approveAll();
        var error = new IllegalArgumentException("resolver failed");
        var request = createResumeRequestBuilder(response, model)
                .staticToolResolver(() -> {
                    throw error;
                })
                .build();

        assertThat(runner.run(request))
                .failsWithin(TIMEOUT)
                .withThrowableThat()
                .havingCause()
                .isSameAs(error);
        assertThat(runner.run(createResumeRequestBuilder(response, model).build()))
                .succeedsWithin(TIMEOUT)
                .isInstanceOf(ToolLoopResult.Completed.class);
    }

    private enum StartMode {
        FIRST_REQUEST,
        RESUME
    }

    private static Stream<Arguments> invalidToolResolutions() {
        StaticToolResolver nullList = () -> null;
        StaticToolResolver nullElement = () -> Collections.singletonList(null);
        return Stream.of(StartMode.values())
                .flatMap(mode -> Stream.of(
                        arguments(mode, named("null list", nullList)),
                        arguments(mode, named("null element", nullElement))));
    }

    @ParameterizedTest
    @MethodSource("invalidToolResolutions")
    void a_null_tool_list_or_element_fails_before_writing_memory(StartMode startMode, StaticToolResolver resolver) {
        var builder =
                switch (startMode) {
                    case FIRST_REQUEST ->
                        model.requestBuilder(config.build(), profile)
                                .methodKey("forecast")
                                .chatMemory(memory);
                    case RESUME ->
                        createResumeRequestBuilder(suspendRound(first, WEATHER).approveAll(), model);
                };
        var request = builder.staticToolResolver(resolver).build();
        var before = memory.messages();

        assertThat(runner.run(request))
                .failsWithin(TIMEOUT)
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(NullPointerException.class);
        assertThat(memory.messages()).containsExactlyElementsOf(before);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void a_changed_approved_tool_stops_the_whole_round_before_removing_the_mark() {
        var weather = createCountingWeatherTool();
        var publish = scriptedTool("publish", (call, id) -> "published");
        var pending = responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "publish"));
        var approval = suspendRound(pending, weather, publish);
        var replacement =
                publish.toBuilder().toolSource(ToolSource.mcp("other")).build();
        var request = createResumeRequestBuilder(approval.approveAll(), model)
                .staticToolResolver(() -> List.of(weather, replacement))
                .build();

        assertResumeFailure(request, Kind.TOOL_SOURCE_CHANGED);
        assertThat(executions).hasValue(0);
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).contains(approval);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void a_changed_policy_allowed_tool_gets_a_result_without_running_the_replacement() {
        config.toolCallPolicy(ToolCallPolicy.requireApprovalFor("weather"));
        var publish = scriptedTool("publish", (call, id) -> {
            throw new AssertionError("The replacement must not run");
        });
        var pending = responseWithToolCalls(toolCall("1", "publish"), toolCall("2", "weather"));
        var approval = suspendRound(pending, WEATHER, publish);
        var replacement =
                publish.toBuilder().toolSource(ToolSource.mcp("other")).build();
        var request = createResumeRequestBuilder(approval.approveAll(), model)
                .staticToolResolver(() -> List.of(WEATHER, replacement))
                .build();

        var result = runner.run(request).join();

        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
        assertThat(memory.messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(
                        tuple("1", "The tool was not called: it changed since the call was decided"),
                        tuple("2", "rain"));
    }

    @Test
    void cancellation_during_approval_answers_every_call_without_running_tools() {
        var pending = responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather"));
        var weather = createCountingWeatherTool();
        var approval = suspendRound(pending, weather);
        var cancellation = new CompletableFuture<Void>();
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((ToolCallDecidedListener) event -> cancellation.cancel(false));
        config.eventListenerRegistrar(registrar);
        var request = createResumeRequestBuilder(approval.approveAll(), model)
                .staticToolResolver(() -> List.of(weather))
                .cancellation(cancellation)
                .build();

        assertThat(runner.run(request)).isCancelled();
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(memory.messages()).hasSize(4));
        assertThat(memory.messages())
                .startsWith(USER, pending.aiMessage())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(tuple("1", NOT_COMPLETED), tuple("2", NOT_COMPLETED));
        assertThat(executions).hasValue(0);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void a_failure_while_applying_approvals_answers_every_call_without_running_tools() {
        var pending = responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather"));
        var weather = createCountingWeatherTool();
        var approval = suspendRound(pending, weather);
        var error = new IllegalStateException("approval listener failed");
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.shouldThrowExceptionOnEventError(true);
        registrar.register((ToolCallDecidedListener) event -> {
            throw error;
        });
        config.eventListenerRegistrar(registrar);
        var request = createResumeRequestBuilder(approval.approveAll(), model)
                .staticToolResolver(() -> List.of(weather))
                .build();

        assertThat(runner.run(request))
                .failsWithin(TIMEOUT)
                .withThrowableThat()
                .havingCause()
                .isSameAs(error);
        assertThat(memory.messages())
                .hasSize(4)
                .startsWith(USER, pending.aiMessage())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(tuple("1", NOT_COMPLETED), tuple("2", NOT_COMPLETED));
        assertThat(executions).hasValue(0);
        assertThat(model.requests).isEmpty();
    }

    private enum Compensation {
        ENABLED(
                true,
                "Tool 'credit' was executed successfully but was rolled back because the invocation was cancelled"),
        DISABLED(false, "credited");

        private final boolean isCompensating;
        private final String expectedResult;

        Compensation(boolean isCompensating, String expectedResult) {
            this.isCompensating = isCompensating;
            this.expectedResult = expectedResult;
        }

        private List<String> expectedRollbacks(String id) {
            return switch (this) {
                case ENABLED -> List.of(id);
                case DISABLED -> List.of();
            };
        }
    }

    @ParameterizedTest
    @EnumSource
    void cancellation_inside_the_first_resumed_tool_skips_the_second_and_honors_compensation(
            Compensation compensation) {
        var firstCall = toolCall("1", "credit");
        var secondCall = toolCall("2", "credit");
        var pending = responseWithToolCalls(firstCall, secondCall);
        var cancellation = new CompletableFuture<Void>();
        var executed = new CopyOnWriteArrayList<String>();
        var rolledBack = new CopyOnWriteArrayList<String>();
        var reports = new CopyOnWriteArrayList<CompensatedToolExecution>();
        var credit = scriptedTool("credit", (call, id) -> {
                    executed.add(call.id());
                    cancellation.cancel(false);
                    return "credited";
                })
                .toBuilder()
                .compensatingAction(ToolCompensatingAction.from(
                        execution -> rolledBack.add(execution.request().id())))
                .build();
        config.toolExecutor(Runnable::run).compensateOnToolErrors(compensation.isCompensating);
        var approval = suspendRound(pending, credit);
        var request = createResumeRequestBuilder(approval.approveAll(), model)
                .staticToolResolver(() -> List.of(credit))
                .cancellation(cancellation)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reports.add(execution);
                    }
                })
                .build();

        var run = runner.run(request);

        assertThat(run).isCancelled();
        var firstResult = ToolExecutionResultMessage.from(firstCall, compensation.expectedResult).toBuilder()
                .isError(compensation.isCompensating)
                .build();
        var secondResult = ToolService.cancelledResultMessage(secondCall);
        var expectedRollbacks = compensation.expectedRollbacks(firstCall.id());
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(memory.messages()).containsExactly(USER, pending.aiMessage(), firstResult, secondResult);
            assertThat(reports)
                    .allSatisfy(
                            report -> assertThat(report.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED))
                    .extracting(report -> report.toolExecution().request().id())
                    .containsExactlyElementsOf(expectedRollbacks);
        });
        assertThat(executed).containsExactly("1");
        assertThat(rolledBack).containsExactlyElementsOf(expectedRollbacks);
        assertThat(model.requests).isEmpty();
    }

    private AiServiceTool createCountingWeatherTool() {
        return scriptedTool("weather", (call, id) -> {
            executions.incrementAndGet();
            return "rain";
        });
    }

    private static ToolExecutionResultMessage buildWeatherResult(String id, String text) {
        return ToolExecutionResultMessage.builder()
                .id(id)
                .toolName("weather")
                .text(text)
                .isError(false)
                .build();
    }

    private ToolApprovalRequest suspendRound(ChatResponse response, AiServiceTool... tools) {
        var request = new ScriptedModel(response)
                .requestBuilder(config.build(), profile)
                .methodKey("forecast")
                .staticToolResolver(() -> List.of(tools))
                .chatMemory(memory)
                .build();
        var result = (ToolLoopResult.Suspended) runner.run(request).join();
        return result.toolApprovalRequest();
    }

    private ToolLoopRequest.Builder createResumeRequestBuilder(ToolApprovalResponse response, ScriptedModel invoker) {
        return ToolLoopRequest.builder(config.build())
                .executionProfile(profile)
                .invocationContext(invoker.invocation)
                .methodKey("forecast")
                .modelInvoker(invoker)
                .staticToolResolver(() -> List.of(WEATHER))
                .chatMemory(memory)
                .parameters(PARAMETERS)
                .resume(response);
    }

    private void assertResumeFailure(ToolLoopRequest request, Kind kind) {
        assertThat(runner.run(request))
                .failsWithin(TIMEOUT)
                .withThrowableThat()
                .havingCause()
                .isInstanceOfSatisfying(
                        ToolApprovalStateException.class,
                        failure -> assertThat(failure.kind()).isEqualTo(kind));
    }
}
