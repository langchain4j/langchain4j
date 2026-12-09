package dev.langchain4j.service.tool.policy;

import dev.langchain4j.Experimental;
import dev.langchain4j.service.tool.policy.chat.ChatModelToolCallApprover;
import dev.langchain4j.service.tool.policy.chat.ChatModelToolCallPolicy;
import dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallApprover;
import dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallPolicy;

/**
 * What a tool call policy or tool call approver that asks a model ({@link ChatModelToolCallPolicy},
 * {@link ChatModelToolCallApprover}, {@link DecisionModelToolCallPolicy} or {@link DecisionModelToolCallApprover}) does
 * when the model fails, refuses to answer, or gives an answer that cannot be read.
 *
 * @since 1.25.0
 */
@Experimental
public enum FallbackStrategy {

    /**
     * The calls the model was asked about wait for approval, and a warning is logged.
     */
    REQUIRE_APPROVAL,

    /**
     * The policy or the approver fails with the error of the model, so the AI Service invocation fails and no call of
     * the LLM response runs.
     */
    FAIL
}
