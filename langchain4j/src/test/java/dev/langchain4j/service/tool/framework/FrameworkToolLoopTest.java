package dev.langchain4j.service.tool.framework;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.listener.ToolCallDecidedListener;
import dev.langchain4j.observability.api.listener.ToolCallEscalatedListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.guardrail.ToolGuardrailService.ToolKey;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.ToolServiceResult;
import dev.langchain4j.service.tool.policy.DecidedToolCall;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalDecision;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallApproverDecision;
import dev.langchain4j.service.tool.policy.ToolCallApproverRequest;
import dev.langchain4j.service.tool.policy.ToolCallApproverResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyUtils;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A framework that runs its own tool loop decides, runs and resumes rounds with the public steps of {@link ToolService},
 * with tools that it gives per invocation in a {@link ToolServiceContext} and never registers on the service.
 */
class FrameworkToolLoopTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private static final String MEMORY_ID = "conversation-1";

    private static final InvocationContext INVOCATION = InvocationContext.builder()
            .interfaceName("Assistant")
            .methodName("chat")
            .chatMemoryId(MEMORY_ID)
            .build();

    private static final ToolExecutionRequest LOOKUP_CALL = ToolExecutionRequest.builder()
            .id("1")
            .name("lookup")
            .arguments("{}")
            .build();

    private static final ToolExecutionRequest TRANSFER_CALL = ToolExecutionRequest.builder()
            .id("2")
            .name("transfer")
            .arguments("{\"to\":\"Bob\"}")
            .build();

    private final List<String> executedTools = new CopyOnWriteArrayList<>();

    private final CompletableFuture<Void> transferStarted = new CompletableFuture<>();

    private final List<String> route = new CopyOnWriteArrayList<>();

    private final AiServiceListenerRegistrar registrar = routeRegistrar();

    private AiServiceListenerRegistrar routeRegistrar() {
        AiServiceListenerRegistrar registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((ToolCallEscalatedListener) event ->
                route.add("escalated by " + event.escalatedBy() + " (" + event.approvalRequiredReason() + ")"));
        registrar.register((ToolCallDecidedListener) event ->
                route.add("decided " + event.outcome() + " by " + event.decidedBy()));
        return registrar;
    }

    @Test
    void the_configured_policy_is_returned_also_when_it_cannot_require_approval() {
        ToolService toolService = new ToolService();
        assertThat(toolService.toolCallPolicy()).isEmpty();

        ToolCallPolicy limit = ToolCallPolicy.limitCalls("transfer", 1);
        toolService.toolCallPolicy(limit);

        assertThat(toolService.toolCallPolicy()).containsSame(limit);
        assertThat(toolService.isToolApprovalEnabled()).isFalse();
    }

    @Test
    void a_tool_of_the_context_that_requires_approval_fails_the_round_when_tool_approval_is_not_enabled() {
        ToolService toolService = new ToolService();
        ToolServiceContext context = context(false, true);

        assertThat(toolService.isToolApprovalEnabled()).isFalse();
        ToolCallPolicy policy = toolService.toolCallPolicy(context).orElseThrow();
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);

        assertThatThrownBy(() -> decide(toolService, round, policy, context, TRANSFER_CALL))
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'transfer' requires approval");
    }

    @Test
    void a_framework_that_enables_tool_approval_can_suspend_for_a_tool_of_its_context() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolServiceContext context = context(false, true);

        assertThat(toolService.isToolApprovalEnabled()).isTrue();
        ToolCallPolicy policy = toolService.toolCallPolicy(context).orElseThrow();
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);

        List<ToolCallWithStatus> decided = decide(toolService, round, policy, context, LOOKUP_CALL, TRANSFER_CALL);

        assertThat(decided)
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.ALLOWED, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        assertThat(ToolService.toolApprovalRequest(decided, context)).isPresent();
        assertThat(executedTools).isEmpty();
    }

    @Test
    void the_approver_sees_a_call_a_guardrail_of_the_context_blocked_but_does_not_decide_about_it() {
        ToolService toolService = new ToolService();
        List<ToolCallApproverRequest> approverRequests = new CopyOnWriteArrayList<>();
        toolService.toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> {
            approverRequests.add(request);
            return ToolCallApproverDecision.approve();
        }));
        ToolServiceContext context = withGuardrailBlockingLookups(context(false, true));
        ToolCallPolicy policy = toolService.toolCallPolicy(context).orElseThrow();
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);

        List<ToolCallWithStatus> decided = decide(toolService, round, policy, context, LOOKUP_CALL, TRANSFER_CALL);

        assertThat(approverRequests).hasSize(1);
        assertThat(approverRequests.get(0).toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status, FrameworkToolLoopTest::toolResultTextOf)
                .containsExactly(
                        tuple("lookup", ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL, "Lookups are not possible here."),
                        tuple("transfer", ToolCallWithStatus.Status.APPROVAL_REQUIRED, null));
        assertThat(approverRequests.get(0).pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("transfer");
        assertThat(decided)
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL, ToolCallWithStatus.Status.APPROVED);
    }

    @Test
    void asynchronously_the_approver_sees_a_call_a_guardrail_of_the_context_blocked() {
        ToolService toolService = new ToolService();
        List<ToolCallApproverRequest> approverRequests = new CopyOnWriteArrayList<>();
        toolService.toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> {
            approverRequests.add(request);
            return ToolCallApproverDecision.reject("The approver said no.");
        }));
        ToolServiceContext context = withGuardrailBlockingLookups(context(false, true));
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);

        CompletableFuture<List<ToolCallWithStatus>> decided = toolService.decideRoundAsync(
                round,
                toolService.toolCallPolicy(context).orElseThrow(),
                AiMessage.from(List.of(LOOKUP_CALL, TRANSFER_CALL)),
                List.of(UserMessage.from("Look it up and send Bob the money")),
                context,
                INVOCATION,
                null);

        assertThat(decided)
                .succeedsWithin(TIMEOUT)
                .asInstanceOf(InstanceOfAssertFactories.list(ToolCallWithStatus.class))
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL, ToolCallWithStatus.Status.REJECTED);
        assertThat(approverRequests).hasSize(1);
        assertThat(approverRequests.get(0).toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
    }

    @Test
    void with_tool_approval_on_every_round_fails_when_the_context_has_no_method_key() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolServiceContext context = context(false, true).toBuilder().methodKey(null).build();

        for (int round = 1; round <= 2; round++) {
            assertThatThrownBy(() -> toolService.toolCallPolicy(context))
                    .isInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("no method key")
                    .hasMessageContaining("ToolServiceContext.Builder.methodKey(..)");
        }
        assertThat(executedTools).isEmpty();
    }

    @Test
    void with_tool_approval_on_an_asynchronous_round_fails_before_it_starts_when_the_context_has_no_method_key() {
        ToolService toolService = new ToolService();
        toolService.toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve()));
        ToolServiceContext context = context(false, true).toBuilder().methodKey(null).build();
        List<String> guardedCalls = new CopyOnWriteArrayList<>();

        // the asynchronous round of a framework starts as the blocking one: it gets the policy of the context first
        assertThatThrownBy(() -> {
                    ToolCallPolicy policy = toolService.toolCallPolicy(context).orElseThrow();
                    guardedCalls.add("decided");
                    toolService.decideRoundAsync(
                            toolService.startRound(context, INVOCATION, null),
                            policy,
                            AiMessage.from(List.of(LOOKUP_CALL, TRANSFER_CALL)),
                            List.of(UserMessage.from("Look it up and send Bob the money")),
                            context,
                            INVOCATION,
                            null);
                })
                .isInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("no method key");
        assertThat(guardedCalls).isEmpty();
        assertThat(executedTools).isEmpty();
    }

    @Test
    void without_tool_approval_a_context_without_a_method_key_is_fine() {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.limitCalls("transfer", 1));
        ToolServiceContext context = context(false, false).toBuilder().methodKey(null).build();

        assertThat(toolService.toolCallPolicy(context)).isPresent();
    }

    @Test
    void a_call_the_policy_denies_does_not_run() {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.forEachToolCall(
                (call, request) -> ToolCallPolicyDecision.deny("Transfers are not allowed.")));
        ToolServiceContext context = context(false, false);
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);
        decide(toolService, round, toolService.toolCallPolicy(context).orElseThrow(), context, TRANSFER_CALL);

        assertThat(round.isNotRun(0)).isTrue();
        assertThat(round.executeTool(0, TRANSFER_CALL, null, null).result().resultText())
                .isEqualTo("Transfers are not allowed.");
        assertThat(executedTools).isEmpty();
    }

    @Test
    void the_policy_of_a_context_is_the_policy_alone_and_the_round_asks_the_approver_after_it() {
        ToolService toolService = new ToolService();
        List<String> askedCalls = new CopyOnWriteArrayList<>();
        toolService.toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> {
            askedCalls.add(call.toolName());
            return ToolCallApproverDecision.approve();
        }));
        ToolServiceContext context = context(false, true);
        ToolCallPolicy policy = toolService.toolCallPolicy(context).orElseThrow();

        ToolCallPolicyRequest policyRequest = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(TRANSFER_CALL))
                .tools(context.tools().values())
                .aiMessage(AiMessage.from(TRANSFER_CALL))
                .messages(List.of())
                .invocationContext(INVOCATION)
                .build();
        assertThat(policy.decide(policyRequest).decisions()).containsExactly(ToolCallPolicyDecision.requireApproval());
        assertThat(askedCalls).isEmpty();

        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);
        List<ToolCallWithStatus> decided = decide(toolService, round, policy, context, LOOKUP_CALL, TRANSFER_CALL);

        assertThat(decided)
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.ALLOWED, ToolCallWithStatus.Status.APPROVED);
        assertThat(askedCalls).containsExactly("transfer");
        assertThat(round.isNotRun(1)).isFalse();
    }

    @Test
    void asynchronously_the_round_asks_the_approver_after_the_policy() {
        ToolService toolService = new ToolService();
        toolService.toolCallApprover(new ToolCallApprover() {
            @Override
            public ToolCallApproverResult decide(ToolCallApproverRequest request) {
                throw new UnsupportedOperationException("not used asynchronously");
            }

            @Override
            public CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
                return CompletableFuture.completedFuture(ToolCallApproverResult.from(request.pendingToolCalls().stream()
                        .map(call -> ToolCallApproverDecision.reject("The approver said no."))
                        .toList()));
            }
        });
        ToolServiceContext context = context(false, true);
        // a framework can also decide with a policy of its own: the approver is asked after it all the same
        ToolCallPolicy policy = ToolCallPolicy.requireApprovalFor("transfer");
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);

        CompletableFuture<List<ToolCallWithStatus>> decided = toolService.decideRoundAsync(
                round,
                policy,
                AiMessage.from(List.of(LOOKUP_CALL, TRANSFER_CALL)),
                List.of(UserMessage.from("Look it up and send Bob the money")),
                context,
                INVOCATION,
                null);

        assertThat(decided)
                .succeedsWithin(TIMEOUT)
                .asInstanceOf(InstanceOfAssertFactories.list(ToolCallWithStatus.class))
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.ALLOWED, ToolCallWithStatus.Status.REJECTED);
        assertThat(round.isNotRun(1)).isTrue();
    }

    @Test
    void a_call_the_application_rejects_does_not_run_and_an_approved_one_runs() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));
        ToolApprovalResponse response = request.decide(call -> ToolApprovalDecision.reject("The user said no."));

        ToolServiceContext resumeContext = context(false, true);
        ToolExecutionRound round = toolService.startRound(resumeContext, INVOCATION, null);
        toolService.applyApprovals(round, List.of(LOOKUP_CALL, TRANSFER_CALL), response, INVOCATION, null);

        assertThat(round.isNotRun(0)).isFalse();
        assertThat(round.isNotRun(1)).isTrue();
        assertThat(round.executeTool(0, LOOKUP_CALL, null, null).result().resultText())
                .isEqualTo("lookup done");
        assertThat(round.executeTool(1, TRANSFER_CALL, null, null).result().resultText())
                .isEqualTo("The user said no.");
        assertThat(executedTools).containsExactly("lookup");
    }

    @Test
    void an_allowed_call_whose_tool_changed_since_it_was_decided_does_not_run() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));

        // lookup was allowed without approval when the invocation suspended, but requires approval now
        ToolServiceContext resumeContext = context(true, true);
        ToolExecutionRound round = toolService.startRound(resumeContext, INVOCATION, null);
        toolService.applyApprovals(
                round, List.of(LOOKUP_CALL, TRANSFER_CALL), request.approveAll(), INVOCATION, null);

        assertThat(round.isNotRun(0)).isTrue();
        assertThat(round.isNotRun(1)).isFalse();
        assertThat(round.executeTool(0, LOOKUP_CALL, null, null).result().resultText())
                .contains("changed since the call was decided");
        round.executeTool(1, TRANSFER_CALL, null, null);
        assertThat(executedTools).containsExactly("transfer");
    }

    @Test
    void a_resume_starts_once_and_takes_the_suspension_off() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));
        ChatMemory chatMemory = suspendedConversation(request);
        ToolServiceContext resumeContext = context(false, true);

        ToolService.ResumeStart start = toolService.startResume(
                request.approveAll(), MEMORY_ID, chatMemory, messages -> resumeContext);

        assertThat(start.suspendedAiMessage().toolExecutionRequests()).containsExactly(LOOKUP_CALL, TRANSFER_CALL);
        assertThat(ToolApprovalMarker.suspendedRound(List.of(start.suspendedAiMessage()))).isEmpty();
        assertThat(start.messages()).isEqualTo(chatMemory.messages());
        assertThat(ToolApprovalMarker.suspendedRound(chatMemory.messages())).isEmpty();
        assertThat(start.toolServiceContext()).isSameAs(resumeContext);
        assertThatThrownBy(() -> toolService.startResume(
                        request.approveAll(), MEMORY_ID, chatMemory, messages -> resumeContext))
                .isInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Nothing to resume");
        assertThat(toolService.startResumeAsync(request.approveAll(), MEMORY_ID, chatMemory, messages -> resumeContext))
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(ToolApprovalStateException.class);
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void a_framework_can_delegate_the_round_after_claiming_the_suspension(boolean isAsync, boolean hasRecordedCalls) {
        var serviceContext = createFrameworkServiceContext();
        var request = suspend(serviceContext.toolService, context(false, true));
        var chatMemory = suspendedConversation(request);
        var response = request.approveAll();
        var events = new CopyOnWriteArrayList<ToolExecutionRequest>();
        registrar.register((ToolExecutedEventListener) event -> events.add(event.request()));
        var start = claimSuspension(serviceContext.toolService, response, chatMemory, isAsync);
        if (hasRecordedCalls) {
            ToolService.recordCallsOfTheTurn(
                    start.toolServiceContext(), ToolCallPolicyUtils.callsSinceTheUserMessage(start.messages()));
        }

        var result = resumeClaimedRound(serviceContext, response, chatMemory, start, isAsync);

        assertThat(result.finalResponse())
                .returns(AiMessage.from("Done"), ChatResponse::aiMessage);
        assertThat(executedTools).containsExactlyInAnyOrder("lookup", "transfer");
        assertThat(route).containsExactly("decided APPROVED by APPLICATION");
        assertThat(events).containsExactly(LOOKUP_CALL, TRANSFER_CALL);
        assertThat(start.toolServiceContext().callsOfTheTurn()).containsExactly(LOOKUP_CALL, TRANSFER_CALL);
        var messages = chatMemory.messages();
        assertThat(messages)
                .hasSize(5)
                .startsWith(UserMessage.from("Look it up and send Bob the money"), start.suspendedAiMessage())
                .endsWith(AiMessage.from("Done"))
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(tuple("1", "lookup done"), tuple("2", "transfer done"));
        assertThat(ToolApprovalMarker.suspendedRound(messages.subList(0, start.messages().size()))).isEmpty();
        assertThat(result.buildRepromptRequest(result.finalResponse(), start.messages()))
                .hasValueSatisfying(reprompt -> assertThat(reprompt.resume()).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_failed_claimed_resume_leaves_missing_results_to_the_framework(boolean isAsync) {
        var serviceContext = createFrameworkServiceContext();
        var request = suspend(serviceContext.toolService, context(false, true));
        var chatMemory = suspendedConversation(request);
        var response = request.approveAll();
        var start = claimSuspension(serviceContext.toolService, response, chatMemory, isAsync);
        var failure = new IllegalStateException("approval listener failed");
        registrar.shouldThrowExceptionOnEventError(true);
        registrar.register((ToolCallDecidedListener) event -> {
            throw failure;
        });

        assertThatThrownBy(() -> resumeClaimedRound(serviceContext, response, chatMemory, start, isAsync))
                .satisfies(thrown -> assertThat(isAsync ? thrown.getCause() : thrown)
                        .isSameAs(failure));
        assertThat(executedTools).isEmpty();
        assertThat(chatMemory.messages()).containsExactlyElementsOf(start.messages());
    }

    @Test
    void canceling_an_unclaimed_resume_before_dispatch_leaves_the_suspension_available() {
        var serviceContext = createFrameworkServiceContext();
        var tools = context(false, true);
        var request = suspend(serviceContext.toolService, tools);
        var chatMemory = suspendedConversation(request);
        var messages = List.copyOf(chatMemory.messages());
        var cancellation = new CompletableFuture<Void>();
        cancellation.cancel(false);

        var resume = serviceContext.toolService.resumeInferenceAndToolsLoopAsync(
                serviceContext,
                MEMORY_ID,
                (AiMessage) messages.get(messages.size() - 1),
                request.approveAll(),
                ChatRequestParameters.builder()
                        .build(),
                messages,
                chatMemory,
                INVOCATION,
                tools,
                cancellation);

        assertThat(resume)
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(CancellationException.class);
        assertThat(chatMemory.messages()).containsExactlyElementsOf(messages);
        assertThat(executedTools).isEmpty();
    }

    @Test
    void canceling_a_claimed_resume_before_dispatch_stores_each_result_once_without_running_tools() {
        var serviceContext = createFrameworkServiceContext();
        var request = suspend(serviceContext.toolService, context(false, true));
        var chatMemory = suspendedConversation(request);
        var response = request.approveAll();
        var start = claimSuspension(serviceContext.toolService, response, chatMemory, true);
        var cancellation = new CompletableFuture<Void>();
        cancellation.cancel(false);

        assertClaimedResumeIsCanceled(serviceContext, response, chatMemory, start, cancellation);

        Awaitility.await()
                .atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(chatMemory.messages())
                        .hasSize(4)
                        .startsWith(UserMessage.from("Look it up and send Bob the money"), start.suspendedAiMessage())
                        .filteredOn(ToolExecutionResultMessage.class::isInstance)
                        .map(ToolExecutionResultMessage.class::cast)
                        .allSatisfy(result -> assertThat(result.text())
                                .startsWith("The call was not completed"))
                        .extracting(ToolExecutionResultMessage::id)
                        .containsExactly("1", "2"));
        assertThat(executedTools).isEmpty();
        assertThat(route).isEmpty();
    }

    @Test
    void canceling_a_claimed_resume_during_the_approved_transfer_stores_each_result_once() {
        var serviceContext = createFrameworkServiceContext();
        // Finish lookup before the transfer starts and cancels the invocation.
        serviceContext.toolService.executeToolsConcurrently(Runnable::run);
        var request = suspend(serviceContext.toolService, context(false, true));
        var chatMemory = suspendedConversation(request);
        var response = request.approveAll();
        var start = claimSuspension(serviceContext.toolService, response, chatMemory, true);
        var cancellation = new CompletableFuture<Void>();
        transferStarted.thenRun(() -> cancellation.cancel(false));

        assertClaimedResumeIsCanceled(serviceContext, response, chatMemory, start, cancellation);

        Awaitility.await()
                .atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(chatMemory.messages())
                        .filteredOn(ToolExecutionResultMessage.class::isInstance)
                        .map(ToolExecutionResultMessage.class::cast)
                        .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                        .containsExactly(tuple("1", "lookup done"), tuple("2", "transfer done")));
        assertThat(executedTools).containsExactly("lookup", "transfer");
    }

    private static void assertClaimedResumeIsCanceled(
            AiServiceContext serviceContext,
            ToolApprovalResponse response,
            ChatMemory chatMemory,
            ToolService.ResumeStart start,
            CompletableFuture<?> cancellation) {
        var resume = serviceContext.toolService.resumeInferenceAndToolsLoopAsync(
                serviceContext,
                MEMORY_ID,
                start.suspendedAiMessage(),
                response,
                ChatRequestParameters.builder()
                        .build(),
                start.messages(),
                chatMemory,
                INVOCATION,
                start.toolServiceContext(),
                cancellation);

        assertThat(resume)
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(CancellationException.class);
    }

    private AiServiceContext createFrameworkServiceContext() {
        var serviceContext = AiServiceContext.create(FrameworkToolLoopTest.class);
        serviceContext.toolService.toolApprovalEnabled(true);
        serviceContext.eventListenerRegistrar = registrar;
        serviceContext.chatModel = MockChatModel.thatResponds("Done");
        return serviceContext;
    }

    private ToolService.ResumeStart claimSuspension(
            ToolService service, ToolApprovalResponse response, ChatMemory chatMemory, boolean isAsync) {
        if (isAsync) {
            return service
                    .startResumeAsync(response, MEMORY_ID, chatMemory, messages -> context(false, true))
                    .join();
        } else {
            return service.startResume(response, MEMORY_ID, chatMemory, messages -> context(false, true));
        }
    }

    private static ToolServiceResult resumeClaimedRound(
            AiServiceContext serviceContext,
            ToolApprovalResponse response,
            ChatMemory chatMemory,
            ToolService.ResumeStart start,
            boolean isAsync) {
        var parameters = ChatRequestParameters.builder()
                .build();
        if (isAsync) {
            return serviceContext.toolService
                    .resumeInferenceAndToolsLoopAsync(
                            serviceContext,
                            MEMORY_ID,
                            start.suspendedAiMessage(),
                            response,
                            parameters,
                            start.messages(),
                            chatMemory,
                            INVOCATION,
                            start.toolServiceContext(),
                            new CompletableFuture<>())
                    .join();
        } else {
            return serviceContext.toolService.resumeInferenceAndToolsLoop(
                    serviceContext,
                    MEMORY_ID,
                    start.suspendedAiMessage(),
                    response,
                    parameters,
                    start.messages(),
                    chatMemory,
                    INVOCATION,
                    start.toolServiceContext(),
                    serviceContext.chatModel::chat);
        }
    }

    @Test
    void the_function_gets_the_conversation_with_the_suspension() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));
        ChatMemory chatMemory = suspendedConversation(request);
        List<List<ChatMessage>> seen = new CopyOnWriteArrayList<>();

        toolService.startResume(request.approveAll(), MEMORY_ID, chatMemory, messages -> {
            seen.add(messages);
            return context(false, true);
        });

        assertThat(seen).hasSize(1);
        assertThat(ToolApprovalMarker.suspendedRound(seen.get(0))).contains(request);
    }

    @Test
    void of_two_resumes_at_the_same_time_only_one_starts() throws Exception {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));
        ChatMemory chatMemory = suspendedConversation(request);
        CountDownLatch insideFirst = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<ToolService.ResumeStart> first =
                    executor.submit(() -> toolService.startResume(request.approveAll(), MEMORY_ID, chatMemory, messages -> {
                        insideFirst.countDown();
                        await(releaseFirst);
                        return context(false, true);
                    }));
            assertThat(insideFirst.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> toolService.startResume(
                            request.approveAll(), MEMORY_ID, chatMemory, messages -> context(false, true)))
                    .isInstanceOf(ToolApprovalStateException.class)
                    .hasMessageContaining("Another resume");
            releaseFirst.countDown();

            assertThat(first.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).suspendedAiMessage()).isNotNull();
            assertThat(ToolApprovalMarker.suspendedRound(chatMemory.messages())).isEmpty();
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void of_two_asynchronous_resumes_at_the_same_time_only_one_starts() throws Exception {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));
        ChatMemory chatMemory = suspendedConversation(request);
        CountDownLatch insideFirst = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<CompletableFuture<ToolService.ResumeStart>> first = executor.submit(
                    () -> toolService.startResumeAsync(request.approveAll(), MEMORY_ID, chatMemory, messages -> {
                        insideFirst.countDown();
                        await(releaseFirst);
                        return context(false, true);
                    }));
            assertThat(insideFirst.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();

            assertThat(toolService.startResumeAsync(
                            request.approveAll(), MEMORY_ID, chatMemory, messages -> context(false, true)))
                    .failsWithin(TIMEOUT)
                    .withThrowableOfType(ExecutionException.class)
                    .withCauseInstanceOf(ToolApprovalStateException.class)
                    .withMessageContaining("Another resume");
            releaseFirst.countDown();

            assertThat(first.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS))
                    .succeedsWithin(TIMEOUT)
                    .satisfies(start -> assertThat(start.suspendedAiMessage()).isNotNull());
            assertThat(ToolApprovalMarker.suspendedRound(chatMemory.messages())).isEmpty();
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void a_canceled_asynchronous_resume_releases_its_claim() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));
        CompletableFuture<List<ChatMessage>> heldRead = new CompletableFuture<>();
        AtomicBoolean holdReads = new AtomicBoolean(true);
        ChatMemory chatMemory = suspendedConversation(request, new InMemoryChatMemoryStore() {
            @Override
            public CompletableFuture<List<ChatMessage>> getMessagesAsync(Object memoryId) {
                return holdReads.get() ? heldRead : super.getMessagesAsync(memoryId);
            }
        });

        CompletableFuture<ToolService.ResumeStart> canceled = toolService.startResumeAsync(
                request.approveAll(), MEMORY_ID, chatMemory, messages -> context(false, true));
        canceled.cancel(false);
        holdReads.set(false);
        heldRead.completeExceptionally(new IllegalStateException("store unavailable"));

        assertThat(ToolApprovalMarker.suspendedRound(chatMemory.messages())).contains(request);
        assertThat(toolService.startResumeAsync(
                        request.approveAll(), MEMORY_ID, chatMemory, messages -> context(false, true)))
                .succeedsWithin(TIMEOUT);
        assertThat(ToolApprovalMarker.suspendedRound(chatMemory.messages())).isEmpty();
    }

    @Test
    void a_failure_before_the_suspension_is_taken_off_keeps_it_and_releases_the_claim() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));
        ChatMemory chatMemory = suspendedConversation(request);

        assertThatThrownBy(() -> toolService.startResume(request.approveAll(), MEMORY_ID, chatMemory, messages -> {
                    throw new IllegalStateException("no tools");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("no tools");
        assertThat(toolService.startResumeAsync(request.approveAll(), MEMORY_ID, chatMemory, messages -> {
                    throw new IllegalStateException("no tools either");
                }))
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalStateException.class)
                .withMessageContaining("no tools either");

        assertThat(ToolApprovalMarker.suspendedRound(chatMemory.messages())).contains(request);
        assertThat(toolService.startResumeAsync(
                        request.approveAll(), MEMORY_ID, chatMemory, messages -> context(false, true)))
                .succeedsWithin(TIMEOUT);
        assertThat(ToolApprovalMarker.suspendedRound(chatMemory.messages())).isEmpty();
    }

    @Test
    void a_response_to_another_round_does_not_start_and_keeps_the_suspension() {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolApprovalRequest request = suspend(toolService, context(false, true));
        ToolApprovalRequest other = suspend(toolService, context(false, true));
        ChatMemory chatMemory = suspendedConversation(request);

        assertThatThrownBy(() -> toolService.startResume(
                        other.approveAll(), MEMORY_ID, chatMemory, messages -> context(false, true)))
                .isInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining(MEMORY_ID);
        assertThat(ToolApprovalMarker.suspendedRound(chatMemory.messages())).contains(request);
    }

    @Test
    void the_asynchronous_start_fails_its_future_instead_of_throwing() {
        ToolService toolService = new ToolService();

        assertThat(toolService.startResumeAsync(
                        null, MEMORY_ID, MessageWindowChatMemory.withMaxMessages(10), messages -> context(false, true)))
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void an_allowed_call_reports_only_its_final_decision(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()));
        ToolServiceContext context = context(false, false);

        decideRoute(async, toolService, context, LOOKUP_CALL);

        assertThat(route).containsExactly("decided ALLOWED by POLICY");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_denied_call_reports_only_its_final_decision(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(
                ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.deny("No lookups.")));
        ToolServiceContext context = context(false, false);

        decideRoute(async, toolService, context, LOOKUP_CALL);

        assertThat(route).containsExactly("decided DENIED by POLICY");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_call_the_policy_requires_approval_for_and_the_approver_approves_reports_the_whole_route(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.requireApprovalFor("transfer"));
        toolService.toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve()));
        ToolServiceContext context = context(false, false);

        decideRoute(async, toolService, context, TRANSFER_CALL);

        assertThat(route).containsExactly("escalated by POLICY (null)", "decided APPROVED by APPROVER");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_call_the_policy_requires_approval_for_and_the_approver_rejects_reports_the_whole_route(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.forEachToolCall(
                (call, request) -> ToolCallPolicyDecision.requireApproval("A payment.")));
        toolService.toolCallApprover(
                ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.reject("No.")));
        ToolServiceContext context = context(false, false);

        decideRoute(async, toolService, context, TRANSFER_CALL);

        assertThat(route).containsExactly("escalated by POLICY (A payment.)", "decided REJECTED by APPROVER");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_call_the_approver_escalates_reports_the_whole_route_until_the_application_approves(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.forEachToolCall(
                (call, request) -> ToolCallPolicyDecision.requireApproval("A payment.")));
        toolService.toolCallApprover(ToolCallApprover.forEachToolCall(
                (call, request) -> ToolCallApproverDecision.escalate("Large amount")));
        ToolServiceContext context = context(false, false);

        ToolApprovalRequest request = ToolService.toolApprovalRequest(
                        decideRoute(async, toolService, context, TRANSFER_CALL), context)
                .orElseThrow();

        assertThat(route).containsExactly("escalated by POLICY (A payment.)", "escalated by APPROVER (Large amount)");

        ToolExecutionRound resumed = toolService.startRound(context, INVOCATION, null);
        toolService.applyApprovals(resumed, List.of(TRANSFER_CALL), request.approveAll(), INVOCATION, registrar);

        assertThat(route)
                .containsExactly(
                        "escalated by POLICY (A payment.)",
                        "escalated by APPROVER (Large amount)",
                        "decided APPROVED by APPLICATION");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_call_the_approver_escalates_reports_the_whole_route_until_the_application_rejects(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.forEachToolCall(
                (call, request) -> ToolCallPolicyDecision.requireApproval("A payment.")));
        toolService.toolCallApprover(
                ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.escalate()));
        ToolServiceContext context = context(false, false);

        ToolApprovalRequest request = ToolService.toolApprovalRequest(
                        decideRoute(async, toolService, context, TRANSFER_CALL), context)
                .orElseThrow();
        ToolExecutionRound resumed = toolService.startRound(context, INVOCATION, null);
        toolService.applyApprovals(resumed, List.of(TRANSFER_CALL), request.rejectAll("No."), INVOCATION, registrar);

        assertThat(route)
                .containsExactly(
                        "escalated by POLICY (A payment.)",
                        "escalated by APPROVER (null)",
                        "decided REJECTED by APPLICATION");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_tool_that_requires_approval_without_a_policy_reports_the_requirement_then_the_application(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolApprovalEnabled(true);
        ToolServiceContext context = context(false, true);

        ToolApprovalRequest request = ToolService.toolApprovalRequest(
                        decideRoute(async, toolService, context, TRANSFER_CALL), context)
                .orElseThrow();

        assertThat(route).containsExactly("escalated by POLICY (null)");

        ToolExecutionRound resumed = toolService.startRound(context, INVOCATION, null);
        toolService.applyApprovals(resumed, List.of(TRANSFER_CALL), request.approveAll(), INVOCATION, registrar);

        assertThat(route).containsExactly("escalated by POLICY (null)", "decided APPROVED by APPLICATION");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_call_only_the_application_decides_is_seen_by_the_approver_but_not_decided_by_it(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.strictest(
                ToolCallPolicy.requireApprovalFor("transfer"),
                ToolCallPolicy.forEachToolCall((call, request) -> call.toolName().equals("lookup")
                        ? ToolCallPolicyDecision.requireApplicationApproval("Only the owner looks up")
                        : ToolCallPolicyDecision.allow())));
        List<ToolCallApproverRequest> approverRequests = new CopyOnWriteArrayList<>();
        toolService.toolCallApprover(new ToolCallApprover() {
            @Override
            public ToolCallApproverResult decide(ToolCallApproverRequest request) {
                approverRequests.add(request);
                return ToolCallApproverResult.from(request.pendingToolCalls().stream()
                        .map(call -> ToolCallApproverDecision.approve())
                        .toList());
            }

            @Override
            public CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
                return CompletableFuture.completedFuture(decide(request));
            }
        });
        ToolServiceContext context = context(false, false);

        List<ToolCallWithStatus> decided = decideRoute(async, toolService, context, LOOKUP_CALL, TRANSFER_CALL);

        assertThat(approverRequests).hasSize(1);
        assertThat(approverRequests.get(0).toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status, FrameworkToolLoopTest::approvalRequiredReasonOf)
                .containsExactly(
                        tuple("lookup", ToolCallWithStatus.Status.APPROVAL_REQUIRED, "Only the owner looks up"),
                        tuple("transfer", ToolCallWithStatus.Status.APPROVAL_REQUIRED, null));
        assertThat(approverRequests.get(0).pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("transfer");
        assertThat(decided)
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status, FrameworkToolLoopTest::approvalRequiredReasonOf)
                .containsExactly(
                        tuple("lookup", ToolCallWithStatus.Status.APPROVAL_REQUIRED, "Only the owner looks up"),
                        tuple("transfer", ToolCallWithStatus.Status.APPROVED, null));
        assertThat(route)
                .containsExactly(
                        "escalated by POLICY (Only the owner looks up)",
                        "escalated by POLICY (null)",
                        "decided APPROVED by APPROVER");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void when_only_the_application_decides_the_approver_is_not_asked(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.requireApplicationApprovalFor("transfer"));
        List<ToolCallApproverRequest> approverRequests = new CopyOnWriteArrayList<>();
        toolService.toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> {
            approverRequests.add(request);
            return ToolCallApproverDecision.approve();
        }));
        ToolServiceContext context = context(false, false);

        List<ToolCallWithStatus> decided = decideRoute(async, toolService, context, TRANSFER_CALL);

        assertThat(approverRequests).isEmpty();
        assertThat(decided)
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        assertThat(route).containsExactly("escalated by POLICY (null)");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void without_an_approver_a_call_only_the_application_decides_waits_like_a_required_approval(boolean async) {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.requireApplicationApprovalFor("transfer"));
        ToolServiceContext context = context(false, false);

        List<ToolCallWithStatus> decided = decideRoute(async, toolService, context, LOOKUP_CALL, TRANSFER_CALL);

        assertThat(decided)
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.ALLOWED, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        assertThat(route).containsExactly("decided ALLOWED by POLICY", "escalated by POLICY (null)");
    }

    /**
     * Decides a round the blocking or the asynchronous way, with the effective policy of the context, and reports the
     * escalated and decided events of the calls in {@link #route}.
     */
    private List<ToolCallWithStatus> decideRoute(
            boolean async, ToolService toolService, ToolServiceContext context, ToolExecutionRequest... calls) {
        ToolCallPolicy policy = toolService.toolCallPolicy(context).orElseThrow();
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);
        if (!async) {
            return toolService.decideRound(
                    round, policy, AiMessage.from(List.of(calls)), List.of(UserMessage.from("Pay")), context, INVOCATION, registrar);
        }
        CompletableFuture<List<ToolCallWithStatus>> decided = toolService.decideRoundAsync(
                round, policy, AiMessage.from(List.of(calls)), List.of(UserMessage.from("Pay")), context, INVOCATION, registrar);
        assertThat(decided).succeedsWithin(TIMEOUT);
        return decided.join();
    }

    private static ChatMemory suspendedConversation(ToolApprovalRequest request) {
        return suspendedConversation(request, new InMemoryChatMemoryStore());
    }

    private static ChatMemory suspendedConversation(ToolApprovalRequest request, ChatMemoryStore store) {
        ChatMemory chatMemory = MessageWindowChatMemory.builder()
                .id(MEMORY_ID)
                .maxMessages(10)
                .chatMemoryStore(store)
                .build();
        chatMemory.add(UserMessage.from("Look it up and send Bob the money"));
        chatMemory.add(ToolApprovalMarker.mark(AiMessage.from(List.of(LOOKUP_CALL, TRANSFER_CALL)), request));
        return chatMemory;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                throw new IllegalStateException("The test did not release the first resume");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private ToolApprovalRequest suspend(ToolService toolService, ToolServiceContext context) {
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);
        List<ToolCallWithStatus> decided = decide(
                toolService, round, toolService.toolCallPolicy(context).orElseThrow(), context, LOOKUP_CALL, TRANSFER_CALL);
        return ToolService.toolApprovalRequest(decided, context).orElseThrow();
    }

    private static List<ToolCallWithStatus> decide(
            ToolService toolService,
            ToolExecutionRound round,
            ToolCallPolicy policy,
            ToolServiceContext context,
            ToolExecutionRequest... calls) {
        return toolService.decideRound(
                round,
                policy,
                AiMessage.from(List.of(calls)),
                List.of(UserMessage.from("Look it up and send Bob the money")),
                context,
                INVOCATION,
                null);
    }

    /**
     * The context with a tool input guardrail that blocks every call of the lookup tool, as a framework can set one.
     */
    private static ToolServiceContext withGuardrailBlockingLookups(ToolServiceContext context) {
        ToolInputGuardrail noLookups = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                return request.toolName().equals("lookup") ? failure("Lookups are not possible here.") : success();
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
        ToolGuardrailService guardrails = ToolGuardrailService.builder(FrameworkToolLoopTest.class)
                .inputGuardrails(noLookups)
                .build();
        Map<String, ToolKey> keys = new LinkedHashMap<>();
        context.tools().forEach((name, tool) -> keys.put(name, guardrails.bind(tool)));
        return context.toBuilder()
                .toolGuardrailService(guardrails)
                .toolGuardrailKeys(keys)
                .build();
    }

    /**
     * The tools a framework gives one invocation, without registering them on the {@link ToolService}.
     */
    private ToolServiceContext context(boolean lookupRequiresApproval, boolean transferRequiresApproval) {
        Map<String, AiServiceTool> tools = new LinkedHashMap<>();
        tools.put("lookup", tool("lookup", lookupRequiresApproval));
        tools.put("transfer", tool("transfer", transferRequiresApproval));
        Map<String, ToolExecutor> executors = new LinkedHashMap<>();
        tools.forEach((name, tool) -> executors.put(name, tool.toolExecutor()));
        return ToolServiceContext.builder()
                .effectiveTools(tools.values().stream()
                        .map(AiServiceTool::toolSpecification)
                        .toList())
                .toolExecutors(executors)
                .tools(tools)
                .methodKey("Assistant#chat")
                .build();
    }

    private AiServiceTool tool(String name, boolean requiresApproval) {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name(name).build())
                .toolExecutor(executor(name))
                .requiresApproval(requiresApproval)
                .build();
    }

    private ToolExecutor executor(String name) {
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                executedTools.add(name);
                return name + " done";
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                executedTools.add(name);
                if (TRANSFER_CALL.equals(request)) {
                    transferStarted.complete(null);
                }
                return CompletableFuture.completedFuture(
                        ToolExecutionResult.builder().resultText(name + " done").build());
            }
        };
    }

    private static String toolResultTextOf(ToolCallWithStatus call) {
        return call instanceof DecidedToolCall decided ? decided.toolResultText() : null;
    }

    private static String approvalRequiredReasonOf(ToolCallWithStatus call) {
        return call instanceof PendingToolCall pending ? pending.approvalRequiredReason() : null;
    }
}
