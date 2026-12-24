package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE;
import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.ALLOWED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.APPROVAL_REQUIRED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.listener.ToolCallDecidedListener;
import dev.langchain4j.observability.api.listener.ToolCallEscalatedListener;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedApprover;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolCallApproverDecision;
import dev.langchain4j.service.tool.policy.ToolCallApproverResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequests;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicyUtils;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopPolicyTest {

    @Parameter
    ToolLoopExecutionProfile profile;

    private final ToolLoopRunner runner = ToolLoopRunner.instance();
    private final MessageWindowChatMemory memory = createMemoryWithUserMessage();
    private final List<String> events = new ArrayList<>();
    private final AiServiceListenerRegistrar registrar = AiServiceListenerRegistrar.newInstance();
    private final ToolLoopConfig.Builder config = ToolLoopConfig.builder().eventListenerRegistrar(registrar);
    private final ChatResponse first = responseWithToolCalls(toolCall("1", "weather"));

    @BeforeEach
    void registerToolPolicyListeners() {
        registrar.register((ToolCallDecidedListener) event -> events.add("decided"));
        registrar.register((ToolCallEscalatedListener) event -> events.add("escalated"));
    }

    @Test
    void gatekeepers_and_decisions_precede_storage_and_notification_runs_before_the_approved_call() {
        var response = responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather"));
        var model = new ScriptedModel(response, ANSWER);
        var weather = scriptedTool("weather", (call, id) -> {
            events.add("execute %s".formatted(call.id()));
            return "rain";
        });
        config.gatekeepers(List.of(new ToolRoundGatekeeper() {
                    @Override
                    public ToolCallResponseVerdict decideOnResponse(ToolCallResponse input) {
                        events.add("gatekeeper");
                        return ToolCallResponseVerdict.proceed();
                    }
                }))
                .toolCallPolicy((ScriptedPolicy) input -> {
                    assertThat(input.messages()).containsExactly(USER);
                    assertThat(input.aiMessage()).isSameAs(response.aiMessage());
                    events.add("policy");
                    return ToolCallPolicyResult.from(
                            ToolCallPolicyDecision.requireApproval(), ToolCallPolicyDecision.deny("denied"));
                })
                .toolCallApprover((ScriptedApprover) input -> {
                    assertThat(memory.messages()).containsExactly(USER);
                    assertThat(input.pendingToolCalls()).hasSize(1);
                    events.add("approver");
                    return ToolCallApproverResult.from(ToolCallApproverDecision.approve());
                });
        var request = model.requestBuilder(config.build(), profile)
                .methodKey("forecast")
                .staticToolResolver(() -> List.of(weather))
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse received) {
                        assertThat(received).isSameAs(response);
                        assertThat(memory.messages()).containsExactly(USER, response.aiMessage());
                        events.add("intermediate");
                    }
                })
                .build();

        var result = runner.run(request).join();

        assertThat(events)
                .containsExactly(
                        "gatekeeper",
                        "policy",
                        "approver",
                        "escalated",
                        "decided",
                        "decided",
                        "intermediate",
                        "execute 1");
        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
        assertThat(memory.messages())
                .endsWith(ANSWER.aiMessage())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::text)
                .containsExactly("rain", "denied");
    }

    @Test
    void a_suspension_notifies_after_storing_the_mark_and_runs_no_call_of_the_pending_round() {
        var pending = responseWithToolCalls(toolCall("2", "weather"), toolCall("3", "publish"));
        var model = new ScriptedModel(first, pending);
        var weather = scriptedTool("weather", (call, id) -> {
            events.add("execute %s".formatted(call.id()));
            return "rain";
        });
        var publish = scriptedTool("publish", (call, id) -> {
                    throw new AssertionError("Pending calls must not run");
                })
                .toBuilder()
                .requiresApproval(true)
                .returnBehavior(IMMEDIATE)
                .build();
        config.toolApprovalEnabled(true);
        var request = model.requestBuilder(config.build(), profile)
                .methodKey("forecast")
                .chatMemory(memory)
                .staticToolResolver(() -> List.of(weather, publish))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse response) {
                        if (response == first) {
                            events.add("first");
                        } else {
                            assertThat(response).isSameAs(pending);
                            assertThat(ToolApprovalMarker.suspendedRound(memory.messages()))
                                    .isPresent();
                            events.add("suspended");
                        }
                    }
                })
                .build();

        var result = (ToolLoopResult.Suspended) runner.run(request).join();

        assertThat(events).containsExactly("decided", "first", "execute 1", "decided", "escalated", "suspended");
        assertThat(result)
                .returns(pending, ToolLoopResult.Suspended::suspendedResponse)
                .returns(List.of(first), ToolLoopResult::intermediateResponses)
                .returns(Optional.of(new TokenUsage(4, 6)), ToolLoopResult::aggregateTokenUsage)
                .returns(Optional.of(model.requests.get(1)), ToolLoopResult::lastChatRequest)
                .returns(IMMEDIATE, ending -> ending.returnBehavior("publish"))
                .returns(List.of(), ToolLoopResult.Suspended::messages);
        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
        assertThat(RunnerResult.initialToolsOf(result.toBuilder().build()))
                .containsSame(RunnerResult.initialToolsOf(result).orElseThrow());
        var approval = result.toolApprovalRequest();
        assertThat(approval.suspendedMethodKey()).isEqualTo("forecast");
        assertThat(approval.toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ALLOWED, APPROVAL_REQUIRED);
        assertThat(memory.messages())
                .hasSize(4)
                .startsWith(USER, first.aiMessage())
                .endsWith(ToolApprovalMarker.mark(pending.aiMessage(), approval));
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).contains(approval);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void an_unknown_call_can_suspend_with_or_without_an_empty_provider(boolean hasProvider) {
        var model = new ScriptedModel(first);
        config.toolCallPolicy(ToolCallPolicy.requireApprovalForAll());
        var builder = model.requestBuilder(config.build(), profile)
                .staticToolResolver(List::of)
                .chatMemory(memory)
                .methodKey("forecast");
        if (hasProvider) {
            builder.dynamicToolProviders(List.of(input -> new ToolProviderResult(List.of())));
        }

        var result = (ToolLoopResult.Suspended) runner.run(builder.build()).join();

        assertThat(result.toolApprovalRequest().suspendedMethodKey()).isEqualTo("forecast");
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).contains(result.toolApprovalRequest());
        assertThat(result.toolExecutions()).isEmpty();
    }

    @Test
    void approval_without_tools_retains_the_user_message_and_retrieved_texts_for_policy_review() {
        var model = new ScriptedModel(first);
        var original = UserMessage.from("Should I take an umbrella?");
        var documents = List.of("Rain is likely");
        var template = ToolCallPolicyUtils.DEFAULT_RETRIEVED_CONTENT_TEMPLATE;
        var reviewed = new ArrayList<UserMessage>();
        config.toolCallPolicy((ScriptedPolicy) input -> {
            var conversation = ToolCallPolicyUtils.conversationForReview(input, message -> true, 30, 2000, template);
            reviewed.add(UserMessage.findLast(conversation).orElseThrow());
            return ToolCallPolicyResult.from(ToolCallPolicyDecision.requireApproval());
        });
        var request = model.requestBuilder(config.build(), profile)
                .staticToolResolver(List::of)
                .methodKey("forecast")
                .userMessageForReview(original)
                .retrievedTextsForReview(documents)
                .build();

        var result = runner.run(request).join();

        assertThat(result).isInstanceOf(ToolLoopResult.Suspended.class);
        assertThat(reviewed)
                .containsExactly(ToolCallPolicyRequests.userMessageForReview(original, documents, template));
    }

    @Test
    @SuppressWarnings("removal")
    void a_reprompt_shares_the_call_limit_when_a_framework_supplies_the_empty_context() {
        var settings = config.toolCallPolicy(ToolCallPolicy.limitCalls("weather", 1, "limit reached"))
                .unknownToolHandler(call -> ToolExecutionResultMessage.from(call, "unknown"))
                .build();
        var model = new ScriptedModel(ANSWER, ANSWER);
        var builder = model.requestBuilder(settings, profile)
                .firstRequest(null)
                .firstResponse(first)
                .messages(List.of(USER))
                .staticToolResolver(null);
        var request = ToolLoopContexts.withPreparedTools(builder, ToolServiceContext.Empty.INSTANCE, null)
                .build();

        var original = runner.run(request).join();
        var retry = ToolLoopContexts.withoutBridgeInputs(request)
                .firstResponse(responseWithToolCalls(toolCall("2", "weather")))
                .reusingToolsOf(original)
                .build();
        var result = runner.run(retry).join();

        assertThat(original.toolExecutions()).extracting(ToolExecution::result).containsExactly("unknown");
        assertThat(result.toolExecutions()).isEmpty();
        assertThat(model.requests)
                .last()
                .satisfies(input -> assertThat(input.messages())
                        .last()
                        .isInstanceOfSatisfying(
                                ToolExecutionResultMessage.class,
                                message -> assertThat(message.text()).isEqualTo("limit reached")));
    }

    @Test
    @SuppressWarnings("removal")
    void reprompts_of_a_cached_answer_share_the_call_limit_with_an_empty_prepared_context() {
        var settings = config.toolCallPolicy(ToolCallPolicy.limitCalls("weather", 1, "limit reached"))
                .unknownToolHandler(call -> ToolExecutionResultMessage.from(call, "unknown"))
                .build();
        var model = new ScriptedModel(ANSWER, ANSWER);
        var builder = model.requestBuilder(settings, profile).staticToolResolver(null);
        var prepared = ToolLoopContexts.withPreparedTools(builder, ToolServiceContext.Empty.INSTANCE, null);
        var request = ToolLoopContexts.withStreamingOptions(prepared).build();
        var cached = ToolLoopResult.Completed.builder().finalResponse(ANSWER).build();
        var source = ToolLoopContexts.streamingRepromptSource(request, cached, List.of(USER));
        var retry = ToolLoopContexts.withoutBridgeInputs(request)
                .firstRequest(null)
                .firstResponse(first)
                .messages(List.of(USER))
                .reusingToolsOf(source)
                .build();
        var secondRetry = retry.toBuilder()
                .firstResponse(responseWithToolCalls(toolCall("2", "weather")))
                .build();

        assertThat(runner.run(retry).join().toolExecutions())
                .extracting(ToolExecution::result)
                .containsExactly("unknown");
        assertThat(runner.run(secondRetry).join().toolExecutions()).isEmpty();
    }

    @Test
    void reprompts_share_the_tool_call_policy_count_but_a_new_invocation_starts_fresh() {
        var settings = config.toolCallPolicy(ToolCallPolicy.limitCalls("weather", 1, "limit reached"))
                .build();
        var model = new ScriptedModel(first, ANSWER, ANSWER);
        var request =
                model.requestBuilder(settings, profile).methodKey("forecast").build();
        var original = (ToolLoopResult.Completed) runner.run(request).join();
        assertThat(original.toolExecutions()).hasSize(1);
        var retry = request.toBuilder()
                .firstRequest(null)
                .firstResponse(responseWithToolCalls(toolCall("2", "weather")))
                .messages(List.of(USER))
                .staticToolResolver(null)
                .reusingToolsOf(original.toBuilder().build())
                .build();
        assertThat(runner.run(retry).join().toolExecutions()).isEmpty();
        assertThat(model.requests)
                .hasSize(3)
                .last()
                .satisfies(input -> assertThat(input.messages())
                        .last()
                        .isInstanceOfSatisfying(
                                ToolExecutionResultMessage.class,
                                message -> assertThat(message.text()).isEqualTo("limit reached")));
        var fresh = new ScriptedModel(first, ANSWER)
                .requestBuilder(settings, profile)
                .methodKey("forecast")
                .build();
        assertThat(runner.run(fresh).join().toolExecutions()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void approval_without_tools_keeps_counting_unknown_calls_after_memory_evicts_them(boolean hasEmptyProvider) {
        var second = responseWithToolCalls(toolCall("2", "weather"));
        var model = new ScriptedModel(first, second, responseWithToolCalls(toolCall("3", "weather")), ANSWER);
        var window = MessageWindowChatMemory.withMaxMessages(2);
        window.add(USER);
        config.toolApprovalEnabled(true)
                .toolCallPolicy(ToolCallPolicy.limitCalls("weather", 2, "limit reached"))
                .unknownToolHandler(call -> ToolExecutionResultMessage.from(call, "unknown"));
        var builder = model.requestBuilder(config.build(), profile)
                .staticToolResolver(List::of)
                .methodKey("forecast")
                .chatMemory(window);
        if (hasEmptyProvider) {
            builder.dynamicToolProviders(List.of(input -> new ToolProviderResult(List.of())));
        }

        var result = runner.run(builder.build()).join();

        assertThat(result.toolExecutions()).extracting(ToolExecution::result).containsExactly("unknown", "unknown");
        assertThat(model.requests.get(2).messages())
                .startsWith(second.aiMessage())
                .doesNotContain(first.aiMessage());
        assertThat(model.requests.get(3).messages())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message.text()).isEqualTo("limit reached"));
    }

    @Test
    void an_escalation_without_memory_returns_the_marked_history_and_the_original_response() {
        var model = new ScriptedModel();
        config.toolCallPolicy(ToolCallPolicy.requireApprovalForAll()).toolCallApprover((ScriptedApprover)
                input -> ToolCallApproverResult.from(ToolCallApproverDecision.escalate()));
        var request = model.requestBuilder(config.build(), profile)
                .firstRequest(null)
                .firstResponse(first)
                .messages(List.of(USER))
                .methodKey("forecast")
                .build();

        var result = (ToolLoopResult.Suspended) runner.run(request).join();

        assertThat(result)
                .returns(first, ToolLoopResult.Suspended::suspendedResponse)
                .returns(Optional.empty(), ToolLoopResult::lastChatRequest)
                .returns(List.of(), ToolLoopResult::intermediateResponses)
                .returns(List.of(), ToolLoopResult::toolExecutions);
        assertThat(result.messages())
                .containsExactly(USER, ToolApprovalMarker.mark(first.aiMessage(), result.toolApprovalRequest()));
        assertThat(model.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void a_failed_decision_neither_stores_the_response_nor_notifies_or_executes(boolean failPolicy) {
        var model = new ScriptedModel(first);
        var failure = new IllegalArgumentException("unavailable");
        config.toolCallPolicy((ScriptedPolicy) input -> {
                    if (failPolicy) {
                        throw failure;
                    }
                    return ToolCallPolicyResult.from(ToolCallPolicyDecision.requireApproval());
                })
                .toolCallApprover((ScriptedApprover) input -> {
                    throw failure;
                });
        var request = model.requestBuilder(config.build(), profile)
                .methodKey("forecast")
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse response) {
                        events.add("intermediate");
                    }

                    @Override
                    public void onToolExecuted(ToolExecution execution) {
                        events.add("executed");
                    }
                })
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);
        assertThat(events).isEmpty();
        assertThat(memory.messages()).containsExactly(USER);
        assertThat(model.requests).hasSize(1);
    }
}
