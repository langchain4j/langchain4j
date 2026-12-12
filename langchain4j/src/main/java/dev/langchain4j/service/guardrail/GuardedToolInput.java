package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import java.util.Objects;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * What the input guardrails of a tool call decided: the first step of
 * {@link ToolGuardrailService#executeGuardrails(ToolGuardrailService.ToolKey, ToolExecutionRequest,
 * GuardrailRequestParams, Function)}, returned by
 * {@link ToolGuardrailService#guardInput(ToolGuardrailService.ToolKey, ToolExecutionRequest,
 * GuardrailRequestParams)}. Create it with {@link #passed(ToolExecutionRequest)} or
 * {@link #rejected(GuardedToolExecution)}.
 *
 * @since 1.25.0
 */
@Experimental
public final class GuardedToolInput {

    private final ToolExecutionRequest toolExecutionRequest;
    private final @Nullable GuardedToolExecution failure;

    private GuardedToolInput(ToolExecutionRequest toolExecutionRequest, @Nullable GuardedToolExecution failure) {
        this.toolExecutionRequest = toolExecutionRequest;
        this.failure = failure;
    }

    /**
     * A call that passed its input guardrails, so that its tool can run.
     *
     * @param toolExecutionRequest the call as the input guardrails left it: the call of the LLM, with the arguments
     *                             rewritten by the input guardrails if they rewrote them. Must not be null.
     * @return the outcome of the input guardrails
     */
    public static GuardedToolInput passed(ToolExecutionRequest toolExecutionRequest) {
        return new GuardedToolInput(ensureNotNull(toolExecutionRequest, "toolExecutionRequest"), null);
    }

    /**
     * A call that the input guardrails rejected with a non-fatal failure: its tool does not run, and the result of the
     * call is the result of {@code failure}.
     *
     * @param failure the execution to report: its {@link GuardedToolExecution#toolExecutionRequest() request} is the
     *                call as the guardrails that ran before the rejection left it, and its result is the error result
     *                of the failure. Must not be null.
     * @return the outcome of the input guardrails
     */
    public static GuardedToolInput rejected(GuardedToolExecution failure) {
        ensureNotNull(failure, "failure");
        return new GuardedToolInput(
                ensureNotNull(failure.toolExecutionRequest(), "failure.toolExecutionRequest()"), failure);
    }

    /**
     * @return the call as the input guardrails left it; for a rejected call, the request of {@link #failure()}.
     */
    public ToolExecutionRequest toolExecutionRequest() {
        return toolExecutionRequest;
    }

    /**
     * @return the execution to report for a call the input guardrails rejected; {@code null} when the call passed.
     */
    public @Nullable GuardedToolExecution failure() {
        return failure;
    }

    /**
     * @return {@code true} if the input guardrails let the call pass, so that its tool can run.
     */
    public boolean passed() {
        return failure == null;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        return o instanceof GuardedToolInput that
                && toolExecutionRequest.equals(that.toolExecutionRequest)
                && Objects.equals(failure, that.failure);
    }

    @Override
    public int hashCode() {
        return Objects.hash(toolExecutionRequest, failure);
    }

    @Override
    public String toString() {
        return "GuardedToolInput{toolExecutionRequest=" + toolExecutionRequest + ", failure=" + failure + "}";
    }
}
