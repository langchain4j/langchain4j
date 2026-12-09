package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ValidationUtils.ensureNoNullElements;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.Objects;
import java.util.function.Function;

/**
 * The tool calls that wait for approval when an AI Service invocation suspends.
 * <p>
 * When the LLM calls tools and at least one call must be approved (see {@link ToolCallPolicy} and
 * {@code @Tool(requiresApproval = true)}), the AI Service does not run any call of that LLM response. It suspends and
 * returns this request instead of a final answer. Your application then decides about the calls that must be approved,
 * for example by asking a person, and resumes the invocation with the decisions:
 * <pre>{@code
 * ToolApprovalResponse response = request.decide(call -> userApproves(call)
 *         ? ToolApprovalDecision.approve()
 *         : ToolApprovalDecision.reject("The user declined this call."));
 * }</pre>
 * {@link #toolCalls()} lists every call of the suspended LLM response, so you can show the whole plan,
 * {@link #pendingToolCalls()} lists only the calls that wait for a decision, and {@link #decidedToolCalls()} lists the
 * calls that were already decided.
 * <p>
 * Calls with the same id, name and arguments in one LLM response cannot be told apart: the strictest decision about
 * any of them (by the tool call policy, the tool call approver or your application) applies to all of them, so that a
 * denied or rejected call never runs.
 * <p>
 * The decisions can come much later, for example after a restart. Store the request as a string with {@link #toJson()},
 * and read it back with {@link #fromJson(String)}:
 * <pre>{@code
 * String json = request.toJson();
 *
 * // later
 * ToolApprovalRequest restored = ToolApprovalRequest.fromJson(json);
 * }</pre>
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolApprovalRequest {

    private final String suspendedMethodKey;
    private final String suspensionId;
    private final List<ToolCallWithStatus> toolCalls;
    private final List<PendingToolCall> pendingToolCalls;
    private final List<DecidedToolCall> decidedToolCalls;

    private ToolApprovalRequest(Builder builder) {
        this.suspendedMethodKey = ensureNotBlank(builder.suspendedMethodKey, "suspendedMethodKey");
        // every suspension is unique, so that the decisions about one suspension can never resume another one with the
        // same calls
        this.suspensionId = builder.suspensionId == null ? UUID.randomUUID().toString() : ensureNotBlank(builder.suspensionId, "suspensionId");
        ensureNotEmpty(builder.toolCalls, "toolCalls");
        ensureNoNullElements(builder.toolCalls, "toolCalls");
        this.toolCalls = List.copyOf(builder.toolCalls);
        this.pendingToolCalls = toolCalls.stream()
                .filter(PendingToolCall.class::isInstance)
                .map(PendingToolCall.class::cast)
                .toList();
        if (pendingToolCalls.isEmpty()) {
            throw new IllegalArgumentException("toolCalls must contain at least one PendingToolCall");
        }
        this.decidedToolCalls = toolCalls.stream()
                .filter(DecidedToolCall.class::isInstance)
                .map(DecidedToolCall.class::cast)
                .toList();
    }

    /**
     * Returns the key of the AI Service method whose invocation suspended. The AI Service uses it when the invocation
     * resumes; your application only needs to keep it, as part of this request.
     */
    public String suspendedMethodKey() {
        return suspendedMethodKey;
    }

    /**
     * Returns every tool call of the suspended LLM response, in the order the LLM made them, each with what will happen
     * to it when the invocation resumes: a {@link PendingToolCall} for a call that waits for a decision, a
     * {@link DecidedToolCall} for a call that was already decided.
     *
     * @return the calls; the list cannot be modified.
     */
    public List<ToolCallWithStatus> toolCalls() {
        return toolCalls;
    }

    /**
     * Returns the tool calls that wait for your application's decision: the {@link PendingToolCall}s of
     * {@link #toolCalls()}, in the same order.
     *
     * @return the calls, never empty; the list cannot be modified.
     */
    public List<PendingToolCall> pendingToolCalls() {
        return pendingToolCalls;
    }

    /**
     * Returns the tool calls that were already decided: the {@link DecidedToolCall}s of {@link #toolCalls()}, in the same
     * order. None of them has run yet: an allowed or approved call runs when the invocation resumes.
     *
     * @return the calls, possibly empty; the list cannot be modified.
     */
    public List<DecidedToolCall> decidedToolCalls() {
        return decidedToolCalls;
    }

    /**
     * Decides about every call that waits for a decision.
     *
     * @param decider called once for each call of {@link #pendingToolCalls()}, in that order; returns
     *                {@link ToolApprovalDecision#approve()} or {@link ToolApprovalDecision#reject(String)}.
     * @return the decisions, to resume the invocation with.
     * @throws IllegalArgumentException if {@code decider} is {@code null}.
     * @throws IllegalStateException    if {@code decider} returns {@code null}.
     */
    public ToolApprovalResponse decide(Function<? super PendingToolCall, ? extends ToolApprovalDecision> decider) {
        ensureNotNull(decider, "decider");
        List<ToolApprovalDecision> decisions = new ArrayList<>(pendingToolCalls.size());
        for (PendingToolCall call : pendingToolCalls) {
            ToolApprovalDecision decision = decider.apply(call);
            if (decision == null) {
                throw new IllegalStateException("The decider returned null for the call of the tool '"
                        + call.toolName() + "' (id " + call.toolExecutionRequest().id()
                        + "). Return ToolApprovalDecision.approve() or ToolApprovalDecision.reject(...) instead.");
            }
            decisions.add(decision);
        }
        return new ToolApprovalResponse(this, decisions);
    }

    /**
     * Approves every call that waits for a decision.
     *
     * @return the decisions, to resume the invocation with.
     */
    public ToolApprovalResponse approveAll() {
        return decide(call -> ToolApprovalDecision.approve());
    }

    /**
     * Rejects every call that waits for a decision. None of them runs, and the LLM gets {@code toolResultText} as the
     * tool result of each, instead of running it.
     *
     * @param toolResultText the text the LLM gets as the tool result of each rejected call, instead of running it; must
     *                       not be blank. Do not put anything in it that the LLM must not see.
     * @return the decisions, to resume the invocation with.
     */
    public ToolApprovalResponse rejectAll(String toolResultText) {
        ToolApprovalDecision rejection = ToolApprovalDecision.reject(toolResultText);
        return decide(call -> rejection);
    }

    /**
     * Writes this request as a JSON string, so you can store it until the decisions come, or send it to a client that
     * shows the calls to the user and sends the string back with the decisions.
     * <p>
     * A client may read these fields, which keep their names, types and meaning in later versions of LangChain4j:
     * {@code version} (a number), and {@code toolCalls}, an array with every tool call of the LLM response in the
     * order of the LLM, each with {@code id} (left out when the LLM gave none), {@code name}, {@code arguments} (the
     * arguments as a JSON string, as the tool input guardrails left them; left out when there are none),
     * {@code status} (a {@link ToolCallWithStatus.Status} name) and {@code approvalReason} (left out when there is
     * none). The other fields are for LangChain4j only and can change in a later version. A later version of
     * LangChain4j reads a request written by an earlier one ({@link #fromJson(String)}).
     * <p>
     * The string contains the tool calls with their arguments. Pass values the LLM must not see (such as tokens) with
     * {@code InvocationParameters} instead of tool arguments, so they are not stored here.
     * <p>
     * Use this method to send the request to a client, not your own JSON mapper (such as the Jackson
     * {@code ObjectMapper} of your web framework): this class has no bean getters, so a mapper does not write it
     * correctly.
     *
     * @return the JSON string; read it back with {@link #fromJson(String)}.
     */
    public String toJson() {
        return ToolApprovalRequestJson.toJson(this);
    }

    /**
     * Reads a request written by {@link #toJson()}.
     * <p>
     * The string is checked strictly: a field this version of LangChain4j does not know, a value of the wrong type,
     * or a request written by a newer LangChain4j version with a newer format fails. A request written by an earlier
     * version of LangChain4j is read. When the invocation resumes, the
     * AI Service also checks the request against the suspended conversation in the chat memory.
     *
     * @param json the JSON string.
     * @return the request.
     * @throws IllegalArgumentException if {@code json} is {@code null} or not a valid request.
     */
    public static ToolApprovalRequest fromJson(String json) {
        return ToolApprovalRequestJson.fromJson(json);
    }

    /**
     * Creates a builder for a {@link ToolApprovalRequest}.
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * The id of the suspension, unique for every suspension, written in the JSON with the request.
     */
    String suspensionId() {
        return suspensionId;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolApprovalRequest that)) return false;
        return suspendedMethodKey.equals(that.suspendedMethodKey)
                && suspensionId.equals(that.suspensionId)
                && toolCalls.equals(that.toolCalls);
    }

    @Override
    public int hashCode() {
        return Objects.hash(suspendedMethodKey, suspensionId, toolCalls);
    }

    @Override
    public String toString() {
        return "ToolApprovalRequest{suspendedMethodKey=" + suspendedMethodKey + ", suspensionId=" + suspensionId + ", toolCalls="
                + toolCalls + "}";
    }

    /**
     * Builds a {@link ToolApprovalRequest}.
     * <p>
     * AI Services create requests for you. Build one yourself, for example to test the code that shows the pending
     * calls to a user.
     *
     * @since 1.25.0
     */
    @Experimental
    public static final class Builder {

        private String suspendedMethodKey;
        private String suspensionId;
        private List<? extends ToolCallWithStatus> toolCalls;

        private Builder() {}

        /**
         * Sets the id of the suspension, as read back from JSON. Without it, the request gets a new random id.
         */
        Builder suspensionId(String suspensionId) {
            this.suspensionId = suspensionId;
            return this;
        }

        /**
         * Sets the key of the AI Service method whose invocation suspended. Required.
         */
        public Builder suspendedMethodKey(String suspendedMethodKey) {
            this.suspendedMethodKey = suspendedMethodKey;
            return this;
        }

        /**
         * Sets every tool call of the suspended LLM response, in the order the LLM made them. Required; at least one
         * call must be a {@link PendingToolCall}.
         */
        public Builder toolCalls(List<? extends ToolCallWithStatus> toolCalls) {
            this.toolCalls = toolCalls;
            return this;
        }

        /**
         * Builds the request.
         *
         * @throws IllegalArgumentException if {@code suspendedMethodKey} is not set or blank, if {@code toolCalls} is not
         *                                  set, is empty or contains {@code null}, or if no call must be approved.
         */
        public ToolApprovalRequest build() {
            return new ToolApprovalRequest(this);
        }
    }
}
