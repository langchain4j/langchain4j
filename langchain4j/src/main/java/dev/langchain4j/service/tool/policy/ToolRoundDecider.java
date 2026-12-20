package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.event.ToolCallEscalatedEvent;
import dev.langchain4j.service.guardrail.GuardedToolInput;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException.Kind;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Decides about the calls of a round of tool calls of an AI Service before any of them runs, and resumes a suspended
 * round: asks the tool call policy, then the tool call approver, and fires the events of what was decided. It is the
 * part of {@link ToolService} that deals with tool approval.
 * <p>
 * Each call that is decided is given to a recorder with its position in the LLM response, at the moment it is decided:
 * the recorder sets how the call runs.
 */
@Internal
public final class ToolRoundDecider {

    private static final String TOOL_CHANGED_RESULT_TEXT =
            "The tool was not called: it changed since the call was decided";

    // the suspensions being resumed in this JVM, by their unique id, whatever AI Service, memory id or chat memory resumes them
    private static final Set<String> RESUMING_SUSPENSIONS = ConcurrentHashMap.newKeySet();

    private final ToolCallPolicy policy;
    private final @Nullable ToolCallApprover approver;
    private final boolean canSuspend;
    private final @Nullable ToolCallPolicy policyOfTheService;
    private final Predicate<ToolExecutionRequest> isToolSearchCall;
    private final ToolServiceContext toolServiceContext;
    private final InvocationContext invocationContext;
    private final @Nullable AiServiceListenerRegistrar listenerRegistrar;

    /**
     * @param policy             the policy that decides about the calls of the round
     * @param approver           the approver of the AI Service; {@code null} for none
     * @param canSuspend         whether the AI Service was built for suspended invocations
     * @param policyOfTheService the policy set on the AI Service, for the message of a policy that requires approval
     *                           when the AI Service cannot suspend
     * @param isToolSearchCall   whether a call is a call of a tool search tool, which the policy is not asked about
     */
    public ToolRoundDecider(
            ToolCallPolicy policy,
            @Nullable ToolCallApprover approver,
            boolean canSuspend,
            @Nullable ToolCallPolicy policyOfTheService,
            Predicate<ToolExecutionRequest> isToolSearchCall,
            ToolServiceContext toolServiceContext,
            InvocationContext invocationContext,
            @Nullable AiServiceListenerRegistrar listenerRegistrar) {
        this.policy = policy;
        this.approver = approver;
        this.canSuspend = canSuspend;
        this.policyOfTheService = policyOfTheService;
        this.isToolSearchCall = isToolSearchCall;
        this.toolServiceContext = toolServiceContext;
        this.invocationContext = invocationContext;
        this.listenerRegistrar = listenerRegistrar;
    }

    /**
     * Decides about the calls of {@code aiMessage}, whose input guardrails ran: asks the policy, then the approver.
     *
     * @param messages the conversation before the LLM response
     * @param inputs   the outcome of the input guardrails of each call, in the order of the LLM
     * @param recorder gets each call that was decided, with its position, when it is decided
     * @return every call of the LLM response, in the order of the LLM, with what was decided
     */
    public List<ToolCallWithStatus> decide(
            AiMessage aiMessage,
            List<ChatMessage> messages,
            List<GuardedToolInput> inputs,
            BiConsumer<Integer, DecidedToolCall> recorder) {
        List<ToolExecutionRequest> calls = aiMessage.toolExecutionRequests();
        ToolCallPolicyRequest policyRequest = policyRequest(calls, inputs, aiMessage, messages);
        if (policyRequest == null) {
            return apply(calls, classify(calls, inputs, null), Map.of(), recorder);
        }
        ToolCallPolicyResult policyResult = ToolCallPolicyUtils.ensureValid(
                CurrentInvocation.callWith(invocationContext, () -> policy.decide(policyRequest)),
                policy,
                "decide",
                policyRequest);
        List<ClassifiedCall> classified = classify(calls, inputs, policyResult);
        ToolCallApproverRequest approverRequest = (approver == null) ? null : approverRequest(policyRequest, classified);
        Map<Integer, ToolCallApproverDecision> approverDecisions = (approverRequest == null)
                ? Map.of()
                : CurrentInvocation.callWith(invocationContext, () -> askApprover(approverRequest));
        return apply(calls, classified, approverDecisions, recorder);
    }

    /**
     * Non-blocking counterpart of {@link #decide(AiMessage, List, List, BiConsumer)}: nothing is thrown, every failure
     * fails the returned future. Cancelling the returned future cancels the policy and the approver that still run.
     */
    public CompletableFuture<List<ToolCallWithStatus>> decideAsync(
            AiMessage aiMessage,
            List<ChatMessage> messages,
            List<GuardedToolInput> inputs,
            BiConsumer<Integer, DecidedToolCall> recorder) {
        return failOnThrow(() -> {
            CompletableFuture<List<ToolCallWithStatus>> decided = new CompletableFuture<>();
            List<ToolExecutionRequest> calls = aiMessage.toolExecutionRequests();
            ToolCallPolicyRequest policyRequest = policyRequest(calls, inputs, aiMessage, messages);
            CompletableFuture<ToolCallPolicyResult> policyResult = (policyRequest == null)
                    ? CompletableFuture.completedFuture(null)
                    : failOnThrow(
                            policy,
                            "decideAsync(ToolCallPolicyRequest)",
                            () -> CurrentInvocation.callWith(
                                    invocationContext, () -> policy.decideAsync(policyRequest)));
            propagateCancellation(decided, policyResult);
            policyResult
                    .thenCompose(result -> {
                        if (result == null) {
                            return CompletableFuture.completedFuture(
                                    apply(calls, classify(calls, inputs, null), Map.of(), recorder));
                        }
                        ToolCallPolicyResult validResult =
                                ToolCallPolicyUtils.ensureValid(result, policy, "decideAsync", policyRequest);
                        if (decided.isDone()) {
                            return CompletableFuture.<List<ToolCallWithStatus>>failedFuture(
                                    new CancellationException());
                        }
                        List<ClassifiedCall> classified = classify(calls, inputs, validResult);
                        ToolCallApproverRequest approverRequest =
                                (approver == null) ? null : approverRequest(policyRequest, classified);
                        // possibly on the thread that completed the policy: the approver still sees this invocation
                        CompletableFuture<Map<Integer, ToolCallApproverDecision>> approverDecisions =
                                (approverRequest == null)
                                        ? CompletableFuture.completedFuture(Map.of())
                                        : CurrentInvocation.callWith(
                                                invocationContext, () -> askApproverAsync(approverRequest));
                        propagateCancellation(decided, approverDecisions);
                        return approverDecisions.thenApply(
                                approved -> apply(calls, classified, approved, recorder));
                    })
                    .whenComplete((decidedCalls, error) -> {
                        if (error != null) {
                            decided.completeExceptionally(error);
                        } else {
                            decided.complete(decidedCalls);
                        }
                    });
            return decided;
        });
    }

    /**
     * The request to the policy: the calls that passed their input guardrails, as the guardrails left them, except
     * the calls of a tool search tool. {@code null} when no call is left to decide about.
     */
    private @Nullable ToolCallPolicyRequest policyRequest(
            List<ToolExecutionRequest> calls,
            List<GuardedToolInput> inputs,
            AiMessage aiMessage,
            List<ChatMessage> messages) {
        List<ToolExecutionRequest> asked = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            if (isAskedAbout(calls.get(i), inputs.get(i))) {
                asked.add(inputs.get(i).toolExecutionRequest());
                positions.add(i);
            }
        }
        if (asked.isEmpty()) {
            return null;
        }
        ToolCallPolicyRequest.Builder builder =
                ToolCallPolicyRequest.builder().userMessageForReview(toolServiceContext.userMessageForReview());
        if (!(toolServiceContext instanceof ToolServiceContext.Empty)) {
            builder.callsOfTheTurn(toolServiceContext.callsOfTheTurn())
                    .retrievedTextsForReview(toolServiceContext.retrievedTextsForReview());
        }
        return builder.positionsInAiMessage(positions)
                .toolExecutionRequests(asked)
                .tools(toolServiceContext.tools().values())
                .aiMessage(aiMessage)
                .messages(messages)
                .invocationContext(invocationContext)
                .build();
    }

    private boolean isAskedAbout(ToolExecutionRequest call, GuardedToolInput input) {
        return input.passed() && !isToolSearchCall.test(call);
    }

    /**
     * A call of the LLM response with what was decided about it before the approver.
     *
     * @param soFar                   what the person gets when the invocation suspends, without the decisions of the
     *                                approver
     * @param policyDecision          the decision of the policy; {@code null} when the policy was not asked about the
     *                                call
     * @param positionInPolicyRequest the position of the call in the request to the policy; {@code null} when the
     *                                policy was not asked about the call
     */
    record ClassifiedCall(
            int position,
            GuardedToolInput input,
            ToolCallWithStatus soFar,
            @Nullable ToolCallPolicyDecision policyDecision,
            @Nullable Integer positionInPolicyRequest) {

        /**
         * Whether the approver decides about the call: the policy requires approval for it, and not approval by the
         * application alone.
         */
        boolean isForTheApprover() {
            return soFar instanceof PendingToolCall && !policyDecision.isApplicationApprovalRequired();
        }
    }

    private List<ClassifiedCall> classify(
            List<ToolExecutionRequest> calls,
            List<GuardedToolInput> inputs,
            @Nullable ToolCallPolicyResult policyResult) {
        List<ClassifiedCall> classified = new ArrayList<>(calls.size());
        int decision = 0;
        for (int i = 0; i < calls.size(); i++) {
            ToolExecutionRequest call = calls.get(i);
            GuardedToolInput input = inputs.get(i);
            String toolSource = toolSourceId(toolServiceContext.tools().get(call.name()));
            if (!input.passed()) {
                classified.add(new ClassifiedCall(
                        i,
                        input,
                        decidedCall(
                                input.toolExecutionRequest(),
                                toolSource,
                                ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL,
                                textOf(input.failure().result())),
                        null,
                        null));
            } else if (!isAskedAbout(call, input)) {
                classified.add(new ClassifiedCall(
                        i,
                        input,
                        decidedCall(
                                input.toolExecutionRequest(), toolSource, ToolCallWithStatus.Status.ALLOWED, null),
                        null,
                        null));
            } else {
                int position = decision++;
                ToolCallPolicyDecision policyDecision = policyResult.decisions().get(position);
                ToolCallWithStatus soFar;
                if (policyDecision.isAllowed()) {
                    soFar = decidedCall(
                            input.toolExecutionRequest(), toolSource, ToolCallWithStatus.Status.ALLOWED, null);
                } else if (policyDecision.isDenied()) {
                    soFar = decidedCall(
                            input.toolExecutionRequest(),
                            toolSource,
                            ToolCallWithStatus.Status.DENIED,
                            policyDecision.toolResultText());
                } else {
                    soFar = pendingCall(
                            input.toolExecutionRequest(), toolSource, policyDecision.approvalRequiredReason());
                }
                classified.add(new ClassifiedCall(i, input, soFar, policyDecision, position));
            }
        }
        return classified;
    }

    /**
     * The request to the approver: every call with what was decided about it so far, and the calls it decides about,
     * the ones the policy requires approval for, but not approval by the application alone. {@code null} when there
     * are none.
     */
    private static @Nullable ToolCallApproverRequest approverRequest(
            ToolCallPolicyRequest policyRequest, List<ClassifiedCall> classified) {
        List<ToolCallWithStatus> toolCalls = new ArrayList<>(classified.size());
        List<Integer> approverPositions = new ArrayList<>();
        List<Integer> positionsToApprove = new ArrayList<>();
        for (ClassifiedCall call : classified) {
            toolCalls.add(call.soFar());
            if (call.isForTheApprover()) {
                approverPositions.add(call.position());
                positionsToApprove.add(call.positionInPolicyRequest());
            }
        }
        return approverPositions.isEmpty()
                ? null
                : ToolCallApproverRequest.from(policyRequest, toolCalls, approverPositions, positionsToApprove);
    }

    private Map<Integer, ToolCallApproverDecision> askApprover(ToolCallApproverRequest request) {
        return byPosition(request, approver.decide(request), "decide");
    }

    /**
     * Cancelling the returned future cancels the pending decision of the approver.
     */
    private CompletableFuture<Map<Integer, ToolCallApproverDecision>> askApproverAsync(
            ToolCallApproverRequest request) {
        return failOnThrow(() -> {
            CompletableFuture<ToolCallApproverResult> approved = failOnThrow(
                    approver, "decideAsync(ToolCallApproverRequest)", () -> approver.decideAsync(request));
            CompletableFuture<Map<Integer, ToolCallApproverDecision>> decided =
                    approved.thenApply(result -> byPosition(request, result, "decideAsync"));
            propagateCancellation(decided, approved);
            return decided;
        });
    }

    /**
     * What the approver decided, by the position of the call in the LLM response.
     */
    private Map<Integer, ToolCallApproverDecision> byPosition(
            ToolCallApproverRequest request, @Nullable ToolCallApproverResult approved, String method) {
        int expected = request.pendingToolCalls().size();
        if (approved == null) {
            throw new IllegalStateException(approver.getClass().getName() + "." + method
                    + "(ToolCallApproverRequest) returned a null result");
        }
        if (approved.decisions().size() != expected) {
            throw new IllegalStateException(("%s.%s(ToolCallApproverRequest) returned %s decisions for %s tool calls: return"
                            + " one decision for each call of ToolCallApproverRequest.pendingToolCalls(), in that order,"
                            + " and none for any other call")
                    .formatted(approver.getClass().getName(), method, approved.decisions().size(), expected));
        }
        Map<Integer, ToolCallApproverDecision> decisions = new LinkedHashMap<>();
        for (int i = 0; i < expected; i++) {
            decisions.put(request.approverPositions().get(i), approved.decisions().get(i));
        }
        return decisions;
    }

    /**
     * Applies what the policy and the approver decided: records each decided call and fires the events of the
     * decisions, in the order of the LLM.
     */
    private List<ToolCallWithStatus> apply(
            List<ToolExecutionRequest> calls,
            List<ClassifiedCall> classified,
            Map<Integer, ToolCallApproverDecision> approverDecisions,
            BiConsumer<Integer, DecidedToolCall> recorder) {
        List<ToolCallWithStatus> decidedCalls = new ArrayList<>(classified.size());
        for (ClassifiedCall call : classified) {
            int position = call.position();
            ToolCallPolicyDecision policyDecision = call.policyDecision();
            if (policyDecision == null) {
                DecidedToolCall decided = (DecidedToolCall) call.soFar();
                recorder.accept(position, decided);
                decidedCalls.add(decided);
            } else if (policyDecision.isAllowed() || policyDecision.isDenied()) {
                decidedCalls.add(decided(
                        position,
                        (DecidedToolCall) call.soFar(),
                        null,
                        ToolCallDecidedEvent.DecidedBy.POLICY,
                        policyDecision.attributes(),
                        recorder));
            } else {
                decidedCalls.add(applyApprover(
                        calls.get(position), call, policyDecision, approverDecisions.get(position), recorder));
            }
        }
        ToolService.recordCallsOfTheTurn(toolServiceContext, calls);
        return decidedCalls;
    }

    private ToolCallWithStatus applyApprover(
            ToolExecutionRequest llmCall,
            ClassifiedCall call,
            ToolCallPolicyDecision policyDecision,
            @Nullable ToolCallApproverDecision approverDecision,
            BiConsumer<Integer, DecidedToolCall> recorder) {
        if (approverDecision == null && !canSuspend) {
            throw new IllegalStateException(("The tool call policy %s requires approval for a call of the"
                            + " tool '%s', but its canRequireApproval() returns false, so the AI Service was"
                            + " not built for suspended invocations")
                    .formatted(policyOfTheService, llmCall.name()));
        }
        ToolExecutionRequest request = call.input().toolExecutionRequest();
        String toolSource = ((PendingToolCall) call.soFar()).toolSource();
        fireEscalatedEvent(
                request,
                ToolCallEscalatedEvent.EscalatedBy.POLICY,
                policyDecision.approvalRequiredReason(),
                policyDecision.attributes());
        if (approverDecision != null && (approverDecision.isApproved() || approverDecision.isRejected())) {
            DecidedToolCall decided = approverDecision.isApproved()
                    ? decidedCall(request, toolSource, ToolCallWithStatus.Status.APPROVED, null)
                    : decidedCall(
                            request, toolSource, ToolCallWithStatus.Status.REJECTED, approverDecision.toolResultText());
            return decided(
                    call.position(),
                    decided,
                    null,
                    ToolCallDecidedEvent.DecidedBy.APPROVER,
                    approverDecision.attributes(),
                    recorder);
        }
        String approvalRequiredReason = policyDecision.approvalRequiredReason();
        if (approverDecision != null) {
            fireEscalatedEvent(
                    request,
                    ToolCallEscalatedEvent.EscalatedBy.APPROVER,
                    approverDecision.approvalRequiredReason(),
                    approverDecision.attributes());
            if (approverDecision.approvalRequiredReason() != null) {
                approvalRequiredReason = approverDecision.approvalRequiredReason();
            }
        }
        return pendingCall(request, toolSource, approvalRequiredReason);
    }

    /**
     * Records a call that was decided and fires a {@link ToolCallDecidedEvent} for it.
     */
    private DecidedToolCall decided(
            int position,
            DecidedToolCall call,
            @Nullable String approvalRequiredReason,
            ToolCallDecidedEvent.DecidedBy decidedBy,
            Map<String, Object> attributes,
            BiConsumer<Integer, DecidedToolCall> recorder) {
        return decided(
                position,
                call,
                approvalRequiredReason,
                decidedBy,
                attributes,
                recorder,
                invocationContext,
                listenerRegistrar);
    }

    private static DecidedToolCall decided(
            int position,
            DecidedToolCall call,
            @Nullable String approvalRequiredReason,
            ToolCallDecidedEvent.DecidedBy decidedBy,
            Map<String, Object> attributes,
            BiConsumer<Integer, DecidedToolCall> recorder,
            InvocationContext invocationContext,
            @Nullable AiServiceListenerRegistrar listenerRegistrar) {
        recorder.accept(position, call);
        if (listenerRegistrar != null) {
            listenerRegistrar.fireEvent(ToolCallDecidedEvent.builder()
                    .invocationContext(invocationContext)
                    .toolExecutionRequest(call.toolExecutionRequest())
                    .outcome(ToolCallDecidedEvent.Outcome.valueOf(call.status().name()))
                    .toolResultText(call.toolResultText())
                    .approvalRequiredReason(approvalRequiredReason)
                    .decidedBy(decidedBy)
                    .attributes(attributes)
                    .build());
        }
        return call;
    }

    private void fireEscalatedEvent(
            ToolExecutionRequest request,
            ToolCallEscalatedEvent.EscalatedBy escalatedBy,
            @Nullable String approvalRequiredReason,
            Map<String, Object> attributes) {
        if (listenerRegistrar != null) {
            listenerRegistrar.fireEvent(ToolCallEscalatedEvent.builder()
                    .invocationContext(invocationContext)
                    .toolExecutionRequest(request)
                    .escalatedBy(escalatedBy)
                    .approvalRequiredReason(approvalRequiredReason)
                    .attributes(attributes)
                    .build());
        }
    }

    /**
     * Runs {@code step} while the suspension that {@code response} answers is claimed for a resume: within this JVM,
     * only one resume of a suspension at a time reads, checks and takes off the suspension, so that two resumes at the
     * same time (for example a double click) cannot both run the approved calls, also through two AI Services or two
     * memory ids that share a chat memory.
     *
     * @throws ToolApprovalStateException if another resume of the suspension holds it
     */
    public static <T> T whileClaimed(ToolApprovalResponse response, Supplier<T> step) {
        claim(response);
        try {
            return step.get();
        } finally {
            release(response);
        }
    }

    /**
     * Non-blocking counterpart of {@link #whileClaimed(ToolApprovalResponse, Supplier)}: the suspension is released
     * when the future of {@code step} completes. Cancelling the returned future does not skip the release.
     *
     * @throws ToolApprovalStateException if another resume of the suspension holds it
     */
    public static <T> CompletableFuture<T> whileClaimedAsync(
            ToolApprovalResponse response, Supplier<CompletableFuture<T>> step) {
        claim(response);
        CompletableFuture<T> started;
        try {
            started = step.get();
        } catch (Throwable t) {
            release(response);
            throw t;
        }
        CompletableFuture<T> released = started.whenComplete((result, error) -> release(response));
        // a separate stage, so that a caller who cancels the returned future cannot skip the release
        return released.thenApply(result -> result);
    }

    private static void claim(ToolApprovalResponse response) {
        if (!RESUMING_SUSPENSIONS.add(response.toolApprovalRequest().suspensionId())) {
            throw new ToolApprovalStateException(
                    Kind.RESUME_IN_PROGRESS,
                    "Another resume of the suspended invocation is running: the tool calls that wait for approval can"
                            + " be resumed only once",
                    null);
        }
    }

    private static void release(ToolApprovalResponse response) {
        RESUMING_SUSPENSIONS.remove(response.toolApprovalRequest().suspensionId());
    }

    /**
     * Fails a resume that would run a call that the application approved with a tool from another source than when
     * the invocation was suspended (for example another MCP server under the same tool name, or a tool that did not
     * exist then).
     *
     * @param tools the tools of the resumed invocation, by name
     * @throws ToolApprovalStateException if such a call exists, with the suspended round as its
     *                                    {@link ToolApprovalStateException#toolApprovalRequest()}
     */
    public static void ensureResumable(ToolApprovalResponse response, Map<String, AiServiceTool> tools) {
        ToolApprovalRequest request = response.toolApprovalRequest();
        int approval = 0;
        for (ToolCallWithStatus call : request.toolCalls()) {
            if (!(call instanceof PendingToolCall)
                    || !response.decisions().get(approval++).isApproved()) {
                continue;
            }
            String suspendedSource = ToolApprovalMarker.toolSourceOf(call);
            String currentSource = toolSourceId(tools.get(call.toolName()));
            if (suspendedSource != null && !suspendedSource.equals(currentSource)) {
                throw new ToolApprovalStateException(
                        Kind.TOOL_SOURCE_CHANGED,
                        ("The suspended invocation cannot be resumed as answered: the tool '%s' comes from %s now, but"
                                        + " it came from %s when the invocation was suspended, so the call would run another"
                                        + " tool. Reject the call instead, for example with"
                                        + " ToolApprovalRequest.rejectAll(...)")
                                .formatted(
                                        call.toolName(),
                                        describeSource(currentSource),
                                        describeSource(suspendedSource)),
                        request);
            }
        }
    }

    /**
     * Records how each call of a suspended round runs, now that the calls that required approval were approved or
     * rejected, and fires a {@link ToolCallDecidedEvent} for each of them. A call that the policy allowed or the
     * approver approved does not run when its tool changed since: the LLM gets a text saying so as its result, and a
     * {@link ToolCallDecidedEvent} with {@link ToolCallDecidedEvent.Outcome#DENIED} by
     * {@link ToolCallDecidedEvent.DecidedBy#POLICY} reports it.
     *
     * @param calls    the calls of the suspended LLM response, as the LLM made them, in its order
     * @param tools    the tools of the resumed invocation, by name
     * @param recorder gets each call with its position, when it is decided
     */
    public static void applyApprovals(
            List<ToolExecutionRequest> calls,
            ToolApprovalResponse response,
            Map<String, AiServiceTool> tools,
            InvocationContext invocationContext,
            @Nullable AiServiceListenerRegistrar listenerRegistrar,
            BiConsumer<Integer, DecidedToolCall> recorder) {
        List<ToolCallWithStatus> suspendedCalls = response.toolApprovalRequest().toolCalls();
        int approval = 0;
        for (int i = 0; i < calls.size(); i++) {
            ToolCallWithStatus suspended = suspendedCalls.get(i);
            ToolExecutionRequest guarded = suspended.toolExecutionRequest();
            String toolSource = ToolApprovalMarker.toolSourceOf(suspended);
            if (suspended instanceof PendingToolCall pending) {
                ToolApprovalDecision decision = response.decisions().get(approval++);
                DecidedToolCall decided = decision.isApproved()
                        ? decidedCall(guarded, toolSource, ToolCallWithStatus.Status.APPROVED, null)
                        : decidedCall(guarded, toolSource, ToolCallWithStatus.Status.REJECTED, decision.toolResultText());
                decided(
                        i,
                        decided,
                        pending.approvalRequiredReason(),
                        ToolCallDecidedEvent.DecidedBy.APPLICATION,
                        decision.attributes(),
                        recorder,
                        invocationContext,
                        listenerRegistrar);
            } else if (suspended.status() != ToolCallWithStatus.Status.ALLOWED
                    && suspended.status() != ToolCallWithStatus.Status.APPROVED) {
                recorder.accept(i, (DecidedToolCall) suspended);
            } else if (changedSinceDecided(suspended, tools.get(guarded.name()))) {
                decided(
                        i,
                        decidedCall(guarded, toolSource, ToolCallWithStatus.Status.DENIED, TOOL_CHANGED_RESULT_TEXT),
                        null,
                        ToolCallDecidedEvent.DecidedBy.POLICY,
                        Map.of(),
                        recorder,
                        invocationContext,
                        listenerRegistrar);
            } else {
                recorder.accept(i, (DecidedToolCall) suspended);
            }
        }
    }

    /**
     * Whether a call that the policy allowed or the approver approved in the suspended invocation cannot run as it was
     * decided: its tool requires approval now although the call was allowed without approval, or its tool comes from
     * another source than when the invocation was suspended, or is gone.
     */
    private static boolean changedSinceDecided(ToolCallWithStatus call, @Nullable AiServiceTool tool) {
        if (call.status() == ToolCallWithStatus.Status.ALLOWED && tool != null && tool.requiresApproval()) {
            return true;
        }
        String suspendedSource = ToolApprovalMarker.toolSourceOf(call);
        return suspendedSource != null && !suspendedSource.equals(toolSourceId(tool));
    }

    private static String toolSourceId(@Nullable AiServiceTool tool) {
        return tool == null ? ToolApprovalMarker.NO_TOOL : ToolApprovalMarker.toolSourceId(tool.toolSource());
    }

    private static String describeSource(String sourceId) {
        return ToolApprovalMarker.NO_TOOL.equals(sourceId) ? "nowhere (no such tool)" : sourceId;
    }

    private static PendingToolCall pendingCall(
            ToolExecutionRequest request, @Nullable String toolSource, @Nullable String approvalRequiredReason) {
        return PendingToolCall.builder()
                .toolSource(toolSource)
                .toolExecutionRequest(request)
                .approvalRequiredReason(approvalRequiredReason)
                .build();
    }

    private static DecidedToolCall decidedCall(
            ToolExecutionRequest request,
            @Nullable String toolSource,
            ToolCallWithStatus.Status status,
            @Nullable String toolResultText) {
        return DecidedToolCall.builder()
                .toolSource(toolSource)
                .toolExecutionRequest(request)
                .status(status)
                .toolResultText(toolResultText)
                .build();
    }

    private static String textOf(ToolExecutionResult result) {
        return result.resultContents().stream()
                .filter(TextContent.class::isInstance)
                .map(content -> ((TextContent) content).text())
                .collect(Collectors.joining("\n"));
    }
}
