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
import org.jspecify.annotations.Nullable;

/**
 * What a {@link ToolCallApprover} gets to decide about the calls of one LLM response that must be approved: these
 * calls, the other calls the tool call policy decided about, the tools and the conversation so far.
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
    private final List<PendingToolCall> toolCallsToApprove;
    private final List<Integer> positionsToApprove;

    private ToolCallApproverRequest(ToolCallPolicyRequest policyRequest, List<PendingToolCall> toolCalls) {
        this.policyRequest = policyRequest;
        this.toolCalls = List.copyOf(toolCalls);
        List<PendingToolCall> toApprove = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (int i = 0; i < this.toolCalls.size(); i++) {
            if (this.toolCalls.get(i).outcome() == PendingToolCall.Outcome.APPROVAL_REQUIRED) {
                toApprove.add(this.toolCalls.get(i));
                positions.add(i);
            }
        }
        if (toApprove.isEmpty()) {
            throw new IllegalArgumentException(
                    "toolCalls must contain at least one call whose outcome is APPROVAL_REQUIRED");
        }
        this.toolCallsToApprove = List.copyOf(toApprove);
        this.positionsToApprove = List.copyOf(positions);
    }

    /**
     * The request of an AI Service: the calls of {@code policyRequest}, each with what the policy decided.
     */
    static ToolCallApproverRequest from(ToolCallPolicyRequest policyRequest, List<PendingToolCall> toolCalls) {
        return new ToolCallApproverRequest(policyRequest, toolCalls);
    }

    /**
     * The policy request the calls come from, for the reviewing approvers of LangChain4j.
     */
    ToolCallPolicyRequest policyRequest() {
        return policyRequest;
    }

    /**
     * The positions of {@link #toolCallsToApprove()} in {@link #toolCalls()} (and in the policy request).
     */
    List<Integer> positionsToApprove() {
        return positionsToApprove;
    }

    /**
     * Returns every call of the LLM response that the tool call policy decided about, in the order of the LLM, each
     * with what the policy decided. Calls that a tool input guardrail blocked are not included.
     *
     * @return the calls; the list cannot be modified.
     */
    public List<PendingToolCall> toolCalls() {
        return toolCalls;
    }

    /**
     * Returns the calls to decide about: the calls of {@link #toolCalls()} whose outcome is
     * {@link PendingToolCall.Outcome#APPROVAL_REQUIRED}, in the same order.
     *
     * @return the calls, never empty; the list cannot be modified.
     */
    public List<PendingToolCall> toolCallsToApprove() {
        return toolCallsToApprove;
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
         * Sets the calls the tool call policy decided about, in the order of the LLM. Required; at least one call must
         * have the outcome {@link PendingToolCall.Outcome#APPROVAL_REQUIRED}.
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
            for (int i = 0; i < toolCalls.size(); i++) {
                calls.add(ensureNotNull(toolCalls.get(i), "toolCalls[%s] cannot be null", i)
                        .toolExecutionRequest());
            }
            return new ToolCallApproverRequest(policyRequest.toolExecutionRequests(calls).build(), toolCalls);
        }
    }
}
