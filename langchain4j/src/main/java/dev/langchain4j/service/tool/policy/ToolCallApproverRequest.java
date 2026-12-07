package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * What a {@link ToolCallApprover} gets to decide about the calls of one LLM response that must be approved: these
 * calls, every other call of the LLM response with what was decided about it (also the calls a tool input guardrail
 * blocked), the tools and the conversation so far.
 * <p>
 * AI Services create it for you. Build one yourself with {@link #builder()}, for example to unit-test your own
 * approver.
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolCallApproverRequest {

    private final ToolCallPolicyRequest policyRequest;
    private final List<PendingToolCall> toolCalls;
    private final List<PendingToolCall> toolCallsRequiringApproval;
    private final List<Integer> positionsToApprove;

    /**
     * @param positionsInPolicyRequest for each call of {@code toolCalls}, its position in the calls of
     *                                 {@code policyRequest}; {@code null} for a call the policy was not asked about
     * @param applicationOnlyCalls     the positions in {@code toolCalls} of the calls that wait for approval, and that
     *                                 only the application decides: the approver does not decide about them
     */
    private ToolCallApproverRequest(
            ToolCallPolicyRequest policyRequest,
            List<PendingToolCall> toolCalls,
            List<@Nullable Integer> positionsInPolicyRequest,
            Set<Integer> applicationOnlyCalls) {
        this.policyRequest = policyRequest;
        this.toolCalls = List.copyOf(toolCalls);
        List<PendingToolCall> toApprove = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (int i = 0; i < this.toolCalls.size(); i++) {
            if (this.toolCalls.get(i).outcome() == PendingToolCall.Outcome.APPROVAL_REQUIRED
                    && !applicationOnlyCalls.contains(i)) {
                toApprove.add(this.toolCalls.get(i));
                positions.add(ensureNotNull(positionsInPolicyRequest.get(i), "positionsInPolicyRequest[%s]", i));
            }
        }
        if (toApprove.isEmpty()) {
            throw new IllegalArgumentException(
                    "toolCalls must contain at least one call whose outcome is APPROVAL_REQUIRED");
        }
        this.toolCallsRequiringApproval = List.copyOf(toApprove);
        this.positionsToApprove = List.copyOf(positions);
    }

    /**
     * The request of an AI Service: every call of the LLM response, each with what was decided about it, and the
     * position of each call in the calls of {@code policyRequest} ({@code null} for a call the policy was not asked
     * about). {@code applicationOnlyCalls} are the positions in {@code toolCalls} of the calls that wait for approval
     * and that the approver does not decide about.
     */
    static ToolCallApproverRequest from(
            ToolCallPolicyRequest policyRequest,
            List<PendingToolCall> toolCalls,
            List<@Nullable Integer> positionsInPolicyRequest,
            Set<Integer> applicationOnlyCalls) {
        return new ToolCallApproverRequest(policyRequest, toolCalls, positionsInPolicyRequest, applicationOnlyCalls);
    }

    /**
     * The policy request the calls come from, for the reviewing approvers of LangChain4j.
     */
    ToolCallPolicyRequest policyRequest() {
        return policyRequest;
    }

    /**
     * The positions of {@link #toolCallsRequiringApproval()} in the calls of the policy request.
     */
    List<Integer> positionsToApprove() {
        return positionsToApprove;
    }

    /**
     * Returns every call of the LLM response, in the order of the LLM, each with what was decided about it so far: a
     * tool input guardrail blocked it ({@link PendingToolCall.Outcome#BLOCKED_BY_GUARDRAIL}), or the tool call policy
     * allowed it, denied it or requires approval for it. These are the same calls, in the same order, as the ones of
     * the {@link ToolApprovalRequest} your application gets when the AI Service suspends. A call of a tool search tool
     * is {@link PendingToolCall.Outcome#ALLOWED}: it only searches for tools.
     * <p>
     * A call that only your application may decide ({@link ToolCallPolicyDecision#requireApplicationApproval()}) is
     * here with the outcome {@link PendingToolCall.Outcome#APPROVAL_REQUIRED}, but it is not in
     * {@link #toolCallsRequiringApproval()}.
     *
     * @return the calls; the list cannot be modified.
     */
    public List<PendingToolCall> toolCalls() {
        return toolCalls;
    }

    /**
     * Returns the calls to decide about: the calls of {@link #toolCalls()} whose outcome is
     * {@link PendingToolCall.Outcome#APPROVAL_REQUIRED}, in the same order, except the calls that only your application
     * may decide ({@link ToolCallPolicyDecision#requireApplicationApproval()}). The approver gives one decision for each
     * call of this list, and none for the other calls.
     *
     * @return the calls, never empty; the list cannot be modified.
     */
    public List<PendingToolCall> toolCallsRequiringApproval() {
        return toolCallsRequiringApproval;
    }

    /**
     * Returns the tool with the given name, for example to read its {@link AiServiceTool#toolSpecification()}.
     *
     * @param toolName the name of the tool, usually {@link PendingToolCall#toolName()} of a call.
     * @return the tool, or {@code null} if the AI Service has no tool with this name.
     */
    public @Nullable AiServiceTool toolByName(String toolName) {
        return policyRequest.toolByName(toolName);
    }

    /**
     * Returns the LLM response that contains the tool calls, as the LLM sent it.
     */
    public AiMessage aiMessage() {
        return policyRequest.aiMessage();
    }

    /**
     * Returns the conversation before the LLM response, as kept in the chat memory.
     *
     * @return the messages; the list cannot be modified.
     */
    public List<ChatMessage> messages() {
        return policyRequest.messages();
    }

    /**
     * Returns the context of the AI Service invocation: the user message, the memory id, the method, the invocation
     * parameters and more.
     */
    public InvocationContext invocationContext() {
        return policyRequest.invocationContext();
    }

    /**
     * Creates a builder for a {@link ToolCallApproverRequest}.
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public String toString() {
        return "ToolCallApproverRequest{toolCalls=" + toolCalls + "}";
    }

    /**
     * Builds a {@link ToolCallApproverRequest}, for example to unit-test your own approver.
     *
     * @since 1.25.0
     */
    @Experimental
    public static final class Builder {

        private List<PendingToolCall> toolCalls;
        private final ToolCallPolicyRequest.Builder policyRequest = ToolCallPolicyRequest.builder();

        private Builder() {}

        /**
         * Sets every call of the LLM response, in the order of the LLM, each with what was decided about it. Required; at
         * least one call must have the outcome {@link PendingToolCall.Outcome#APPROVAL_REQUIRED}.
         */
        public Builder toolCalls(List<PendingToolCall> toolCalls) {
            this.toolCalls = toolCalls;
            return this;
        }

        /**
         * Sets the tools of the AI Service.
         */
        public Builder tools(Collection<AiServiceTool> tools) {
            policyRequest.tools(tools);
            return this;
        }

        /**
         * Sets the LLM response that contains the calls. Required.
         */
        public Builder aiMessage(AiMessage aiMessage) {
            policyRequest.aiMessage(aiMessage);
            return this;
        }

        /**
         * Sets the conversation before the LLM response.
         */
        public Builder messages(List<ChatMessage> messages) {
            policyRequest.messages(messages);
            return this;
        }

        /**
         * Sets the context of the AI Service invocation. Required.
         */
        public Builder invocationContext(InvocationContext invocationContext) {
            policyRequest.invocationContext(invocationContext);
            return this;
        }

        /**
         * Builds the request.
         *
         * @throws IllegalArgumentException if a required value is missing, or if no call must be approved.
         */
        public ToolCallApproverRequest build() {
            ensureNotEmpty(toolCalls, "toolCalls");
            List<ToolExecutionRequest> calls = new ArrayList<>(toolCalls.size());
            List<@Nullable Integer> positions = new ArrayList<>(toolCalls.size());
            for (int i = 0; i < toolCalls.size(); i++) {
                PendingToolCall call = ensureNotNull(toolCalls.get(i), "toolCalls[%s] cannot be null", i);
                // as in an AI Service, the policy is not asked about a call that a guardrail blocked
                if (call.outcome() == PendingToolCall.Outcome.BLOCKED_BY_GUARDRAIL) {
                    positions.add(null);
                } else {
                    positions.add(calls.size());
                    calls.add(call.toolExecutionRequest());
                }
            }
            if (calls.isEmpty()) {
                throw new IllegalArgumentException(
                        "toolCalls must contain at least one call whose outcome is APPROVAL_REQUIRED");
            }
            return new ToolCallApproverRequest(
                    policyRequest.toolExecutionRequests(calls).build(), toolCalls, positions, Set.of());
        }
    }
}
