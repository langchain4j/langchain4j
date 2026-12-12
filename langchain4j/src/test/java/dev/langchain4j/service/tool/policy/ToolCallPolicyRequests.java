package dev.langchain4j.service.tool.policy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.input.PromptTemplate;
import java.util.List;

/**
 * Sets, for tests of other packages, the parts of a {@link ToolCallPolicyRequest} that AI Services fill in.
 */
public final class ToolCallPolicyRequests {

    public static final String NOT_CHECKED_APPROVAL_REASON = ToolCallPolicyUtils.NOT_CHECKED_APPROVAL_REASON;
    public static final String MODEL_FAILED_APPROVAL_REASON = ToolCallPolicyUtils.MODEL_FAILED_APPROVAL_REASON;

    private ToolCallPolicyRequests() {}

    public static ToolCallPolicyRequest.Builder userMessageForReview(
            ToolCallPolicyRequest.Builder builder, UserMessage userMessage) {
        return builder.userMessageForReview(userMessage);
    }

    public static ToolCallPolicyRequest.Builder retrievedTextsForReview(
            ToolCallPolicyRequest.Builder builder, List<String> retrievedTexts) {
        return builder.retrievedTextsForReview(retrievedTexts);
    }

    public static ToolCallPolicyRequest.Builder positionsInAiMessage(
            ToolCallPolicyRequest.Builder builder, List<Integer> positions) {
        return builder.positionsInAiMessage(positions);
    }

    public static ToolCallPolicyRequest.Builder callsOfTheTurn(
            ToolCallPolicyRequest.Builder builder, List<ToolExecutionRequest> calls) {
        return builder.callsOfTheTurn(calls);
    }

    public static UserMessage userMessageForReview(
            UserMessage userMessage, List<String> retrievedTexts, PromptTemplate retrievedContentTemplate) {
        return ToolCallPolicyUtils.userMessageForReview(userMessage, retrievedTexts, retrievedContentTemplate);
    }
}
